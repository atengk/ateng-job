#!/usr/bin/env bash
# ==============================================================================
# 国产信创与 Oracle 本地 Docker 兼容性验证剧本（DM8 / KingbaseES / Oracle）
#
# 四阶段验证契约：
#   1. 导出目标方言 DDL 并连续执行两次（验证幂等建表与 ateng_job_schema_version 校验和）；
#   2. 验证热表复合空 bizKey 共存（两行 NULL）与非空重复 active_biz_key_hash 唯一约束拦截；
#   3. 验证标准 ANSI 乐观锁 version CAS 抢占（仅首次更新返回 1 行）；
#   4. 验证 TransactionalEnqueue 冲突 SAVEPOINT 局部回滚（外层业务事务不中止、冷表零孤儿）。
#
# 说明：脚本不包含任何真实凭据，所有镜像地址与临时测试口令均可通过环境变量覆写。
#
# @author Ateng
# @since 2026-12-27
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

TARGET="all"
DRY_RUN=false
KEEP_CONTAINER=false
DRIVER_JAR=""
JDBC_URL=""
DB_USER=""
DB_PASS=""

# 环境变量可覆写的占位镜像与临时验证参数（严禁填写真实生产凭据）
DM8_IMAGE="${ATENG_JOB_DM8_IMAGE:-dm8:latest}"
KINGBASE_IMAGE="${ATENG_JOB_KINGBASE_IMAGE:-kingbasees:latest}"
ORACLE_IMAGE="${ATENG_JOB_ORACLE_IMAGE:-gvenzl/oracle-free:23-slim}"

DM8_PORT="${ATENG_JOB_DM8_PORT:-15236}"
KINGBASE_PORT="${ATENG_JOB_KINGBASE_PORT:-54321}"
ORACLE_PORT="${ATENG_JOB_ORACLE_PORT:-15211}"

TMP_WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/ateng-job-xinchuang.XXXXXX")"
CONTAINERS_TO_CLEAN=()

cleanup() {
  if [ "${KEEP_CONTAINER}" = "false" ] && [ ${#CONTAINERS_TO_CLEAN[@]} -gt 0 ]; then
    for container in "${CONTAINERS_TO_CLEAN[@]}"; do
      docker rm -f "${container}" >/dev/null 2>&1 || true
    done
  fi
  rm -rf "${TMP_WORK_DIR}"
}
trap cleanup EXIT

print_help() {
  cat <<'EOF'
用法: bash scripts/verify-xinchuang.sh [选项]

选项:
  --target <dm8|kingbase|oracle|all>  目标数据库（默认 all）
  --dry-run                           仅导出三套 DDL 并预览四阶段验证剧本，不启动 Docker 容器
  --keep-container                    验证完成后保留测试容器以便人工排查
  --driver-jar <path>                 指定目标数据库官方 JDBC 驱动 JAR 路径（直连验证模式）
  --jdbc-url <url>                    复用外部已启动数据库的 JDBC URL（需配合 --driver-jar）
  --username <user>                   数据库用户名（或通过环境变量 ATENG_JOB_DB_USER 传入）
  --password <pass>                   数据库密码（或通过环境变量 ATENG_JOB_DB_PASS 传入）
  -h, --help                          显示帮助信息

示例:
  bash scripts/verify-xinchuang.sh --target all --dry-run
  ATENG_JOB_DB_PASS=YOUR_TEST_PASSWORD bash scripts/verify-xinchuang.sh \
    --target dm8 --driver-jar ./drivers/DmJdbcDriver18.jar \
    --jdbc-url jdbc:dm://127.0.0.1:5236 --username SYSDBA
EOF
}

require_arg_value() {
  local opt="$1"
  local val="${2:-}"
  if [ -z "${val}" ]; then
    echo "[ERROR] ${opt} 缺少参数值" >&2
    exit 1
  fi
}

while [ $# -gt 0 ]; do
  case "$1" in
    --target)
      require_arg_value "$1" "${2:-}"
      TARGET="$2"
      shift 2
      ;;
    --dry-run)
      DRY_RUN=true
      shift
      ;;
    --keep-container)
      KEEP_CONTAINER=true
      shift
      ;;
    --driver-jar)
      require_arg_value "$1" "${2:-}"
      DRIVER_JAR="$2"
      shift 2
      ;;
    --jdbc-url)
      require_arg_value "$1" "${2:-}"
      JDBC_URL="$2"
      shift 2
      ;;
    --username)
      require_arg_value "$1" "${2:-}"
      DB_USER="$2"
      shift 2
      ;;
    --password)
      require_arg_value "$1" "${2:-}"
      DB_PASS="$2"
      shift 2
      ;;
    -h|--help)
      print_help
      exit 0
      ;;
    *)
      echo "[ERROR] 未知参数: $1" >&2
      print_help >&2
      exit 1
      ;;
  esac
