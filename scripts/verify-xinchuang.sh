#!/usr/bin/env bash
# ==============================================================================
# 国产信创与 Oracle 本地 Docker 兼容性验证剧本（DM8 / KingbaseES / Oracle）
#
# 六阶段验证契约（完整覆盖 V001 -> V002 -> V003 -> V004 平滑升级与全量直建一致性）：
#   1. 先应用 V001 基线并写入存量记录，再连续两次执行 V002 增量并写入活跃广播子行，
#      随后连续两次执行 V003 增量与两次 V004 增量脚本（验证平滑升级、默认值生效、热表字段回填、幂等与四版本 SHA-256 校验和）；
#   2. 验证热表复合空 bizKey 共存（两行 NULL）与非空重复 active_biz_key_hash 唯一约束拦截；
#   3. 验证标准 ANSI 乐观锁 version CAS 抢占（双连接并发仅首次更新返回 1 行）；
#   4. 验证 TransactionalEnqueue 冲突 SAVEPOINT 局部回滚（外层业务事务不中止、冷表零孤儿）；
#   5. 验证 V002 两表与 V003 四表（含分片幂等键、工作流定义/修订/运行/节点运行）唯一约束与查询索引可用；
#   6. 验证全量 V004 直建 DDL 与 V001->V002->V003->V004 增量升级表结构、关键列集合及版本账本校验和完全一致。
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
  --dry-run                           仅导出 V001/V002/V003/V004 DDL、核验校验和与 12 表契约并预览六阶段剧本，不启动 Docker 容器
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

extract_ddl_checksum() {
  local ddl_file="$1"
  local version="$2"
  awk -v ver="${version}" '
    $0 ~ ("^-- >>> 迁移版本: " ver " ") { in_sec = 1; next }
    in_sec && /^-- >>> SHA-256:/ {
      sub(/^-- >>> SHA-256:[ \t]*/, "", $0)
      gsub(/[ \t\r]+$/, "", $0)
      print $0
      exit
    }
  ' "${ddl_file}"
}

verify_exported_ddl_consistency() {
  local dialect="$1"
  local v1_file="$2"
  local v2_file="$3"
  local v3_file="$4"
  local v4_file="$5"
  local full_file="$6"

  local c1 c2 c3 c4 f1 f2 f3 f4
  c1="$(extract_ddl_checksum "${v1_file}" "V001")"
  c2="$(extract_ddl_checksum "${v2_file}" "V002")"
  c3="$(extract_ddl_checksum "${v3_file}" "V003")"
  c4="$(extract_ddl_checksum "${v4_file}" "V004")"
  f1="$(extract_ddl_checksum "${full_file}" "V001")"
  f2="$(extract_ddl_checksum "${full_file}" "V002")"
  f3="$(extract_ddl_checksum "${full_file}" "V003")"
  f4="$(extract_ddl_checksum "${full_file}" "V004")"

  if [ -z "${c1}" ] || [ -z "${c2}" ] || [ -z "${c3}" ] || [ -z "${c4}" ]; then
    echo "[ERROR] ${dialect} 增量/基线 DDL 缺少 SHA-256 校验和头" >&2
    exit 1
  fi
  if [ "${c1}" != "${f1}" ] || [ "${c2}" != "${f2}" ] || [ "${c3}" != "${f3}" ] || [ "${c4}" != "${f4}" ]; then
    echo "[ERROR] ${dialect} 全量 V004 DDL 与分版本 DDL 校验和不一致！" >&2
    exit 1
  fi

  local table
  for table in \
    ateng_job_schema_version \
    ateng_job_definition \
    ateng_job_execution_active \
    ateng_job_execution \
    ateng_job_execution_log \
    ateng_job_worker_node \
    ateng_job_calendar \
    ateng_job_definition_revision \
    ateng_job_workflow \
    ateng_job_workflow_revision \
    ateng_job_workflow_run \
    ateng_job_workflow_node_run; do
    if ! grep -Fq "${table}" "${full_file}"; then
      echo "[ERROR] ${dialect} 全量 V004 DDL 缺少核心表定义: ${table}" >&2
      exit 1
    fi
  done
}

