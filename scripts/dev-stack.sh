#!/usr/bin/env bash
# ==============================================================================
# 本地前后端热更新联调启动脚本：并行拉起示例后端与 Vite React 19 控制台
#
# @author Ateng
# @since 2026-12-28
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
CONSOLE_DIR="${REPO_ROOT}/ateng-job-console"

BACKEND_PORT=8080
FRONTEND_PORT=5173
CONTEXT_PATH=""
BASE_PATH="/ateng-job"
DRY_RUN=false

print_help() {
  cat <<'EOF'
用法: bash scripts/dev-stack.sh [选项]

选项:
  --backend-port <port>   示例后端 HTTP 端口（默认 8080）
  --frontend-port <port>  Vite 前端热更新端口（默认 5173）
  --context-path <path>   后端 server.servlet.context-path（默认空，例 /biz-app）
  --base-path <path>      控制台 ateng.job.console.base-path（默认 /ateng-job）
  --dry-run               仅打印将要执行的命令与访问地址，不实际启动进程
  -h, --help              显示帮助信息

示例:
  bash scripts/dev-stack.sh
  bash scripts/dev-stack.sh --context-path /biz-app --base-path /ops-job
  bash scripts/dev-stack.sh --dry-run
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --backend-port)
      if [ -z "${2:-}" ] || ! [[ "$2" =~ ^[0-9]+$ ]] || [ "$2" -lt 1 ] || [ "$2" -gt 65535 ]; then
        echo "[ERROR] --backend-port 需要 1..65535 范围内的端口号" >&2
        exit 1
      fi
      BACKEND_PORT="$2"
      shift 2
      ;;
    --frontend-port)
      if [ -z "${2:-}" ] || ! [[ "$2" =~ ^[0-9]+$ ]] || [ "$2" -lt 1 ] || [ "$2" -gt 65535 ]; then
        echo "[ERROR] --frontend-port 需要 1..65535 范围内的端口号" >&2
        exit 1
      fi
      FRONTEND_PORT="$2"
      shift 2
      ;;
    --context-path)
      if [ $# -lt 2 ]; then
        echo "[ERROR] --context-path 缺少路径参数（如需清空请显式传 \"\"）" >&2
        exit 1
      fi
      CONTEXT_PATH="$2"
      shift 2
      ;;
    --base-path)
      if [ -z "${2:-}" ]; then
        echo "[ERROR] --base-path 缺少路径值" >&2
        exit 1
      fi
      BASE_PATH="$2"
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

if [ -z "${CONTEXT_PATH}" ] || [ "${CONTEXT_PATH}" = "/" ]; then
  NORMALIZED_CTX=""
else
  NORMALIZED_CTX="/${CONTEXT_PATH#/}"
  NORMALIZED_CTX="${NORMALIZED_CTX%/}"
fi
NORMALIZED_BASE="/${BASE_PATH#/}"
NORMALIZED_BASE="${NORMALIZED_BASE%/}"
if [ -z "${NORMALIZED_BASE}" ]; then
  NORMALIZED_BASE="/"
fi
BACKEND_ORIGIN="http://127.0.0.1:${BACKEND_PORT}"
if [ "${NORMALIZED_BASE}" = "/" ]; then
  EFFECTIVE_BASE="${NORMALIZED_CTX}"
  CONSOLE_URL="http://127.0.0.1:${FRONTEND_PORT}${NORMALIZED_CTX}/"
else
  EFFECTIVE_BASE="${NORMALIZED_CTX}${NORMALIZED_BASE}"
  CONSOLE_URL="http://127.0.0.1:${FRONTEND_PORT}${EFFECTIVE_BASE}/"
fi

BACKEND_ARGS="--server.port=${BACKEND_PORT} --ateng.job.console.base-path=${NORMALIZED_BASE}"
if [ -n "${NORMALIZED_CTX}" ]; then
  BACKEND_ARGS="${BACKEND_ARGS} --server.servlet.context-path=${NORMALIZED_CTX}"
fi

echo "[INFO] 后端地址: ${BACKEND_ORIGIN}${EFFECTIVE_BASE}/api/v1"
echo "[INFO] 前端热更新: ${CONSOLE_URL}"

if [ "${DRY_RUN}" = "true" ]; then
  echo "[DRY-RUN] 后端命令: ./mvnw -B -pl samples/sample-embedded-quickstart -am package -DskipTests && java -jar samples/sample-embedded-quickstart/target/sample-embedded-quickstart-1.1.0-SNAPSHOT.jar ${BACKEND_ARGS}"
  echo "[DRY-RUN] 前端命令: VITE_BACKEND_ORIGIN=\"${BACKEND_ORIGIN}\" VITE_CONSOLE_BASE_PATH=\"${EFFECTIVE_BASE}\" VITE_DEV_PORT=\"${FRONTEND_PORT}\" pnpm --dir \"${CONSOLE_DIR}\" run dev"
  exit 0
fi

if ! command -v java >/dev/null 2>&1; then
  echo "[ERROR] 未检测到 java 命令，请先安装 JDK 17+。" >&2
  exit 1
fi
if ! command -v pnpm >/dev/null 2>&1; then
  echo "[ERROR] 未检测到 pnpm 命令，请先安装 pnpm。" >&2
  exit 1
fi

if [ ! -d "${CONSOLE_DIR}/node_modules" ]; then
  echo "[INFO] 首次运行，正在安装控制台依赖..."
  pnpm --dir "${CONSOLE_DIR}" install --frozen-lockfile
fi

BACKEND_PID=""
FRONTEND_PID=""

cleanup() {
  local exit_code=$?
  trap - INT TERM EXIT
  if [ -n "${FRONTEND_PID}" ] && kill -0 "${FRONTEND_PID}" 2>/dev/null; then
    kill "${FRONTEND_PID}" 2>/dev/null || true
  fi
  if [ -n "${BACKEND_PID}" ] && kill -0 "${BACKEND_PID}" 2>/dev/null; then
    kill "${BACKEND_PID}" 2>/dev/null || true
  fi
  wait 2>/dev/null || true
  exit "${exit_code}"
}

trap cleanup INT TERM EXIT

(
  cd "${REPO_ROOT}"
  ./mvnw -B -pl samples/sample-embedded-quickstart -am package -DskipTests
  JAR_PATH="$(ls -1t samples/sample-embedded-quickstart/target/sample-embedded-quickstart-*.jar 2>/dev/null | awk '!/-(sources|javadoc)\.jar$/ && !/\.original$/ { if (!found) { print; found=1 } }' || true)"
  if [ -z "${JAR_PATH}" ]; then
    echo "[ERROR] 构建完成后未找到 sample-embedded-quickstart 可执行 JAR" >&2
    exit 1
  fi
  # shellcheck disable=SC2086
  exec java -jar "${JAR_PATH}" ${BACKEND_ARGS}
) &
BACKEND_PID=$!

(
  export VITE_BACKEND_ORIGIN="${BACKEND_ORIGIN}"
  export VITE_CONSOLE_BASE_PATH="${EFFECTIVE_BASE:-/}"
  export VITE_DEV_PORT="${FRONTEND_PORT}"
  exec pnpm --dir "${CONSOLE_DIR}" run dev
) &
FRONTEND_PID=$!

echo "[INFO] 已并行启动后端 (PID=${BACKEND_PID}) 与前端 (PID=${FRONTEND_PID})，按 Ctrl+C 同步退出。"
set +e
wait -n "${BACKEND_PID}" "${FRONTEND_PID}"
FIRST_EXIT=$?
set -e
exit "${FIRST_EXIT}"