done

case "${TARGET}" in
  dm8|kingbase|oracle|all)
    ;;
  *)
    echo "[ERROR] 不支持的目标数据库: ${TARGET}（可选: dm8, kingbase, oracle, all）" >&2
    exit 1
    ;;
esac

DB_USER="${DB_USER:-${ATENG_JOB_DB_USER:-}}"
DB_PASS="${DB_PASS:-${ATENG_JOB_DB_PASS:-}}"

resolve_targets() {
  if [ "${TARGET}" = "all" ]; then
    printf "%s\n" dm8 kingbase oracle
  else
    printf "%s\n" "${TARGET}"
  fi
}

default_image_for() {
  case "$1" in
    dm8) printf "%s" "${DM8_IMAGE}" ;;
    kingbase) printf "%s" "${KINGBASE_IMAGE}" ;;
    oracle) printf "%s" "${ORACLE_IMAGE}" ;;
  esac
}

default_jdbc_url_for() {
  case "$1" in
    dm8) printf "jdbc:dm://127.0.0.1:%s" "${DM8_PORT}" ;;
    kingbase) printf "jdbc:kingbase8://127.0.0.1:%s/test" "${KINGBASE_PORT}" ;;
    oracle) printf "jdbc:oracle:thin:@//127.0.0.1:%s/FREEPDB1" "${ORACLE_PORT}" ;;
  esac
}

