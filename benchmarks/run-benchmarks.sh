#!/usr/bin/env bash
# ==============================================================================
# ateng-job 公开可复现性能基准测试一键运行脚本：
#   自动校验/拉起 Docker Compose 压测基础设施（PG 16 / MySQL 8.0 / Redis 7 / Loki 3.7 / MinIO），
#   构建必要本地快照与独立服务端 Fat Jar，运行纯 Java 基准 Runner 并生成结构化 Markdown 报告。
#
# @author Ateng
# @since 2026-12-30
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
COMPOSE_FILE="${SCRIPT_DIR}/docker-compose.yml"

SUITE="all"
QUICK_MODE=false
VIRTUAL_THREADS=false
OUTPUT_PATH="${SCRIPT_DIR}/RESULTS.md"
SKIP_COMPOSE=false
KEEP_INFRA=false
SKIP_BUILD=false
DRY_RUN=false

print_help() {
  cat <<'EOF'
用法: bash benchmarks/run-benchmarks.sh [选项]

选项:
  --suite <name>       压测套件：all（默认）| rdbms | redis | http-pull | logs
  --quick              启用快速档位（缩减样本量，便于开发机/CI 快速验证）
  --virtual-threads    开启 JDK 21/25 虚拟线程执行器模式
  --output <path>      报告输出路径（默认 benchmarks/RESULTS.md）
  --skip-compose       跳过自动起停 docker compose（复用已运行的外部基础设施）
  --keep-infra         压测结束后保留 Docker 容器以便复查数据
  --skip-build         跳过前置 Maven 本地快照与 Fat Jar 构建
  --dry-run            仅打印执行计划与参数，不拉起容器也不执行压测
  -h, --help           显示帮助信息
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --suite)
      [ -n "${2:-}" ] || { echo "[ERROR] --suite 缺少参数" >&2; exit 1; }
      SUITE="$2"
      shift 2
      ;;
    --quick)
      QUICK_MODE=true
      shift
      ;;
    --virtual-threads)
      VIRTUAL_THREADS=true
      shift
      ;;
    --output)
      [ -n "${2:-}" ] || { echo "[ERROR] --output 缺少参数" >&2; exit 1; }
      OUTPUT_PATH="$2"
      shift 2
      ;;
    --skip-compose)
      SKIP_COMPOSE=true
      shift
      ;;
    --keep-infra)
      KEEP_INFRA=true
      shift
      ;;
    --skip-build)
      SKIP_BUILD=true
      shift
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
      echo "[ERROR] 未知选项: $1" >&2
      print_help >&2
      exit 1
      ;;
  esac
done

case "${SUITE}" in
  all|rdbms|redis|http-pull|logs)
    ;;
  *)
    echo "[ERROR] 非法套件名 [${SUITE}]，允许值: all | rdbms | redis | http-pull | logs" >&2
    exit 1
    ;;
esac

if [ "${DRY_RUN}" = "true" ]; then
  echo "[DRY-RUN] 仓库根目录: ${REPO_ROOT}"
  echo "[DRY-RUN] Compose 文件: ${COMPOSE_FILE}"
  echo "[DRY-RUN] 压测套件: ${SUITE} (quick=${QUICK_MODE}, virtualThreads=${VIRTUAL_THREADS})"
  echo "[DRY-RUN] 报告输出: ${OUTPUT_PATH}"
  echo "[DRY-RUN] 1) 安装本地快照依赖并构建 ateng-job-server Fat Jar (skipBuild=${SKIP_BUILD})"
  echo "[DRY-RUN] 2) 启动 PostgreSQL 16 + MySQL 8.0 + Redis 7 + Grafana Loki 3.7 + MinIO (skipCompose=${SKIP_COMPOSE})"
  echo "[DRY-RUN] 3) 执行纯 Java AtengJobBenchmarkRunner 生成 Markdown 报告"
  echo "[DRY-RUN] 4) 清理临时容器与匿名卷 (keepInfra=${KEEP_INFRA})"
  exit 0
fi

MVNW="${REPO_ROOT}/mvnw"
if [ ! -x "${MVNW}" ] && [ -f "${REPO_ROOT}/mvnw.cmd" ]; then
  MVNW="${REPO_ROOT}/mvnw.cmd"
fi

if [ "${SKIP_BUILD}" != "true" ]; then
  echo "=== 1. 安装本地快照依赖并构建 ateng-job-server Fat Jar ==="
  (
    cd "${REPO_ROOT}"
    "${MVNW}" -B -pl ateng-job-bom,ateng-job-server,ateng-job-plugins/ateng-job-transport-http,ateng-job-plugins/ateng-job-plugin-wakeup-redis,ateng-job-plugins/ateng-job-plugin-log-loki,ateng-job-plugins/ateng-job-plugin-log-s3 -am install -DskipTests
  )
fi

SERVER_JAR="$(find "${REPO_ROOT}/ateng-job-server/target" -maxdepth 1 -name 'ateng-job-server-*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' | head -n 1 || true)"
if [ "${SUITE}" = "all" ] || [ "${SUITE}" = "http-pull" ]; then
  if [ -z "${SERVER_JAR}" ] || [ ! -f "${SERVER_JAR}" ]; then
    echo "[ERROR] 未找到 ateng-job-server 可执行 Fat Jar，请移除 --skip-build 或先打包 ateng-job-server。" >&2
    exit 1
  fi
fi

cleanup() {
  if [ "${SKIP_COMPOSE}" != "true" ] && [ "${KEEP_INFRA}" != "true" ]; then
    echo "=== 清理压测 Docker 基础设施容器与卷 ==="
    docker compose -f "${COMPOSE_FILE}" down -v --remove-orphans >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

wait_http_endpoint() {
  local url="$1"
  local label="$2"
  for _ in $(seq 1 60); do
    if curl -fsS "${url}" >/dev/null 2>&1; then
      echo "[OK] ${label} 已就绪 (${url})"
      return 0
    fi
    sleep 1
  done
  echo "[ERROR] 等待 ${label} 就绪超时: ${url}" >&2
  return 1
}

if [ "${SKIP_COMPOSE}" != "true" ]; then
  echo "=== 2. 启动压测基础设施容器（PG 16 / MySQL 8.0 / Redis 7 / Loki 3.7 / MinIO） ==="
  docker compose -f "${COMPOSE_FILE}" up -d --wait
  wait_http_endpoint "http://127.0.0.1:${BENCH_LOKI_PORT:-23100}/ready" "Grafana Loki 3.7"
  wait_http_endpoint "http://127.0.0.1:${BENCH_MINIO_PORT:-29000}/minio/health/live" "MinIO S3"
fi

RUNNER_ARGS=(--suite "${SUITE}" --output "${OUTPUT_PATH}")
if [ "${QUICK_MODE}" = "true" ]; then
  RUNNER_ARGS+=(--quick)
fi
if [ "${VIRTUAL_THREADS}" = "true" ]; then
  RUNNER_ARGS+=(--virtual-threads)
fi
if [ -n "${SERVER_JAR}" ]; then
  RUNNER_ARGS+=(--server-jar "${SERVER_JAR}")
fi

echo "=== 3. 运行纯 Java 基准压测套件 (${SUITE}) ==="
(
  cd "${REPO_ROOT}"
  "${MVNW}" -B -f "${SCRIPT_DIR}/pom.xml" test-compile exec:java -Dexec.args="${RUNNER_ARGS[*]}"
)

echo "=== 完成：基准报告已生成于 ${OUTPUT_PATH} ==="
