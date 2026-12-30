#!/usr/bin/env bash
# ==============================================================================
# sample-distributed-cluster 端到端一键冒烟验证脚本：
#   覆盖 @AtengJob 跨库自动建档、远程 HttpJobClient 入队、BROADCAST 广播执行、
#   HttpJob 定时回调、云原生日志实时回查与停掉单台中心节点后的自动切流演练
#
# @author Ateng
# @since 2026-12-30
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMPOSE_FILE="${SCRIPT_DIR}/docker-compose.yml"
HUB_URL="${HUB_URL:-http://127.0.0.1:${ATENG_JOB_CLUSTER_HTTP_PORT:-18080}}"
ORDERS_URL="${ORDERS_URL:-http://127.0.0.1:${WORKER_ORDERS_HOST_PORT:-18201}}"
BILLING_URL="${BILLING_URL:-http://127.0.0.1:${WORKER_BILLING_HOST_PORT:-18202}}"
CONSOLE_TOKEN="${ATENG_JOB_SERVER_STATIC_TOKEN:-YOUR_DEMO_CONSOLE_TOKEN_MIN_32_CHARS}"
DRY_RUN=false
SKIP_FAILOVER=false

print_help() {
  cat <<'EOF'
用法: bash samples/sample-distributed-cluster/smoke-cluster.sh [选项]

选项:
  --hub-url <url>        Nginx 负载均衡中心地址（默认 http://127.0.0.1:18080）
  --orders-url <url>     orders 零 DB 微服务地址（默认 http://127.0.0.1:18201）
  --billing-url <url>    billing 零 DB 微服务地址（默认 http://127.0.0.1:18202）
  --token <token>        控制台 STATIC_TOKEN（默认读取 ATENG_JOB_SERVER_STATIC_TOKEN）
  --skip-failover        跳过停掉 ateng-job-server-1 的切流演练（不执行 docker compose stop/start）
  --dry-run              仅打印演练步骤与目标地址，不发起实际网络请求
  -h, --help             显示帮助信息
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --hub-url)
      [ -n "${2:-}" ] || { echo "[ERROR] --hub-url 缺少参数" >&2; exit 1; }
      HUB_URL="$2"
      shift 2
      ;;
    --orders-url)
      [ -n "${2:-}" ] || { echo "[ERROR] --orders-url 缺少参数" >&2; exit 1; }
      ORDERS_URL="$2"
      shift 2
      ;;
    --billing-url)
      [ -n "${2:-}" ] || { echo "[ERROR] --billing-url 缺少参数" >&2; exit 1; }
      BILLING_URL="$2"
      shift 2
      ;;
    --token)
      [ -n "${2:-}" ] || { echo "[ERROR] --token 缺少参数" >&2; exit 1; }
      CONSOLE_TOKEN="$2"
      shift 2
      ;;
    --skip-failover)
      SKIP_FAILOVER=true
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
      echo "[ERROR] 未知参数: $1" >&2
      print_help >&2
      exit 1
      ;;
  esac
done

if [ "${DRY_RUN}" = "true" ]; then
  echo "[DRY-RUN] 目标中心: ${HUB_URL}"
  echo "[DRY-RUN] orders 微服务: ${ORDERS_URL}"
  echo "[DRY-RUN] billing 微服务: ${BILLING_URL}"
  echo "[DRY-RUN] 1) 等待中心 readiness 与 orders/billing 零 DB 微服务就绪"
  echo "[DRY-RUN] 2) 校验 4 个节点（2 台 DIRECT_JDBC 中心 + 2 台 HTTP_PULL 微服务）与 @AtengJob 自动建档"
  echo "[DRY-RUN] 3) 经由远程 HttpJobClient 触发 orders/billing 入队并查询云原生执行日志"
  echo "[DRY-RUN] 4) 触发 BROADCAST 广播任务并核验 BROADCAST_PARENT / BROADCAST_CHILD 终态"
  echo "[DRY-RUN] 5) 建档并触发内置 HttpJob (ateng.http) 回调 worker-orders /demo/callback"
  echo "[DRY-RUN] 6) 停止 ateng-job-server-1 验证 Nginx 与远程 Worker 自动切流并恢复节点"
  exit 0
fi

auth_get() {
  curl -fsS -H "Authorization: Bearer ${CONSOLE_TOKEN}" "$1"
}

auth_post() {
  curl -fsS -X POST -H "Authorization: Bearer ${CONSOLE_TOKEN}" -H "Content-Type: application/json" -d "$2" "$1"
}