generate_probe_java() {
  local out_file="$1"
  cat > "${out_file}" <<'EOF'
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 信创与 Oracle 四阶段兼容性探针（DDL 幂等 / 双空 bizKey / 并发 CAS 抢占 / Savepoint 局部回滚）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public class XinchuangProbe {

    public static void main(String[] args) throws Exception {
        String dialect = args[0];
        String url = args[1];
        String user = args[2];
        String pass = args[3];
        Path ddlPath = Path.of(args[4]);
        boolean waitReady = args.length > 5 && Boolean.parseBoolean(args[5]);

        if (waitReady) {
            waitForDatabaseReady(url, user, pass, 120_000L);
        }

        String ddl = Files.readString(ddlPath, StandardCharsets.UTF_8);
        try (Connection conn = DriverManager.getConnection(url, user, pass)) {
            conn.setAutoCommit(true);

            // 1. 连续两次执行导出的 DDL，验证 100% 幂等与版本账本入账
            executeDdlTwice(conn, dialect, ddl);
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM ateng_job_schema_version WHERE version = 'V001' AND success = 1")) {
                rs.next();
                if (rs.getInt(1) != 1) {
                    throw new IllegalStateException("阶段 1 失败: ateng_job_schema_version 未正确记录 V001");
                }
            }
            System.out.println("[PASS] 阶段 1: " + dialect + " 导出的 DDL 连续两次幂等执行成功");

            // 2. 复合空 bizKey 共存 + 非空重复唯一键拦截
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("DELETE FROM ateng_job_execution_active WHERE id LIKE 'xc-probe-%'");
                st.executeUpdate("DELETE FROM ateng_job_execution WHERE id LIKE 'xc-probe-%'");
            }
            insertActive(conn, "xc-probe-null-1", null);
            insertActive(conn, "xc-probe-null-2", null);
            String dupHash = "a".repeat(64);
            insertActive(conn, "xc-probe-dup-1", dupHash);
            boolean duplicateRejected = false;
            try {
                insertActive(conn, "xc-probe-dup-2", dupHash);
            } catch (SQLException expected) {
                duplicateRejected = true;
            }
            if (!duplicateRejected) {
                throw new IllegalStateException("阶段 2 失败: 重复非空 active_biz_key_hash 未被唯一约束拦截");
            }
            System.out.println("[PASS] 阶段 2: " + dialect + " 双空 bizKey 共存且重复非空 hash 被拦截");

            // 3. 双连接并发 ANSI 乐观锁 version CAS 抢占（仅允许一个线程命中）
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);
            AtomicInteger claimedTotal = new AtomicInteger(0);
            AtomicInteger failedCount = new AtomicInteger(0);
            List<Thread> workers = new ArrayList<>(2);
            for (int i = 0; i < 2; i++) {
                final String owner = "xc-node-" + i;
                Thread worker = new Thread(() -> {
                    try (Connection claimConn = DriverManager.getConnection(url, user, pass);
                         PreparedStatement ps = claimConn.prepareStatement(
                                 "UPDATE ateng_job_execution_active SET status='RUNNING', lease_owner=?, version=version+1 "
                                         + "WHERE id='xc-probe-null-1' AND status='PENDING' AND version=0")) {
                        claimConn.setAutoCommit(true);
                        ps.setString(1, owner);
                        readyLatch.countDown();
                        startLatch.await();
                        claimedTotal.addAndGet(ps.executeUpdate());
                    } catch (Exception ex) {
                        failedCount.incrementAndGet();
                        ex.printStackTrace(System.err);
                    }
                });
                workers.add(worker);
                worker.start();
            }
            readyLatch.await();
            startLatch.countDown();
            for (Thread worker : workers) {
                worker.join();
            }
            if (failedCount.get() != 0 || claimedTotal.get() != 1) {
                throw new IllegalStateException("阶段 3 失败: 并发 CAS 结果异常 claimed=" + claimedTotal.get()
                        + ", failed=" + failedCount.get());
            }
            System.out.println("[PASS] 阶段 3: " + dialect + " 双连接并发乐观锁 version CAS 抢占严格互斥");

            // 4. TransactionalEnqueue 冲突 SAVEPOINT 局部回滚（保护宿主外层业务事务且冷表零孤儿）
            String bizTable = "ateng_job_xc_biz_probe";
            createProbeBizTable(conn, dialect, bizTable);
            conn.setAutoCommit(false);
            try {
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("INSERT INTO " + bizTable + " (id, state) VALUES ('order-1', 'NEW')");
                }
                Savepoint sp = conn.setSavepoint();
                try {
                    insertActive(conn, "xc-probe-sp-dup", dupHash);
                    insertCold(conn, "xc-probe-sp-dup");
                    throw new IllegalStateException("阶段 4 失败: 保存点内重复插入未触发约束冲突");
                } catch (SQLException expected) {
                    conn.rollback(sp);
                }
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("UPDATE " + bizTable + " SET state = 'COMMITTED' WHERE id = 'order-1'");
                }
                conn.commit();
            } finally {
                conn.setAutoCommit(true);
            }
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT state FROM " + bizTable + " WHERE id = 'order-1'")) {
                if (!rs.next() || !"COMMITTED".equals(rs.getString(1))) {
                    throw new IllegalStateException("阶段 4 失败: SAVEPOINT 回滚后宿主外层事务未能正常提交");
                }
            }
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM ateng_job_execution WHERE id = 'xc-probe-sp-dup'")) {
                rs.next();
                if (rs.getInt(1) != 0) {
                    throw new IllegalStateException("阶段 4 失败: 冷表残留孤儿记录 xc-probe-sp-dup");
                }
            }
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("DELETE FROM ateng_job_execution_active WHERE id LIKE 'xc-probe-%'");
                st.executeUpdate("DELETE FROM ateng_job_execution WHERE id LIKE 'xc-probe-%'");
                st.executeUpdate("DROP TABLE " + bizTable);
            }
            System.out.println("[PASS] 阶段 4: " + dialect + " SAVEPOINT 冲突局部回滚成功，宿主事务完整提交且冷表零孤儿");
        }
    }

    private static void waitForDatabaseReady(String url, String user, String pass, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        SQLException lastError = null;
        while (System.currentTimeMillis() < deadline) {
            try (Connection probe = DriverManager.getConnection(url, user, pass)) {
                if (probe.isValid(2)) {
                    return;
                }
            } catch (SQLException ex) {
                lastError = ex;
            }
            Thread.sleep(2000L);
        }
        throw new IllegalStateException("等待容器数据库就绪超时（" + timeoutMs + "ms）: " + url, lastError);
    }

    private static void executeDdlTwice(Connection conn, String dialect, String ddl) throws SQLException {
        List<String> statements = "oracle".equals(dialect) ? splitPlSqlBlocks(ddl) : splitSql(ddl);
        for (int round = 1; round <= 2; round++) {
            for (String stmtSql : statements) {
                try (Statement st = conn.createStatement()) {
                    st.execute(stmtSql);
                } catch (SQLException ex) {
                    if (!isIdempotentSkip(dialect, ex)) {
                        throw ex;
                    }
                }
            }
        }
    }

    private static boolean isIdempotentSkip(String dialect, SQLException ex) {
        int code = ex.getErrorCode();
        String state = ex.getSQLState();
        if ("oracle".equals(dialect)) {
            return code == 955 || code == 1408;
        }
        if ("dm8".equals(dialect)) {
            return "42S01".equals(state) || code == -2103 || code == -3215;
        }
        return "42P07".equals(state);
    }

    private static void createProbeBizTable(Connection conn, String dialect, String tableName) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TABLE " + tableName);
        } catch (SQLException ignored) {
            // 表不存在时忽略
        }
        String sql = "oracle".equals(dialect)
                ? "CREATE TABLE " + tableName + " (id VARCHAR2(32) PRIMARY KEY, state VARCHAR2(32))"
                : "CREATE TABLE " + tableName + " (id VARCHAR(32) PRIMARY KEY, state VARCHAR(32))";
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static void insertActive(Connection conn, String id, String hash) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ateng_job_execution_active ("
                        + "id, tenant_id, definition_id, definition_key, worker_group, handler_name, "
                        + "status, scheduled_at, attempt, cancel_requested, active_biz_key_hash, version, created_at"
                        + ") VALUES (?, 'default', 'xc-def', 'xc-job', 'default', 'xc-job', 'PENDING', 1000, 1, 0, ?, 0, 1000)")) {
            ps.setString(1, id);
            if (hash == null) {
                ps.setNull(2, java.sql.Types.VARCHAR);
            } else {
                ps.setString(2, hash);
            }
            ps.executeUpdate();
        }
    }

    private static void insertCold(Connection conn, String id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ateng_job_execution ("
                        + "id, tenant_id, definition_id, definition_key, worker_group, handler_name, "
                        + "trigger_source, status, scheduled_at, attempt, max_retries, failover_attempts, "
                        + "cancel_requested, created_at, updated_at"
                        + ") VALUES (?, 'default', 'xc-def', 'xc-job', 'default', 'xc-job', "
                        + "'API', 'PENDING', 1000, 1, 0, 0, 0, 1000, 1000)")) {
            ps.setString(1, id);
            ps.executeUpdate();
        }
    }

    private static List<String> splitSql(String sql) {
        List<String> list = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        for (String line : sql.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            buf.append(line).append('\n');
            if (trimmed.endsWith(";")) {
                String stmt = buf.toString().trim();
                list.add(stmt.substring(0, stmt.length() - 1).trim());
                buf.setLength(0);
            }
        }
        return list;
    }

    private static List<String> splitPlSqlBlocks(String sql) {
        List<String> list = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        for (String line : sql.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--")) {
                continue;
            }
            if ("/".equals(trimmed)) {
                String block = buf.toString().trim();
                if (!block.isEmpty()) {
                    list.add(block);
                }
                buf.setLength(0);
                continue;
            }
            buf.append(line).append('\n');
            if (trimmed.endsWith(";") && !buf.toString().trim().toUpperCase().startsWith("BEGIN")) {
                String stmt = buf.toString().trim();
                list.add(stmt.substring(0, stmt.length() - 1).trim());
                buf.setLength(0);
            }
        }
        return list;
    }
}
EOF
}

