#!/usr/bin/env bash
# ==============================================================================
# 零 Docker 本地 3 副本嵌入式集群启动脚本（共享外部 PostgreSQL 或指定 JDBC URL）
#
# @author Ateng
# @since 2026-12-28
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
JAR_DIR="${SCRIPT_DIR}/target"
resolve_jar() {
  ls -1t "${JAR_DIR}"/sample-embedded-cluster-*.jar 2>/dev/null | awk '!/-(sources|javadoc)\.jar$/ && !/\.original$/ { if (!found) { print; found=1 } }' || true
}
JAR_PATH="$(resolve_jar)"
if [ -z "${JAR_PATH}" ]; then
  JAR_PATH="${JAR_DIR}/sample-embedded-cluster-*.jar"
fi

JDBC_URL="${SPRING_DATASOURCE_URL:-jdbc:postgresql://127.0.0.1:5432/ateng_job}"
DB_USER="${SPRING_DATASOURCE_USERNAME:-ateng_job}"
DB_PASS="${SPRING_DATASOURCE_PASSWORD:-YOUR_DB_PASSWORD}"
DRY_RUN=false

print_help() {
  cat <<'EOF'
用法: bash samples/sample-embedded-cluster/run-cluster.sh [选项]

选项:
  --jdbc-url <url>    共享数据库 JDBC URL（默认读取 SPRING_DATASOURCE_URL）
  --db-user <user>    数据库用户名（默认读取 SPRING_DATASOURCE_USERNAME）
  --db-pass <pass>    数据库密码（默认读取 SPRING_DATASOURCE_PASSWORD）
  --dry-run           仅打印拟启动的 3 节点命令，不实际拉起进程
  -h, --help          显示帮助信息
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --jdbc-url)
      [ -n "${2:-}" ] || { echo "[ERROR] --jdbc-url 缺少参数" >&2; exit 1; }
      JDBC_URL="$2"
      shift 2
      ;;
    --db-user)
      [ -n "${2:-}" ] || { echo "[ERROR] --db-user 缺少参数" >&2; exit 1; }
      DB_USER="$2"
      shift 2
      ;;
    --db-pass)
      [ $# -ge 2 ] || { echo "[ERROR] --db-pass 缺少参数" >&2; exit 1; }
      DB_PASS="$2"
      shift 2
      ;;
    --dry-run)
      DRY_RUN=true
      shift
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

echo "[INFO] 共享库 JDBC URL: ${JDBC_URL}"
if [ "${DRY_RUN}" = "true" ]; then
  for i in 1 2 3; do
    PORT=$((18100 + i))
    echo "[DRY-RUN] java -jar ${JAR_PATH} --server.port=${PORT} --ateng.job.node-id=cluster-node-${i} --spring.datasource.url=${JDBC_URL} --spring.datasource.username=${DB_USER}"
  done
  exit 0
fi

if [ ! -f "${JAR_PATH}" ]; then
  echo "[INFO] 未检测到可执行 JAR，正在构建 sample-embedded-cluster..."
  (cd "${REPO_ROOT}" && ./mvnw -B -pl samples/sample-embedded-cluster -am package -DskipTests)
  JAR_PATH="$(resolve_jar)"
  [ -f "${JAR_PATH}" ] || { echo "[ERROR] 构建完成后仍未找到可执行 JAR: ${JAR_DIR}" >&2; exit 1; }
fi

PIDS=()
cleanup() {
  local code=$?
  trap - INT TERM EXIT
  for pid in "${PIDS[@]}"; do
    if kill -0 "${pid}" 2>/dev/null; then
      kill "${pid}" 2>/dev/null || true
    fi
  done
  wait 2>/dev/null || true
  exit "${code}"
}
trap cleanup INT TERM EXIT

for i in 1 2 3; do
  PORT=$((18100 + i))
  SPRING_DATASOURCE_URL="${JDBC_URL}" \
  SPRING_DATASOURCE_USERNAME="${DB_USER}" \
  SPRING_DATASOURCE_PASSWORD="${DB_PASS}" \
  java -Xms128m -Xmx256m -jar "${JAR_PATH}" \
    --server.port="${PORT}" \
    --ateng.job.node-id="cluster-node-${i}" &
  PIDS+=("$!")
  echo "[INFO] 已启动 cluster-node-${i} (PID=${PIDS[-1]}, port=${PORT})"
done

echo "[INFO] 3 副本嵌入式集群已启动（18101/18102/18103），按 Ctrl+C 全部停止。"
wait