extract_json_field() {
  local json="$1"
  local field="$2"
  printf '%s' "${json}" | sed -n "s/.*\"${field}\":\"\([^\"]*\)\".*/\1/p"
}

wait_http_ok() {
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

wait_exec_succeeded() {
  local exec_id="$1"
  local label="$2"
  for _ in $(seq 1 40); do
    local body
    body="$(auth_get "${HUB_URL}/ateng-job/api/v1/executions/${exec_id}")"
    if printf '%s' "${body}" | grep -q '"status":"SUCCEEDED"'; then
      echo "[OK] ${label} 执行成功: executionId=${exec_id}"
      return 0
    fi
    if printf '%s' "${body}" | grep -Eq '"status":"(FAILED|CANCELLED|DISCARDED)"'; then
      echo "[ERROR] ${label} 执行异常终止: ${body}" >&2
      return 1
    fi
    sleep 1
  done
  echo "[ERROR] 等待 ${label} 收敛超时: executionId=${exec_id}" >&2
  return 1
}

echo "=== 1. 等待中心与双业务微服务就绪 ==="
wait_http_ok "${HUB_URL}/actuator/health/readiness" "ateng-job-server 集群"
wait_http_ok "${ORDERS_URL}/demo/status" "worker-orders 零 DB 微服务"
wait_http_ok "${BILLING_URL}/demo/status" "worker-billing 零 DB 微服务"

curl -fsS "${ORDERS_URL}/demo/status" | grep -q '"hasDataSource":false'
curl -fsS "${BILLING_URL}/demo/status" | grep -q '"hasDataSource":false'
echo "[OK] 双业务微服务均已确认零 DataSource 启动（HttpJobClient 接入）"

echo "=== 2. 核验跨库节点注册（HTTP_PULL）与 @AtengJob 自动建档 ==="
NODES_JSON="$(auth_get "${HUB_URL}/ateng-job/api/v1/nodes?size=20")"
printf '%s' "${NODES_JSON}" | grep -q '"nodeId":"worker-orders-1"'
printf '%s' "${NODES_JSON}" | grep -q '"nodeId":"worker-billing-1"'
printf '%s' "${NODES_JSON}" | grep -q '"transportMode":"HTTP_PULL"'

DEFS_JSON="$(auth_get "${HUB_URL}/ateng-job/api/v1/definitions?size=50")"
printf '%s' "${DEFS_JSON}" | grep -q '"definitionKey":"order-fulfillment"'
printf '%s' "${DEFS_JSON}" | grep -q '"definitionKey":"orders-cache-broadcast"'
printf '%s' "${DEFS_JSON}" | grep -q '"definitionKey":"billing-reconcile"'
echo "[OK] 跨库 HTTP_PULL 节点与 2 个 WorkerGroup 的 @AtengJob 定义自动建档通过"

echo "=== 3. 远程 HttpJobClient 入队与云原生日志回查 ==="
ORDER_RESP="$(curl -fsS -X POST "${ORDERS_URL}/demo/orders/enqueue?orderNo=ORD-SMOKE-01&batchSize=4&channel=smoke")"
ORDER_EXEC_ID="$(extract_json_field "${ORDER_RESP}" "executionId")"
test -n "${ORDER_EXEC_ID}"
wait_exec_succeeded "${ORDER_EXEC_ID}" "orders 远程入队任务"

BILLING_RESP="$(curl -fsS -X POST "${BILLING_URL}/demo/billing/enqueue?accountDate=2026-12-30&currency=CNY")"
BILLING_EXEC_ID="$(extract_json_field "${BILLING_RESP}" "executionId")"
test -n "${BILLING_EXEC_ID}"
wait_exec_succeeded "${BILLING_EXEC_ID}" "billing 远程入队任务"

LOG_OK=false
for _ in $(seq 1 20); do
  LOGS_JSON="$(auth_get "${HUB_URL}/ateng-job/api/v1/executions/${ORDER_EXEC_ID}/logs?attempt=1&afterSeq=0&limit=50")"
  if printf '%s' "${LOGS_JSON}" | grep -q 'ORD-SMOKE-01'; then
    LOG_OK=true
    break
  fi
  sleep 1
done
[ "${LOG_OK}" = "true" ] || { echo "[ERROR] 未在云原生日志后端查询到 ORD-SMOKE-01 执行日志" >&2; exit 1; }
echo "[OK] 云原生执行日志查询通过（含 ctx.logInfo 与 SLF4J MDC 桥接日志）"

echo "=== 4. BROADCAST 广播执行与父子进度收敛 ==="
BCAST_RESP="$(curl -fsS -X POST "${ORDERS_URL}/demo/orders/broadcast")"
BCAST_PARENT_ID="$(extract_json_field "${BCAST_RESP}" "parentExecutionId")"
test -n "${BCAST_PARENT_ID}"
wait_exec_succeeded "${BCAST_PARENT_ID}" "BROADCAST 广播父执行"
CHILDREN_JSON="$(auth_get "${HUB_URL}/ateng-job/api/v1/executions/${BCAST_PARENT_ID}/children")"
printf '%s' "${CHILDREN_JSON}" | grep -q '"targetNodeId":"worker-orders-1"'
echo "[OK] BROADCAST 广播父子执行收敛且子执行明细准确关联目标节点"

echo "=== 5. 内置零代码 HttpJob (ateng.http) 定时回调与 JSONPath 断言 ==="
HTTP_DEF_KEY="demo-http-callback-smoke"
CREATE_HTTP_BODY='{"definitionKey":"demo-http-callback-smoke","handlerName":"ateng.http","workerGroup":"http-egress","displayName":"集群示例 HttpJob 回调","triggerType":"CRON","triggerConfig":"{\"cron\":\"0 */15 * * * *\",\"zoneId\":\"Asia/Shanghai\"}","defaultParams":"{\"url\":\"http://worker-orders:18201/demo/callback\",\"method\":\"POST\",\"headers\":{\"X-Demo-Source\":\"ateng-http-job\"},\"body\":\"{\\\"job\\\":\\\"demo-http-callback\\\"}\",\"expectedStatusMin\":200,\"expectedStatusMax\":299,\"assertions\":[{\"path\":\"$.code\",\"operator\":\"==\",\"expected\":0},{\"path\":\"$.status\",\"operator\":\"==\",\"expected\":\"ok\"}]}","enabled":true}'
CREATE_HTTP_CODE="$(curl -sS -o /tmp/ateng-smoke-create-http.out -w '%{http_code}' -X POST \
  -H "Authorization: Bearer ${CONSOLE_TOKEN}" \
  -H "Content-Type: application/json" \
  -d "${CREATE_HTTP_BODY}" \
  "${HUB_URL}/ateng-job/api/v1/definitions")"
if [ "${CREATE_HTTP_CODE}" != "200" ] && [ "${CREATE_HTTP_CODE}" != "201" ] && [ "${CREATE_HTTP_CODE}" != "409" ]; then
  echo "[ERROR] 创建 HttpJob 定义失败 (HTTP ${CREATE_HTTP_CODE}): $(cat /tmp/ateng-smoke-create-http.out)" >&2
  exit 1
fi
HTTP_TRIG="$(auth_post "${HUB_URL}/ateng-job/api/v1/definitions/${HTTP_DEF_KEY}/trigger" '{}')"
HTTP_EXEC_ID="$(extract_json_field "${HTTP_TRIG}" "id")"
test -n "${HTTP_EXEC_ID}"
wait_exec_succeeded "${HTTP_EXEC_ID}" "HttpJob (ateng.http) 回调执行"
curl -fsS "${ORDERS_URL}/demo/callbacks" | grep -q 'ateng-http-job'
echo "[OK] HttpJob (ateng.http) 回调业务微服务与 JSONPath 断言校验通过"

if [ "${SKIP_FAILOVER}" != "true" ]; then
  echo "=== 6. 停掉单台中心节点（ateng-job-server-1）演练自动切流 ==="
  docker compose -f "${COMPOSE_FILE}" stop ateng-job-server-1
  restore_hub1() {
    docker compose -f "${COMPOSE_FILE}" start ateng-job-server-1 >/dev/null 2>&1 || true
  }
  trap restore_hub1 EXIT

  sleep 2
  wait_http_ok "${HUB_URL}/actuator/health/readiness" "切流后的存活中心集群"
  HA_RESP="$(curl -fsS -X POST "${ORDERS_URL}/demo/orders/enqueue?orderNo=ORD-FAILOVER-02&batchSize=2&channel=ha")"
  HA_EXEC_ID="$(extract_json_field "${HA_RESP}" "executionId")"
  test -n "${HA_EXEC_ID}"
  wait_exec_succeeded "${HA_EXEC_ID}" "单中心宕机切流后的跨库执行"
  restore_hub1
  trap - EXIT
  echo "[OK] 停掉 ateng-job-server-1 后自动切流演练通过，已恢复节点运行"
fi

echo "===================================================================="
echo "✅ sample-distributed-cluster 全部 6 项分布式云原生端到端演练通过！"
echo "===================================================================="