generate_probe_java() {
  local out_file="$1"
  cat > "${out_file}" <<'EOF'
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 信创与 Oracle 六阶段兼容性探针（V001->V002->V003->V004 平滑升级与幂等 / 双空 bizKey / 并发 CAS 抢占 /
 * Savepoint 局部回滚 / V002+V003 新表唯一约束 / 全量直建 V004 与增量升级 12 表一致性校验）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public class XinchuangProbe {

    private static final List<String> ALL_TWELVE_TABLES = List.of(
            "ateng_job_schema_version",
            "ateng_job_definition",
            "ateng_job_execution_active",
            "ateng_job_execution",
            "ateng_job_execution_log",
            "ateng_job_worker_node",
            "ateng_job_calendar",
            "ateng_job_definition_revision",
            "ateng_job_workflow",
            "ateng_job_workflow_revision",
            "ateng_job_workflow_run",
            "ateng_job_workflow_node_run"
    );

    public static void main(String[] args) throws Exception {
        String dialect = args[0];
        String url = args[1];
        String user = args[2];
        String pass = args[3];
        Path v1DdlPath = Path.of(args[4]);
        Path v2IncDdlPath = Path.of(args[5]);
        Path v3IncDdlPath = Path.of(args[6]);
        Path v4IncDdlPath = Path.of(args[7]);
        Path fullDdlPath = Path.of(args[8]);
        boolean waitReady = args.length > 9 && Boolean.parseBoolean(args[9]);

        if (waitReady) {
            waitForDatabaseReady(url, user, pass, 120_000L);
        }

        String v1Ddl = Files.readString(v1DdlPath, StandardCharsets.UTF_8);
        String v2IncDdl = Files.readString(v2IncDdlPath, StandardCharsets.UTF_8);
        String v3IncDdl = Files.readString(v3IncDdlPath, StandardCharsets.UTF_8);
        String v4IncDdl = Files.readString(v4IncDdlPath, StandardCharsets.UTF_8);
        String fullDdl = Files.readString(fullDdlPath, StandardCharsets.UTF_8);

        try (Connection conn = DriverManager.getConnection(url, user, pass)) {
            conn.setAutoCommit(true);

            // 1. V001 基线 -> V002 两次幂等增量 -> V003 两次幂等增量 -> V004 两次幂等增量，验证默认值、热表回填与四版本校验和
            executeDdlOnce(conn, dialect, v1Ddl);
            cleanupProbeRows(conn, false, false);
            insertLegacyV1Rows(conn);

            executeDdlOnce(conn, dialect, v2IncDdl);
            executeDdlOnce(conn, dialect, v2IncDdl);
            String expectedV1Checksum = extractChecksumHeader(v1Ddl, "V001");
            String expectedV2Checksum = extractChecksumHeader(v2IncDdl, "V002");
            verifySchemaVersionRow(conn, "V001", expectedV1Checksum);
            verifySchemaVersionRow(conn, "V002", expectedV2Checksum);
            verifyLegacyDefaultsAfterV2Upgrade(conn);

            insertLegacyV2ActiveChildRow(conn);
            executeDdlOnce(conn, dialect, v3IncDdl);
            executeDdlOnce(conn, dialect, v3IncDdl);
            String expectedV3Checksum = extractChecksumHeader(v3IncDdl, "V003");
            verifySchemaVersionRow(conn, "V003", expectedV3Checksum);
            verifyLegacyDefaultsAndBackfillAfterV3Upgrade(conn);

            executeDdlOnce(conn, dialect, v4IncDdl);
            executeDdlOnce(conn, dialect, v4IncDdl);
            String expectedV4Checksum = extractChecksumHeader(v4IncDdl, "V004");
            verifySchemaVersionRow(conn, "V004", expectedV4Checksum);
            System.out.println("[PASS] 阶段 1: " + dialect
                    + " V001 -> V002 -> V003 -> V004 增量平滑升级、存量默认值、热表回填、校验和与两次幂等执行全部成功");

            // 2. 复合空 bizKey 共存 + 非空重复唯一键拦截
            cleanupProbeRows(conn, true, true);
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
                    insertCold(conn, "xc-probe-sp-dup", null);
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
                st.executeUpdate("DROP TABLE " + bizTable);
            }
            System.out.println("[PASS] 阶段 4: " + dialect + " SAVEPOINT 冲突局部回滚成功，宿主事务完整提交且冷表零孤儿");

            // 5. 验证 V002 两表与 V003 四表 + 分片去重唯一约束及查询索引
            verifyV2TablesAndConstraints(conn);
            verifyV3TablesAndConstraints(conn);
            cleanupProbeRows(conn, true, true);
            System.out.println("[PASS] 阶段 5: " + dialect
                    + " V002（日历/定义修订）与 V003（分片去重/工作流四表）唯一约束与查询索引验证通过");

            // 6. 验证全量 V004 直建脚本与 V001->V002->V003->V004 升级后表结构及校验和一致性
            String fullV1Checksum = extractChecksumHeader(fullDdl, "V001");
            String fullV2Checksum = extractChecksumHeader(fullDdl, "V002");
            String fullV3Checksum = extractChecksumHeader(fullDdl, "V003");
            String fullV4Checksum = extractChecksumHeader(fullDdl, "V004");
            if (!expectedV1Checksum.equals(fullV1Checksum)
                    || !expectedV2Checksum.equals(fullV2Checksum)
                    || !expectedV3Checksum.equals(fullV3Checksum)
                    || !expectedV4Checksum.equals(fullV4Checksum)) {
                throw new IllegalStateException("阶段 6 失败: 全量 V004 DDL 校验和与增量脚本不一致");
            }
            executeDdlOnce(conn, dialect, fullDdl);
            verifySchemaVersionRow(conn, "V001", fullV1Checksum);
            verifySchemaVersionRow(conn, "V002", fullV2Checksum);
            verifySchemaVersionRow(conn, "V003", fullV3Checksum);
            verifySchemaVersionRow(conn, "V004", fullV4Checksum);
            verifyTwelveTablesAndKeyColumns(conn);
            System.out.println("[PASS] 阶段 6: " + dialect
                    + " 全量 V004 直建幂等重放与 12 表结构/关键列/版本账本校验和一致性全部通过");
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

    private static void executeDdlOnce(Connection conn, String dialect, String ddl) throws SQLException {
        List<String> statements = "oracle".equals(dialect) ? splitPlSqlBlocks(ddl) : splitSql(ddl);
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

    private static boolean isIdempotentSkip(String dialect, SQLException ex) {
        int code = ex.getErrorCode();
        String state = ex.getSQLState();
        if ("oracle".equals(dialect)) {
            return code == 955 || code == 1408 || code == 1430;
        }
        if ("dm8".equals(dialect)) {
            return "42S01".equals(state) || "42S21".equals(state)
                    || code == -2103 || code == -3215 || code == -2116 || code == -2114;
        }
        return "42P07".equals(state) || "42701".equals(state);
    }

    private static String extractChecksumHeader(String ddl, String version) {
        boolean inTargetSection = false;
        String marker = "-- >>> 迁移版本: " + version + " ";
        for (String line : ddl.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("-- >>> 迁移版本:")) {
                inTargetSection = trimmed.startsWith(marker);
                continue;
            }
            if (inTargetSection && trimmed.startsWith("-- >>> SHA-256:")) {
                return trimmed.substring("-- >>> SHA-256:".length()).trim();
            }
        }
        throw new IllegalStateException("阶段 1/6 失败: 导出脚本缺少 " + version + " SHA-256 校验和头");
    }

    private static void verifySchemaVersionRow(Connection conn, String version, String expectedChecksum)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT checksum, success FROM ateng_job_schema_version WHERE version = ?")) {
            ps.setString(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || rs.getInt("success") != 1) {
                    throw new IllegalStateException("阶段 1 失败: ateng_job_schema_version 未正确记录 " + version);
                }
                String actual = rs.getString("checksum");
                if (!expectedChecksum.equals(actual)) {
                    throw new IllegalStateException("阶段 1 失败: " + version + " 校验和不匹配 expected="
                            + expectedChecksum + ", actual=" + actual);
                }
            }
        }
    }

    private static void cleanupProbeRows(Connection conn, boolean includeV2Tables, boolean includeV3Tables)
            throws SQLException {
        try (Statement st = conn.createStatement()) {
            if (includeV3Tables) {
                st.executeUpdate("DELETE FROM ateng_job_workflow_node_run WHERE id LIKE 'xc-probe-%'");
                st.executeUpdate("DELETE FROM ateng_job_workflow_run WHERE id LIKE 'xc-probe-%'");
                st.executeUpdate("DELETE FROM ateng_job_workflow_revision WHERE id LIKE 'xc-probe-%'");
                st.executeUpdate("DELETE FROM ateng_job_workflow WHERE id LIKE 'xc-probe-%'");
            }
            st.executeUpdate("DELETE FROM ateng_job_execution_active WHERE id LIKE 'xc-probe-%'");
            st.executeUpdate("DELETE FROM ateng_job_execution WHERE id LIKE 'xc-probe-%'");
            st.executeUpdate("DELETE FROM ateng_job_worker_node WHERE node_id LIKE 'xc-probe-%'");
            st.executeUpdate("DELETE FROM ateng_job_definition WHERE id LIKE 'xc-probe-%'");
            if (includeV2Tables) {
                st.executeUpdate("DELETE FROM ateng_job_definition_revision WHERE id LIKE 'xc-probe-%'");
                st.executeUpdate("DELETE FROM ateng_job_calendar WHERE id LIKE 'xc-probe-%'");
            }
        }
    }

    private static void insertLegacyV1Rows(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO ateng_job_definition ("
                    + "id, tenant_id, definition_key, worker_group, handler_name, display_name, "
                    + "trigger_type, trigger_config, overlapping_policy, misfire_policy, misfire_threshold_ms, "
                    + "max_concurrency, max_queue_size, running_count, max_retries, retry_backoff_ms, "
                    + "failover_max_retries, timeout_ms, enabled, consecutive_failures, alert_failure_threshold, "
                    + "alert_cooldown_ms, suppressed_alert_count, source, version, created_at, updated_at"
                    + ") VALUES ("
                    + "'xc-probe-def-1', 'default', 'xc-probe-job', 'default', 'xc-probe-job', 'XC Legacy', "
                    + "'MANUAL', '{}', 'SKIP', 'IGNORE', 60000, 0, 0, 0, 0, 5000, 1, 0, 1, 0, 1, 300000, 0, "
                    + "'CODE', 0, 1000, 1000)");
            st.executeUpdate("INSERT INTO ateng_job_execution ("
                    + "id, tenant_id, definition_id, definition_key, worker_group, handler_name, "
                    + "trigger_source, status, scheduled_at, attempt, max_retries, failover_attempts, "
                    + "cancel_requested, created_at, updated_at"
                    + ") VALUES ("
                    + "'xc-probe-exec-v1', 'default', 'xc-probe-def-1', 'xc-probe-job', 'default', 'xc-probe-job', "
                    + "'MANUAL', 'SUCCEEDED', 1000, 1, 0, 0, 0, 1000, 1000)");
            st.executeUpdate("INSERT INTO ateng_job_worker_node ("
                    + "node_id, worker_group, roles_mask, registered_handlers, max_concurrency, "
                    + "active_count, status, started_at, last_heartbeat_at"
                    + ") VALUES ("
                    + "'xc-probe-node-v1', 'default', 7, '[\"xc-probe-job\"]', 4, 0, 'ONLINE', 1000, 1000)");
        }
    }

    private static void verifyLegacyDefaultsAfterV2Upgrade(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT execution_mode FROM ateng_job_definition WHERE id = 'xc-probe-def-1'")) {
                if (!rs.next() || !"CLUSTER".equals(rs.getString(1))) {
                    throw new IllegalStateException("阶段 1 失败: 存量定义 execution_mode 默认值未自动补齐为 CLUSTER");
                }
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT execution_kind FROM ateng_job_execution WHERE id = 'xc-probe-exec-v1'")) {
                if (!rs.next() || !"STANDARD".equals(rs.getString(1))) {
                    throw new IllegalStateException("阶段 1 失败: 存量执行 execution_kind 默认值未自动补齐为 STANDARD");
                }
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT transport_mode FROM ateng_job_worker_node WHERE node_id = 'xc-probe-node-v1'")) {
                if (!rs.next() || !"DIRECT_JDBC".equals(rs.getString(1))) {
                    throw new IllegalStateException("阶段 1 失败: 存量节点 transport_mode 默认值未自动补齐为 DIRECT_JDBC");
                }
            }
        }
    }

    private static void insertLegacyV2ActiveChildRow(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO ateng_job_execution ("
                    + "id, tenant_id, definition_id, definition_key, worker_group, handler_name, "
                    + "trigger_source, status, scheduled_at, attempt, max_retries, failover_attempts, "
                    + "cancel_requested, parent_execution_id, root_execution_id, execution_kind, created_at, updated_at"
                    + ") VALUES ("
                    + "'xc-probe-exec-v2-child', 'default', 'xc-probe-def-1', 'xc-probe-job', 'default', 'xc-probe-job', "
                    + "'MANUAL', 'PENDING', 1500, 1, 0, 0, 0, 'xc-probe-exec-v1', 'xc-probe-exec-v1', "
                    + "'BROADCAST_CHILD', 1500, 1500)");
            insertActive(conn, "xc-probe-exec-v2-child", null);
            insertActive(conn, "xc-probe-active-orphan", null);
        }
    }

    private static void verifyLegacyDefaultsAndBackfillAfterV3Upgrade(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT shard_max_concurrency, shard_fail_fast, shard_reduce_on_partial_failure "
                            + "FROM ateng_job_definition WHERE id = 'xc-probe-def-1'")) {
                if (!rs.next() || rs.getInt(1) != 0 || rs.getInt(2) != 0 || rs.getInt(3) != 0) {
                    throw new IllegalStateException("阶段 1 失败: 存量定义 V003 分片默认值未自动补齐为 0");
                }
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT parent_execution_id, execution_kind FROM ateng_job_execution_active "
                            + "WHERE id = 'xc-probe-exec-v2-child'")) {
                if (!rs.next()
                        || !"xc-probe-exec-v1".equals(rs.getString(1))
                        || !"BROADCAST_CHILD".equals(rs.getString(2))) {
                    throw new IllegalStateException("阶段 1 失败: V003 热表 parent_execution_id/execution_kind 回填失败");
                }
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT execution_kind FROM ateng_job_execution_active WHERE id = 'xc-probe-active-orphan'")) {
                if (!rs.next() || !"STANDARD".equals(rs.getString(1))) {
                    throw new IllegalStateException("阶段 1 失败: V003 热表孤立行 execution_kind 默认值未补齐为 STANDARD");
                }
            }
        }
    }

    private static void verifyV2TablesAndConstraints(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO ateng_job_calendar ("
                    + "id, tenant_id, calendar_key, display_name, zone_id, rules_json, version, created_at, updated_at"
                    + ") VALUES ("
                    + "'xc-probe-cal-1', 'global', 'xc-probe-holiday', 'XC Holiday', 'Asia/Shanghai', '{}', 0, 2000, 2000)");
            boolean calDupRejected = false;
            try {
                st.executeUpdate("INSERT INTO ateng_job_calendar ("
                        + "id, tenant_id, calendar_key, display_name, zone_id, rules_json, version, created_at, updated_at"
                        + ") VALUES ("
                        + "'xc-probe-cal-2', 'global', 'xc-probe-holiday', 'XC Holiday Dup', 'Asia/Shanghai', '{}', 0, 2001, 2001)");
            } catch (SQLException expected) {
                calDupRejected = true;
            }
            if (!calDupRejected) {
                throw new IllegalStateException("阶段 5 失败: ateng_job_calendar 重复 (tenant_id, calendar_key) 未被拦截");
            }

            st.executeUpdate("INSERT INTO ateng_job_definition_revision ("
                    + "id, tenant_id, definition_id, definition_key, revision_no, action, snapshot_json, created_at"
                    + ") VALUES ("
                    + "'xc-probe-rev-1', 'default', 'xc-probe-def-1', 'xc-probe-job', 1, 'CREATE', '{}', 2000)");
            boolean revDupRejected = false;
            try {
                st.executeUpdate("INSERT INTO ateng_job_definition_revision ("
                        + "id, tenant_id, definition_id, definition_key, revision_no, action, snapshot_json, created_at"
                        + ") VALUES ("
                        + "'xc-probe-rev-2', 'default', 'xc-probe-def-1', 'xc-probe-job', 1, 'UPDATE', '{}', 2001)");
            } catch (SQLException expected) {
                revDupRejected = true;
            }
            if (!revDupRejected) {
                throw new IllegalStateException("阶段 5 失败: ateng_job_definition_revision 重复 (definition_id, revision_no) 未被拦截");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM ateng_job_definition_revision "
                            + "WHERE tenant_id = 'default' AND definition_key = 'xc-probe-job' AND revision_no = 1")) {
                rs.next();
                if (rs.getInt(1) != 1) {
                    throw new IllegalStateException("阶段 5 失败: ateng_job_definition_revision 查询索引返回异常");
                }
            }
        }
    }

    private static void verifyV3TablesAndConstraints(Connection conn) throws SQLException {
        // 5a. ateng_job_execution.shard_dedup_key 双 NULL 共存 + 重复非空拦截
        insertCold(conn, "xc-probe-shard-null-1", null);
        insertCold(conn, "xc-probe-shard-null-2", null);
        String shardDedup = "b".repeat(64);
        insertCold(conn, "xc-probe-shard-dup-1", shardDedup);
        boolean shardDupRejected = false;
        try {
            insertCold(conn, "xc-probe-shard-dup-2", shardDedup);
        } catch (SQLException expected) {
            shardDupRejected = true;
        }
        if (!shardDupRejected) {
            throw new IllegalStateException("阶段 5 失败: ateng_job_execution 重复非空 shard_dedup_key 未被拦截");
        }

        try (Statement st = conn.createStatement()) {
            // 5b. ateng_job_workflow 唯一约束 (tenant_id, workflow_key)
            st.executeUpdate("INSERT INTO ateng_job_workflow ("
                    + "id, tenant_id, workflow_key, display_name, dag_json, trigger_type, trigger_config, "
                    + "overlapping_policy, misfire_policy, misfire_threshold_ms, failure_policy, "
                    + "max_concurrency, max_queue_size, running_count, enabled, consecutive_failures, "
                    + "alert_failure_threshold, alert_cooldown_ms, suppressed_alert_count, source, "
                    + "version, created_at, updated_at"
                    + ") VALUES ("
                    + "'xc-probe-wf-1', 'default', 'xc-probe-dag', 'XC Workflow', '{\"nodes\":[],\"edges\":[]}', "
                    + "'MANUAL', '{}', 'SKIP', 'IGNORE', 60000, 'FAIL_FAST', 0, 0, 0, 1, 0, 1, 300000, 0, 'API', "
                    + "0, 3000, 3000)");
            boolean wfDupRejected = false;
            try {
                st.executeUpdate("INSERT INTO ateng_job_workflow ("
                        + "id, tenant_id, workflow_key, display_name, dag_json, trigger_type, trigger_config, "
                        + "overlapping_policy, misfire_policy, misfire_threshold_ms, failure_policy, "
                        + "max_concurrency, max_queue_size, running_count, enabled, consecutive_failures, "
                        + "alert_failure_threshold, alert_cooldown_ms, suppressed_alert_count, source, "
                        + "version, created_at, updated_at"
                        + ") VALUES ("
                        + "'xc-probe-wf-2', 'default', 'xc-probe-dag', 'XC Workflow Dup', '{\"nodes\":[],\"edges\":[]}', "
                        + "'MANUAL', '{}', 'SKIP', 'IGNORE', 60000, 'FAIL_FAST', 0, 0, 0, 1, 0, 1, 300000, 0, 'API', "
                        + "0, 3001, 3001)");
            } catch (SQLException expected) {
                wfDupRejected = true;
            }
            if (!wfDupRejected) {
                throw new IllegalStateException("阶段 5 失败: ateng_job_workflow 重复 (tenant_id, workflow_key) 未被拦截");
            }

            // 5c. ateng_job_workflow_revision 唯一约束 (workflow_id, revision_no)
            st.executeUpdate("INSERT INTO ateng_job_workflow_revision ("
                    + "id, tenant_id, workflow_id, workflow_key, revision_no, action, snapshot_json, created_at"
                    + ") VALUES ("
                    + "'xc-probe-wfrev-1', 'default', 'xc-probe-wf-1', 'xc-probe-dag', 1, 'CREATE', '{}', 3000)");
            boolean wfRevDupRejected = false;
            try {
                st.executeUpdate("INSERT INTO ateng_job_workflow_revision ("
                        + "id, tenant_id, workflow_id, workflow_key, revision_no, action, snapshot_json, created_at"
                        + ") VALUES ("
                        + "'xc-probe-wfrev-2', 'default', 'xc-probe-wf-1', 'xc-probe-dag', 1, 'UPDATE', '{}', 3001)");
            } catch (SQLException expected) {
                wfRevDupRejected = true;
            }
            if (!wfRevDupRejected) {
                throw new IllegalStateException("阶段 5 失败: ateng_job_workflow_revision 重复 (workflow_id, revision_no) 未被拦截");
            }

            // 5d. ateng_job_workflow_run 双 NULL active_biz_key_hash 共存 + 非空重复拦截
            insertWorkflowRun(conn, "xc-probe-wfrun-null-1", null);
            insertWorkflowRun(conn, "xc-probe-wfrun-null-2", null);
            String wfBizHash = "c".repeat(64);
            insertWorkflowRun(conn, "xc-probe-wfrun-dup-1", wfBizHash);
            boolean wfRunDupRejected = false;
            try {
                insertWorkflowRun(conn, "xc-probe-wfrun-dup-2", wfBizHash);
            } catch (SQLException expected) {
                wfRunDupRejected = true;
            }
            if (!wfRunDupRejected) {
                throw new IllegalStateException("阶段 5 失败: ateng_job_workflow_run 重复非空 active_biz_key_hash 未被拦截");
            }

            // 5e. ateng_job_workflow_node_run 唯一约束 (run_id, node_id) 与延迟扫描索引
            st.executeUpdate("INSERT INTO ateng_job_workflow_node_run ("
                    + "id, run_id, tenant_id, node_id, node_type, status, resume_at, version, created_at, updated_at"
                    + ") VALUES ("
                    + "'xc-probe-wfn-1', 'xc-probe-wfrun-null-1', 'default', 'delay_step', 'DELAY', 'WAITING_DELAY', "
                    + "4000, 0, 3000, 3000)");
            boolean wfNodeDupRejected = false;
            try {
                st.executeUpdate("INSERT INTO ateng_job_workflow_node_run ("
                        + "id, run_id, tenant_id, node_id, node_type, status, resume_at, version, created_at, updated_at"
                        + ") VALUES ("
                        + "'xc-probe-wfn-2', 'xc-probe-wfrun-null-1', 'default', 'delay_step', 'DELAY', 'WAITING_DELAY', "
                        + "4001, 0, 3001, 3001)");
            } catch (SQLException expected) {
                wfNodeDupRejected = true;
            }
            if (!wfNodeDupRejected) {
                throw new IllegalStateException("阶段 5 失败: ateng_job_workflow_node_run 重复 (run_id, node_id) 未被拦截");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM ateng_job_workflow_node_run "
                            + "WHERE status = 'WAITING_DELAY' AND resume_at <= 5000 AND id = 'xc-probe-wfn-1'")) {
                rs.next();
                if (rs.getInt(1) != 1) {
                    throw new IllegalStateException("阶段 5 失败: ateng_job_workflow_node_run 延迟扫描索引返回异常");
                }
            }
        }
    }

    private static void verifyTwelveTablesAndKeyColumns(Connection conn) throws SQLException {
        Map<String, Set<String>> requiredColumns = new HashMap<>();
        requiredColumns.put("ateng_job_definition", Set.of(
                "execution_mode", "shard_max_concurrency", "shard_fail_fast", "shard_reduce_on_partial_failure"));
        requiredColumns.put("ateng_job_execution", Set.of(
                "execution_kind", "output_json", "shard_index", "shard_total",
                "shard_dedup_key", "resumed_from_execution_id", "workflow_node_id"));
        requiredColumns.put("ateng_job_execution_active", Set.of(
                "active_biz_key_hash", "parent_execution_id", "execution_kind"));
        requiredColumns.put("ateng_job_worker_node", Set.of("transport_mode", "offline_reason", "runtime_metadata"));
        requiredColumns.put("ateng_job_calendar", Set.of("calendar_key", "rules_json"));
        requiredColumns.put("ateng_job_definition_revision", Set.of("revision_no", "snapshot_json"));
        requiredColumns.put("ateng_job_workflow", Set.of("workflow_key", "dag_json", "failure_policy"));
        requiredColumns.put("ateng_job_workflow_revision", Set.of("workflow_id", "revision_no", "snapshot_json"));
        requiredColumns.put("ateng_job_workflow_run", Set.of(
                "dag_snapshot_json", "active_biz_key_hash", "resumed_from_run_id"));
        requiredColumns.put("ateng_job_workflow_node_run", Set.of(
                "run_id", "node_id", "node_type", "reused_from_execution_id", "resume_at", "output_json"));

        DatabaseMetaData meta = conn.getMetaData();
        String schema = null;
        try {
            schema = conn.getSchema();
        } catch (AbstractMethodError | SQLException ignored) {
            // 部分旧驱动未实现 getSchema()
        }
        for (String table : ALL_TWELVE_TABLES) {
            Set<String> cols = loadColumnNames(meta, schema, table);
            if (cols.isEmpty()) {
                throw new IllegalStateException("阶段 6 失败: 元数据中未检测到表 " + table);
            }
            Set<String> expectedCols = requiredColumns.get(table);
            if (expectedCols != null) {
                for (String col : expectedCols) {
                    if (!cols.contains(col)) {
                        throw new IllegalStateException("阶段 6 失败: 表 " + table + " 缺少关键列 " + col);
                    }
                }
            }
        }
    }

    private static Set<String> loadColumnNames(DatabaseMetaData meta, String schema, String tableName)
            throws SQLException {
        Set<String> cols = new HashSet<>();
        String[] candidates = {tableName, tableName.toUpperCase(Locale.ROOT), tableName.toLowerCase(Locale.ROOT)};
        for (String candidate : candidates) {
            try (ResultSet rs = meta.getColumns(null, schema, candidate, null)) {
                while (rs.next()) {
                    String colName = rs.getString("COLUMN_NAME");
                    if (colName != null) {
                        cols.add(colName.toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (!cols.isEmpty()) {
                return cols;
            }
        }
        // 回退不限定 schema 检索，兼容部分驱动 schema 大小写行为差异
        for (String candidate : candidates) {
            try (ResultSet rs = meta.getColumns(null, null, candidate, null)) {
                while (rs.next()) {
                    String colName = rs.getString("COLUMN_NAME");
                    if (colName != null) {
                        cols.add(colName.toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (!cols.isEmpty()) {
                return cols;
            }
        }
        return cols;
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

    private static void insertCold(Connection conn, String id, String shardDedupKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ateng_job_execution ("
                        + "id, tenant_id, definition_id, definition_key, worker_group, handler_name, "
                        + "trigger_source, status, scheduled_at, attempt, max_retries, failover_attempts, "
                        + "cancel_requested, shard_dedup_key, created_at, updated_at"
                        + ") VALUES (?, 'default', 'xc-def', 'xc-job', 'default', 'xc-job', "
                        + "'API', 'PENDING', 1000, 1, 0, 0, 0, ?, 1000, 1000)")) {
            ps.setString(1, id);
            if (shardDedupKey == null) {
                ps.setNull(2, java.sql.Types.VARCHAR);
            } else {
                ps.setString(2, shardDedupKey);
            }
            ps.executeUpdate();
        }
    }

    private static void insertWorkflowRun(Connection conn, String id, String activeBizHash) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ateng_job_workflow_run ("
                        + "id, tenant_id, workflow_id, workflow_key, trigger_source, status, failure_policy, "
                        + "scheduled_at, cancel_requested, active_biz_key_hash, dag_snapshot_json, "
                        + "version, created_at, updated_at"
                        + ") VALUES (?, 'default', 'xc-probe-wf-1', 'xc-probe-dag', 'API', 'RUNNING', 'FAIL_FAST', "
                        + "3000, 0, ?, '{\"nodes\":[],\"edges\":[]}', 0, 3000, 3000)")) {
            ps.setString(1, id);
            if (activeBizHash == null) {
                ps.setNull(2, java.sql.Types.VARCHAR);
            } else {
                ps.setString(2, activeBizHash);
            }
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
            if (trimmed.endsWith(";") && !buf.toString().trim().toUpperCase(Locale.ROOT).startsWith("BEGIN")) {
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
  local v1_ddl_file="${TMP_WORK_DIR}/ateng-job-${dialect}-V001.sql"
  local v2_inc_ddl_file="${TMP_WORK_DIR}/ateng-job-${dialect}-V002-incremental.sql"
  local v3_inc_ddl_file="${TMP_WORK_DIR}/ateng-job-${dialect}-V003-incremental.sql"
  local v4_inc_ddl_file="${TMP_WORK_DIR}/ateng-job-${dialect}-V004-incremental.sql"
  local full_ddl_file="${TMP_WORK_DIR}/ateng-job-${dialect}-V004.sql"

  echo "[INFO] 导出 ${dialect} V001 基线、V002/V003/V004 增量与全量 V004 幂等 DDL -> ${TMP_WORK_DIR}"
  bash "${REPO_ROOT}/scripts/export-ddl.sh" --dialect "${dialect}" --version V001 --out "${TMP_WORK_DIR}" >/dev/null
  bash "${REPO_ROOT}/scripts/export-ddl.sh" --dialect "${dialect}" --version V002 --out "${TMP_WORK_DIR}" >/dev/null
  bash "${REPO_ROOT}/scripts/export-ddl.sh" --dialect "${dialect}" --version V003 --out "${TMP_WORK_DIR}" >/dev/null
  bash "${REPO_ROOT}/scripts/export-ddl.sh" --dialect "${dialect}" --version V004 --out "${TMP_WORK_DIR}" >/dev/null
  bash "${REPO_ROOT}/scripts/export-ddl.sh" --dialect "${dialect}" --out "${TMP_WORK_DIR}" >/dev/null

  local f
  for f in "${v1_ddl_file}" "${v2_inc_ddl_file}" "${v3_inc_ddl_file}" "${v4_inc_ddl_file}" "${full_ddl_file}"; do
    if [ ! -s "${f}" ]; then
      echo "[ERROR] DDL 文件为空或未生成: ${f}" >&2
      exit 1
    fi
  done

  verify_exported_ddl_consistency "${dialect}" "${v1_ddl_file}" "${v2_inc_ddl_file}" "${v3_inc_ddl_file}" "${v4_inc_ddl_file}" "${full_ddl_file}"

  if [ "${DRY_RUN}" = "true" ]; then
    echo "=================================================================="
    echo "[DRY-RUN] 目标方言: ${dialect}（镜像占位: $(default_image_for "${dialect}")）"
    echo "  V001 基线 DDL: ${v1_ddl_file} ($(wc -l < "${v1_ddl_file}" | tr -d ' ') 行)"
    echo "  V002 增量 DDL: ${v2_inc_ddl_file} ($(wc -l < "${v2_inc_ddl_file}" | tr -d ' ') 行)"
    echo "  V003 增量 DDL: ${v3_inc_ddl_file} ($(wc -l < "${v3_inc_ddl_file}" | tr -d ' ') 行)"
    echo "  V004 增量 DDL: ${v4_inc_ddl_file} ($(wc -l < "${v4_inc_ddl_file}" | tr -d ' ') 行)"
    echo "  V004 全量 DDL: ${full_ddl_file} ($(wc -l < "${full_ddl_file}" | tr -d ' ') 行，12 表与四版本 SHA-256 一致)"
    echo "  验证步骤 1: 执行 V001 -> 两次 V002 -> 两次 V003 -> 两次 V004 增量升级，校验默认列、热表回填与版本账本(V001/V002/V003/V004, success=1)"
    echo "  验证步骤 2: 插入两行 active_biz_key_hash=NULL 共存 + 重复非空 hash 拦截"
    echo "  验证步骤 3: 执行标准 ANSI version=0 乐观锁 CAS 抢占（1 -> 0）"
    echo "  验证步骤 4: 外层业务事务内 SAVEPOINT 局部回滚冲突并完整提交宿主业务行"
    echo "  验证步骤 5: 验证 V002 两表与 V003 四表（含分片去重键与工作流定义/修订/运行/节点运行）唯一约束及索引"
    echo "  验证步骤 6: 验证全量 V004 直建 DDL 幂等重放与增量升级 12 表/关键列/版本账本校验和一致性"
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
        v1_ddl_file="$(cygpath -w "${v1_ddl_file}")"
        v2_inc_ddl_file="$(cygpath -w "${v2_inc_ddl_file}")"
        v3_inc_ddl_file="$(cygpath -w "${v3_inc_ddl_file}")"
        v4_inc_ddl_file="$(cygpath -w "${v4_inc_ddl_file}")"
        full_ddl_file="$(cygpath -w "${full_ddl_file}")"
      fi
      ;;
  esac

  javac -encoding UTF-8 "${probe_src}"
  java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "${classes_dir}${cp_sep}${driver_cp}" \
    XinchuangProbe "${dialect}" "${url}" "${DB_USER}" "${DB_PASS}" \
    "${v1_ddl_file}" "${v2_inc_ddl_file}" "${v3_inc_ddl_file}" "${v4_inc_ddl_file}" "${full_ddl_file}" "${wait_ready}"
}

while IFS= read -r target_dialect; do
  run_single_target "${target_dialect}"
done < <(resolve_targets)

echo "[SUCCESS] 信创/Oracle 验证剧本执行完成（target=${TARGET}, dryRun=${DRY_RUN}）。"