run_single_target() {
  local dialect="$1"
  local ddl_file="${TMP_WORK_DIR}/ateng-job-${dialect}-V001.sql"

  echo "[INFO] 导出 ${dialect} 幂等 DDL -> ${ddl_file}"
  bash "${REPO_ROOT}/scripts/export-ddl.sh" --dialect "${dialect}" --out "${TMP_WORK_DIR}" >/dev/null

  if [ ! -s "${ddl_file}" ]; then
    echo "[ERROR] DDL 文件为空或未生成: ${ddl_file}" >&2
    exit 1
  fi

  if [ "${DRY_RUN}" = "true" ]; then
    echo "=================================================================="
    echo "[DRY-RUN] 目标方言: ${dialect}（镜像占位: $(default_image_for "${dialect}")）"
    echo "  DDL 文件: ${ddl_file} ($(wc -l < "${ddl_file}" | tr -d ' ') 行)"
    echo "  验证步骤 1: 连续两次执行导出的 DDL 并校验 ateng_job_schema_version(V001, success=1)"
    echo "  验证步骤 2: 插入两行 active_biz_key_hash=NULL 共存 + 重复非空 hash 拦截"
    echo "  验证步骤 3: 执行标准 ANSI version=0 乐观锁 CAS 抢占（1 -> 0）"
    echo "  验证步骤 4: 外层业务事务内 SAVEPOINT 局部回滚冲突并完整提交宿主业务行"
    return 0
  fi

  local url="${JDBC_URL:-$(default_jdbc_url_for "${dialect}")}"
  if [ -z "${DRIVER_JAR}" ] || [ ! -f "${DRIVER_JAR}" ]; then
    echo "[ERROR] 执行实连验证需要通过 --driver-jar 提供 ${dialect} 官方 JDBC 驱动 JAR（或加 --dry-run 预览）。" >&2
    exit 1
  fi
  if [ -z "${DB_USER}" ] || [ -z "${DB_PASS}" ]; then
    echo "[ERROR] 执行实连验证需要通过 --username/--password 或环境变量 ATENG_JOB_DB_USER/ATENG_JOB_DB_PASS 提供凭据。" >&2
    exit 1
  fi

  local wait_ready="false"
  if [ -z "${JDBC_URL}" ]; then
    if ! command -v docker >/dev/null 2>&1; then
      echo "[ERROR] 未检测到 docker 命令，请改用 --jdbc-url 直连外部实例或 --dry-run。" >&2
      exit 1
    fi
    local image
    image="$(default_image_for "${dialect}")"
    local container_name="ateng-job-xc-${dialect}-$$"
    local port_mapping
    local -a env_args=()
    case "${dialect}" in
      dm8)
        port_mapping="127.0.0.1:${DM8_PORT}:5236"
        env_args=(-e "SYSDBA_PWD=${DB_PASS}")
        ;;
      kingbase)
        port_mapping="127.0.0.1:${KINGBASE_PORT}:54321"
        env_args=(-e "DB_PASSWORD=${DB_PASS}")
        ;;
      oracle)
        port_mapping="127.0.0.1:${ORACLE_PORT}:1521"
        env_args=(-e "ORACLE_PASSWORD=${DB_PASS}")
        ;;
    esac
    echo "[INFO] 请确保本地已拉取镜像 ${image}；启动容器 ${container_name} (${port_mapping}) 仅作示例演示。"
    docker run -d --name "${container_name}" -p "${port_mapping}" "${env_args[@]}" "${image}" >/dev/null
    CONTAINERS_TO_CLEAN+=("${container_name}")
    wait_ready="true"
  fi

  local probe_src="${TMP_WORK_DIR}/XinchuangProbe.java"
  generate_probe_java "${probe_src}"
  local cp_sep=":"
  local driver_cp="${DRIVER_JAR}"
  local classes_dir="${TMP_WORK_DIR}"
  case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*)
      cp_sep=";"
      if command -v cygpath >/dev/null 2>&1; then
        driver_cp="$(cygpath -w "${DRIVER_JAR}")"
        classes_dir="$(cygpath -w "${TMP_WORK_DIR}")"
        probe_src="$(cygpath -w "${probe_src}")"
        ddl_file="$(cygpath -w "${ddl_file}")"
      fi
      ;;
  esac

  javac -encoding UTF-8 "${probe_src}"
  java -Dfile.encoding=UTF-8 -cp "${classes_dir}${cp_sep}${driver_cp}" \
    XinchuangProbe "${dialect}" "${url}" "${DB_USER}" "${DB_PASS}" "${ddl_file}" "${wait_ready}"
}

while IFS= read -r target_dialect; do
  run_single_target "${target_dialect}"
done < <(resolve_targets)

echo "[SUCCESS] 信创/Oracle 验证剧本执行完成（target=${TARGET}, dryRun=${DRY_RUN}）。"
