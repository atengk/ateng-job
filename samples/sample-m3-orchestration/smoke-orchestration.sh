#!/usr/bin/env bash
# ==============================================================================
# sample-m3-orchestration 端到端一键冒烟验证脚本：
#   覆盖零 DB 三组微服务跨库注册、/bootstrap 能力发现（logSearch + celExpression）、
#   DynamicSharding 双副本并发切片与失败分片不可变续跑、跨 3 WorkerGroup 菱形条件
#   WorkflowDag（RULE_TREE + CEL + ALL_ACTIVE_SUCCESS + 失败断点续跑零重算）
#   以及 ClickHouse / Elasticsearch 跨执行全局日志检索全链路验证
#
# @author Ateng
# @since 2026-12-31
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# 安全加载同目录 .env 中的端口与令牌（仅填充未在当前环境中显式设置的键，绝不执行任意脚本代码）
load_dotenv_defaults() {
  local env_file="${SCRIPT_DIR}/.env"
  [ -f "${env_file}" ] || return 0
  local line key val
  while IFS= read -r line || [ -n "${line}" ]; do
    line="${line%$'\r'}"
    case "${line}" in
      ''|'#'*) continue ;;
    esac
    key="${line%%=*}"
    val="${line#*=}"
    case "${key}" in
      ATENG_JOB_M3_HTTP_PORT|WORKER_ETL_1_PORT|WORKER_ETL_2_PORT|WORKER_RISK_PORT|WORKER_SETTLEMENT_PORT|ATENG_JOB_SERVER_STATIC_TOKEN)
        val="${val%\"}"
        val="${val#\"}"
        val="${val%\'}"
        val="${val#\'}"
        if [ -z "${!key+x}" ]; then
          printf -v "${key}" '%s' "${val}"
        fi
        ;;
    esac
  done < "${env_file}"
}

load_dotenv_defaults

HUB_URL="${HUB_URL:-http://127.0.0.1:${ATENG_JOB_M3_HTTP_PORT:-18180}}"
ETL1_URL="${ETL1_URL:-http://127.0.0.1:${WORKER_ETL_1_PORT:-18301}}"
ETL2_URL="${ETL2_URL:-http://127.0.0.1:${WORKER_ETL_2_PORT:-18302}}"
RISK_URL="${RISK_URL:-http://127.0.0.1:${WORKER_RISK_PORT:-18303}}"
SETTLEMENT_URL="${SETTLEMENT_URL:-http://127.0.0.1:${WORKER_SETTLEMENT_PORT:-18304}}"
CONSOLE_TOKEN="${ATENG_JOB_SERVER_STATIC_TOKEN:-YOUR_DEMO_M3_CONSOLE_TOKEN_32_CHARS}"
DRY_RUN=false

print_help() {
  cat <<'EOF'
用法: bash samples/sample-m3-orchestration/smoke-orchestration.sh [选项]

选项:
  --hub-url <url>         ateng-job-server 地址（默认 http://127.0.0.1:18180）
  --etl1-url <url>        worker-etl-1 微服务地址（默认 http://127.0.0.1:18301）
  --etl2-url <url>        worker-etl-2 微服务地址（默认 http://127.0.0.1:18302）
  --risk-url <url>        worker-risk 微服务地址（默认 http://127.0.0.1:18303）
  --settlement-url <url>  worker-settlement 微服务地址（默认 http://127.0.0.1:18304）
  --token <token>         控制台 STATIC_TOKEN（默认读取 ATENG_JOB_SERVER_STATIC_TOKEN）
  --dry-run               仅打印演练步骤与目标地址，不发起实际网络请求
  -h, --help              显示帮助信息
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --hub-url)
      [ -n "${2:-}" ] || { echo "[ERROR] --hub-url 缺少参数" >&2; exit 1; }
      HUB_URL="$2"
      shift 2
      ;;
    --etl1-url)
      [ -n "${2:-}" ] || { echo "[ERROR] --etl1-url 缺少参数" >&2; exit 1; }
      ETL1_URL="$2"
      shift 2
      ;;
    --etl2-url)
      [ -n "${2:-}" ] || { echo "[ERROR] --etl2-url 缺少参数" >&2; exit 1; }
      ETL2_URL="$2"
      shift 2
      ;;
    --risk-url)
      [ -n "${2:-}" ] || { echo "[ERROR] --risk-url 缺少参数" >&2; exit 1; }
      RISK_URL="$2"
      shift 2
      ;;
    --settlement-url)
      [ -n "${2:-}" ] || { echo "[ERROR] --settlement-url 缺少参数" >&2; exit 1; }
      SETTLEMENT_URL="$2"
      shift 2
      ;;
    --token)
      [ -n "${2:-}" ] || { echo "[ERROR] --token 缺少参数" >&2; exit 1; }
      CONSOLE_TOKEN="$2"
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

if [ "${DRY_RUN}" = "true" ]; then
  echo "[DRY-RUN] 调度中心: ${HUB_URL}"
  echo "[DRY-RUN] etl 双副本: ${ETL1_URL} , ${ETL2_URL}"
  echo "[DRY-RUN] risk 微服务: ${RISK_URL}"
  echo "[DRY-RUN] settlement 微服务: ${SETTLEMENT_URL}"
  echo "[DRY-RUN] 1) 等待中心与 4 个零 DB 微服务就绪，核验 readiness 插件明细与 /bootstrap capabilities (logSearch=true, celExpression=true)"
  echo "[DRY-RUN] 2) 核验 4 个跨库 HTTP_PULL 节点与 8 个 M3 JobDefinition 自动建档"
  echo "[DRY-RUN] 3) 演练 DynamicSharding 8 分片并发对账（注入分片 2/5 故障 → 收敛 FAILED → 清障后不可变续跑失败分片 → 流式 Reduce SUCCEEDED）"
  echo "[DRY-RUN] 4) 演练跨 3 WorkerGroup 菱形条件 WorkflowDag（RULE_TREE + CEL + ALL_ACTIVE_SUCCESS + 下游故障收敛 FAILED → 清障后断点续跑零重算 SUCCEEDED）"
  echo "[DRY-RUN] 5) 演练跨执行全局日志检索（/api/v1/logs/search 按分片/工作流批次关键字与 workerGroup 精准命中并定位执行）"
  exit 0
fi

PYTHON_BIN=""
for candidate in python3 python; do
  if command -v "${candidate}" >/dev/null 2>&1 && "${candidate}" -c "import json, sys" >/dev/null 2>&1; then
    PYTHON_BIN="${candidate}"
    break
  fi
done
if [ -z "${PYTHON_BIN}" ]; then
  echo "[ERROR] 冒烟脚本需要可用的 Python 3 解释器以解析 JSON 响应。" >&2
  exit 1
fi

auth_get() {
  curl -fsS -H "Authorization: Bearer ${CONSOLE_TOKEN}" "$1"
}

auth_post() {
  curl -fsS -X POST -H "Authorization: Bearer ${CONSOLE_TOKEN}" -H "Content-Type: application/json" -d "$2" "$1"
}

json_query() {
  local json_input="$1"
  local expr="$2"
  "${PYTHON_BIN}" -c "import json, sys; data = json.loads(sys.argv[1]); print(${expr})" "${json_input}"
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

wait_exec_terminal() {
  local exec_id="$1"
  local expected_status="$2"
  local label="$3"
  local body=""
  for _ in $(seq 1 60); do
    body="$(auth_get "${HUB_URL}/ateng-job/api/v1/executions/${exec_id}")"
    local status
    status="$(json_query "${body}" "data['status']")"
    if [ "${status}" = "${expected_status}" ]; then
      echo "[OK] ${label} 收敛至期望状态 ${expected_status}: executionId=${exec_id}"
      return 0
    fi
    if [ "${status}" = "SUCCEEDED" ] || [ "${status}" = "FAILED" ] || [ "${status}" = "CANCELLED" ] || [ "${status}" = "DISCARDED" ]; then
      echo "[ERROR] ${label} 进入非预期终态 ${status}（期望 ${expected_status}）: ${body}" >&2
      return 1
    fi
    sleep 1
  done
  echo "[ERROR] 等待 ${label} 收敛超时: executionId=${exec_id}, last=${body}" >&2
  return 1
}

wait_workflow_run_terminal() {
  local run_id="$1"
  local expected_status="$2"
  local label="$3"
  local body=""
  for _ in $(seq 1 60); do
    body="$(auth_get "${HUB_URL}/ateng-job/api/v1/workflow-runs/${run_id}")"
    local status
    status="$(json_query "${body}" "data['run']['status']")"
    if [ "${status}" = "${expected_status}" ]; then
      echo "[OK] ${label} 收敛至期望状态 ${expected_status}: runId=${run_id}"
      return 0
    fi
    if [ "${status}" = "SUCCEEDED" ] || [ "${status}" = "FAILED" ] || [ "${status}" = "CANCELLED" ]; then
      echo "[ERROR] ${label} 进入非预期终态 ${status}（期望 ${expected_status}）: ${body}" >&2
      return 1
    fi
    sleep 1
  done
  echo "[ERROR] 等待 ${label} 收敛超时: runId=${run_id}, last=${body}" >&2
  return 1
}

TMP_CREATE_WF="$(mktemp)"
reset_all_faults() {
  rm -f "${TMP_CREATE_WF}" >/dev/null 2>&1 || true
  curl -fsS -X POST "${ETL1_URL}/demo/faults/sharding?failShards=" >/dev/null 2>&1 || true
  curl -fsS -X POST "${ETL2_URL}/demo/faults/sharding?failShards=" >/dev/null 2>&1 || true
  curl -fsS -X POST "${SETTLEMENT_URL}/demo/faults/settlement?fail=false" >/dev/null 2>&1 || true
}
trap reset_all_faults EXIT

echo "=== 1. 等待中心与 4 个零 DB 微服务就绪，核验 M3 插件与能力发现 ==="
wait_http_ok "${HUB_URL}/actuator/health/readiness" "ateng-job-server 调度中心"
wait_http_ok "${ETL1_URL}/demo/status" "worker-etl-1 微服务"
wait_http_ok "${ETL2_URL}/demo/status" "worker-etl-2 微服务"
wait_http_ok "${RISK_URL}/demo/status" "worker-risk 微服务"
wait_http_ok "${SETTLEMENT_URL}/demo/status" "worker-settlement 微服务"

for url in "${ETL1_URL}" "${ETL2_URL}" "${RISK_URL}" "${SETTLEMENT_URL}"; do
  status_json="$(curl -fsS "${url}/demo/status")"
  "${PYTHON_BIN}" -c "
import json, sys
d = json.loads(sys.argv[1])
assert d['hasDataSource'] is False, f'期望零 DataSource: {d}'
assert d['jobClientType'] == 'HttpJobClient', f'期望 HttpJobClient: {d}'
assert d['workflowClientType'] == 'HttpWorkflowClient', f'期望 HttpWorkflowClient: {d}'
" "${status_json}"
done
echo "[OK] 4 个业务微服务均确认彻底零 DataSource（HttpJobClient + HttpWorkflowClient）"

BOOT_JSON="$(auth_get "${HUB_URL}/ateng-job/api/v1/bootstrap")"
"${PYTHON_BIN}" -c "
import json, sys
b = json.loads(sys.argv[1])
caps = b.get('capabilities', {})
assert caps.get('logSearch') is True, f'期望 capabilities.logSearch=true: {b}'
assert caps.get('celExpression') is True, f'期望 capabilities.celExpression=true: {b}'
" "${BOOT_JSON}"
echo "[OK] /bootstrap 已动态下发 capabilities.logSearch=true 与 capabilities.celExpression=true"

READY_JSON="$(curl -fsS "${HUB_URL}/actuator/health/readiness")"
"${PYTHON_BIN}" -c "
import json, sys
r = json.loads(sys.argv[1])
plugins = r['components']['atengJobEngine']['details']['plugins']
assert plugins['logStore'] in ('clickhouse', 'es'), f'期望 clickhouse 或 es 日志后端: {plugins}'
assert plugins['logSearch'] is True, f'期望 plugins.logSearch=true: {plugins}'
assert plugins['celExpression'] is True, f'期望 plugins.celExpression=true: {plugins}'
assert all('\$\$' not in s for s in plugins.get('eventSinks', [])), f'检测到合成类名泄漏: {plugins}'
print(f\"[OK] 就绪探针插件明细: logStore={plugins['logStore']}, wakeup={plugins['wakeup']}, celExpression={plugins['celExpression']}\")
" "${READY_JSON}"

echo "=== 2. 核验 4 个跨库 HTTP_PULL 节点与 8 个 M3 定义自动建档 ==="
NODES_READY=false
for _ in $(seq 1 30); do
  NODES_JSON="$(auth_get "${HUB_URL}/ateng-job/api/v1/nodes?size=20")"
  if "${PYTHON_BIN}" -c "
import json, sys
items = json.loads(sys.argv[1]).get('items', [])
ids = {n['nodeId'] for n in items if n.get('status') == 'ONLINE' and n.get('transportMode') == 'HTTP_PULL'}
expected = {'worker-etl-1', 'worker-etl-2', 'worker-risk-1', 'worker-settlement-1'}
sys.exit(0 if expected.issubset(ids) else 1)
" "${NODES_JSON}"; then
    NODES_READY=true
    break
  fi
  sleep 1
done
[ "${NODES_READY}" = "true" ] || { echo "[ERROR] 4 个跨库 HTTP_PULL 节点未全部上线: ${NODES_JSON:-}" >&2; exit 1; }

DEFS_JSON="$(auth_get "${HUB_URL}/ateng-job/api/v1/definitions?size=50")"
"${PYTHON_BIN}" -c "
import json, sys
keys = {d['definitionKey'] for d in json.loads(sys.argv[1]).get('items', [])}
expected = {
    'daily-ledger-reconcile', 'batch-extract',
    'risk-score-eval', 'risk-compliance-review',
    'small-auto-settle', 'fast-settle', 'settlement-payout', 'settlement-final-report'
}
missing = sorted(expected - keys)
assert not missing, f'缺失自动建档定义: {missing}'
" "${DEFS_JSON}"
echo "[OK] 4 个跨库 HTTP_PULL 节点与全部 8 个跨组 JobDefinition 自动建档通过"

# 清零演示计数器，确保精准验证零重算语义
for url in "${ETL1_URL}" "${ETL2_URL}" "${RISK_URL}" "${SETTLEMENT_URL}"; do
  curl -fsS -X POST "${url}/demo/counters/reset" >/dev/null
done

RUN_SUFFIX="$(date +%s)"
SHARD_BATCH="RECON-M3-${RUN_SUFFIX}"
WF_BATCH="WF-M3-${RUN_SUFFIX}"

echo "=== 3. DynamicSharding 8 分片并发对账与「续跑失败分片」闭环 ==="
curl -fsS -X POST "${ETL1_URL}/demo/faults/sharding?failShards=2,5" >/dev/null
curl -fsS -X POST "${ETL2_URL}/demo/faults/sharding?failShards=2,5" >/dev/null

SHARD_TRIG="$(curl -fsS -X POST "${ETL1_URL}/demo/sharding/trigger?batchId=${SHARD_BATCH}&shardCount=8&recordsPerShard=100")"
SHARD_PARENT_ID="$(json_query "${SHARD_TRIG}" "data['parentExecutionId']")"
wait_exec_terminal "${SHARD_PARENT_ID}" "FAILED" "首轮 DynamicSharding 父执行（含故障分片 2/5）"

SHARDS_FAILED_JSON="$(auth_get "${HUB_URL}/ateng-job/api/v1/executions/${SHARD_PARENT_ID}/shards?page=1&size=20")"
"${PYTHON_BIN}" -c "
import json, sys
s = json.loads(sys.argv[1])
assert s['totalShards'] == 8, f'期望 totalShards=8: {s}'
assert s['succeeded'] == 6, f'期望 succeeded=6: {s}'
assert s['failed'] == 2, f'期望 failed=2: {s}'
failed_indices = sorted(item['shardIndex'] for item in s['items'] if item['status'] == 'FAILED')
assert failed_indices == [2, 5], f'期望失败分片 [2, 5]，实际 {failed_indices}'
print('[OK] 首轮分片汇总准确：totalShards=8, succeeded=6, failed=2 (idx=2,5)')
" "${SHARDS_FAILED_JSON}"

# 清除分片故障后发起不可变「续跑失败分片」
curl -fsS -X POST "${ETL1_URL}/demo/faults/sharding?failShards=" >/dev/null
curl -fsS -X POST "${ETL2_URL}/demo/faults/sharding?failShards=" >/dev/null

SHARD_RESUME_RESP="$(auth_post "${HUB_URL}/ateng-job/api/v1/executions/${SHARD_PARENT_ID}/resume-failed-shards" '{}')"
SHARD_RESUMED_ID="$(json_query "${SHARD_RESUME_RESP}" "data['execution']['id']")"
wait_exec_terminal "${SHARD_RESUMED_ID}" "SUCCEEDED" "续跑失败分片派生父执行"

SHARD_RESUMED_DETAIL="$(auth_get "${HUB_URL}/ateng-job/api/v1/executions/${SHARD_RESUMED_ID}")"
ETL1_AFTER_SHARD="$(curl -fsS "${ETL1_URL}/demo/status")"
ETL2_AFTER_SHARD="$(curl -fsS "${ETL2_URL}/demo/status")"
"${PYTHON_BIN}" -c "
import json, sys
detail = json.loads(sys.argv[1])
c1 = json.loads(sys.argv[2]).get('counters', {})
c2 = json.loads(sys.argv[3]).get('counters', {})
assert detail['resumedFromExecutionId'] == sys.argv[4], f'期望关联原父执行 ID: {detail}'
out = json.loads(detail['outputJson'])
assert out['batchId'] == sys.argv[5], f'Reduce batchId 不匹配: {out}'
assert out['shardCount'] == 8, f'Reduce 应汇总全部 8 片: {out}'
expected_records = sum(100 + i * 10 for i in range(8))
actual_records = out['totalRecords']
assert actual_records == expected_records, f'Reduce totalRecords={actual_records}, 期望={expected_records}'
# 校验已成功的 6 个分片在两台 etl 节点上的总执行次数严格为 1（零重算），失败的 2 和 5 为 2
for idx in range(8):
    key = f'sharding:shard:{idx}'
    total_runs = c1.get(key, 0) + c2.get(key, 0)
    expected_runs = 2 if idx in (2, 5) else 1
    assert total_runs == expected_runs, f'分片 {idx} 总执行次数={total_runs}，期望={expected_runs}'
assert c1.get('sharding:map', 0) + c2.get('sharding:map', 0) == 1, '续跑失败分片应跳过 SHARD_MAP'
print(f\"[OK] 失败分片不可变续跑与流式 Reduce 校验通过: totalRecords={out['totalRecords']}, workers={out['workers']}\")
" "${SHARD_RESUMED_DETAIL}" "${ETL1_AFTER_SHARD}" "${ETL2_AFTER_SHARD}" "${SHARD_PARENT_ID}" "${SHARD_BATCH}"

echo "=== 4. 跨 3 WorkerGroup 菱形条件 WorkflowDag（RULE_TREE + CEL）与断点续跑 ==="
WF_KEY="cross-group-settlement-dag"
IFS= read -r -d '' WF_DAG_JSON <<'EOF' || true
{
  "nodes": [
    {
      "id": "extract",
      "name": "ETL 批次数据抽取",
      "type": "TASK",
      "definitionKey": "batch-extract",
      "paramsTemplate": "{\"batchId\":\"${workflow.input.batchId}\",\"totalAmount\":\"${workflow.input.totalAmount}\",\"currency\":\"${workflow.input.currency}\",\"vip\":\"${workflow.input.vip}\"}"
    },
    {
      "id": "route_channel",
      "name": "金额门槛路由 (RULE_TREE)",
      "type": "CONDITION",
      "matchMode": "FIRST_MATCH",
      "branches": [
        {
          "name": "large-amount",
          "expressionType": "RULE_TREE",
          "expression": "{\"all\":[{\"path\":\"$.nodes.extract.output.totalAmount\",\"op\":\">=\",\"value\":100000}]}",
          "targetNodeId": "risk_eval"
        }
      ],
      "defaultTargetNodeId": "small_auto_settle"
    },
    {
      "id": "small_auto_settle",
      "name": "小额自动清结算",
      "type": "TASK",
      "definitionKey": "small-auto-settle",
      "paramsTemplate": "{\"batchId\":\"${nodes.extract.output.batchId}\",\"totalAmount\":\"${nodes.extract.output.totalAmount}\",\"channel\":\"SMALL_AUTO\"}"
    },
    {
      "id": "risk_eval",
      "name": "风控实时评分",
      "type": "TASK",
      "definitionKey": "risk-score-eval",
      "paramsTemplate": "{\"batchId\":\"${nodes.extract.output.batchId}\",\"totalAmount\":\"${nodes.extract.output.totalAmount}\",\"vip\":\"${nodes.extract.output.vip}\"}"
    },
    {
      "id": "route_risk",
      "name": "风控合规路由 (CEL)",
      "type": "CONDITION",
      "matchMode": "FIRST_MATCH",
      "branches": [
        {
          "name": "high-risk-cel",
          "expressionType": "CEL",
          "expression": "nodes.risk_eval.output.riskScore >= 70 && nodes.extract.output.items.exists(x, x.score >= 90)",
          "targetNodeId": "compliance_review"
        }
      ],
      "defaultTargetNodeId": "fast_settle"
    },
    {
      "id": "fast_settle",
      "name": "低风险极速结算",
      "type": "TASK",
      "definitionKey": "fast-settle",
      "paramsTemplate": "{\"batchId\":\"${nodes.extract.output.batchId}\",\"totalAmount\":\"${nodes.extract.output.totalAmount}\",\"channel\":\"FAST_TRACK\"}"
    },
    {
      "id": "compliance_review",
      "name": "深度合规复核",
      "type": "TASK",
      "definitionKey": "risk-compliance-review",
      "paramsTemplate": "{\"batchId\":\"${nodes.extract.output.batchId}\",\"riskScore\":\"${nodes.risk_eval.output.riskScore}\",\"level\":\"${nodes.risk_eval.output.level}\"}"
    },
    {
      "id": "settle_payout",
      "name": "合规大额资金拨付",
      "type": "TASK",
      "definitionKey": "settlement-payout",
      "paramsTemplate": "{\"batchId\":\"${nodes.extract.output.batchId}\",\"totalAmount\":\"${nodes.extract.output.totalAmount}\",\"channel\":\"COMPLIANCE_PAYOUT\",\"riskScore\":\"${nodes.risk_eval.output.riskScore}\",\"complianceTicket\":\"${nodes.compliance_review.output.complianceTicket}\"}"
    },
    {
      "id": "final_report",
      "name": "菱形汇聚终态报告",
      "type": "TASK",
      "joinPolicy": "ALL_ACTIVE_SUCCESS",
      "definitionKey": "settlement-final-report",
      "paramsTemplate": "{\"batchId\":\"${nodes.extract.output.batchId}\",\"totalAmount\":\"${nodes.extract.output.totalAmount}\",\"payoutRef\":\"${nodes.settle_payout.output.payoutRef}\",\"fastTrackRef\":\"${nodes.fast_settle.output.fastTrackRef}\",\"smallRef\":\"${nodes.small_auto_settle.output.smallRef}\"}"
    }
  ],
  "edges": [
    {"from": "extract", "to": "route_channel"},
    {"from": "route_channel", "to": "risk_eval"},
    {"from": "route_channel", "to": "small_auto_settle"},
    {"from": "risk_eval", "to": "route_risk"},
    {"from": "route_risk", "to": "compliance_review"},
    {"from": "route_risk", "to": "fast_settle"},
    {"from": "compliance_review", "to": "settle_payout"},
    {"from": "small_auto_settle", "to": "final_report"},
    {"from": "fast_settle", "to": "final_report"},
    {"from": "settle_payout", "to": "final_report"}
  ]
}
EOF

VALIDATE_BODY="{\"dag\":${WF_DAG_JSON}}"
VALIDATE_RESP="$(auth_post "${HUB_URL}/ateng-job/api/v1/workflows/validate" "${VALIDATE_BODY}")"
"${PYTHON_BIN}" -c "
import json, sys
v = json.loads(sys.argv[1])
assert v.get('valid') is True, f'工作流 DAG 校验失败: {v}'
" "${VALIDATE_RESP}"
echo "[OK] 跨组菱形工作流 DAG（含 RULE_TREE + CEL）静态预校验通过"

CREATE_WF_BODY="{\"workflowKey\":\"${WF_KEY}\",\"displayName\":\"M3 跨微服务菱形清结算流\",\"description\":\"串联 etl / risk / settlement 三个零 DB 微服务的条件菱形编排\",\"dag\":${WF_DAG_JSON},\"triggerType\":\"MANUAL\",\"failurePolicy\":\"FAIL_FAST\",\"enabled\":true,\"reason\":\"smoke-init\"}"
CREATE_CODE="$(curl -sS -o "${TMP_CREATE_WF}" -w '%{http_code}' -X POST \
  -H "Authorization: Bearer ${CONSOLE_TOKEN}" \
  -H "Content-Type: application/json" \
  -d "${CREATE_WF_BODY}" \
  "${HUB_URL}/ateng-job/api/v1/workflows")"
if [ "${CREATE_CODE}" != "200" ] && [ "${CREATE_CODE}" != "201" ] && [ "${CREATE_CODE}" != "409" ]; then
  echo "[ERROR] 创建工作流定义失败 (HTTP ${CREATE_CODE}): $(cat "${TMP_CREATE_WF}")" >&2
  exit 1
fi

# 注入下游清结算拨付故障并触发首轮 WorkflowRun
curl -fsS -X POST "${SETTLEMENT_URL}/demo/faults/settlement?fail=true" >/dev/null
WF_INPUT="{\"input\":{\"batchId\":\"${WF_BATCH}\",\"totalAmount\":250000,\"currency\":\"CNY\",\"vip\":true}}"
WF_RUN1_RESP="$(auth_post "${HUB_URL}/ateng-job/api/v1/workflows/${WF_KEY}/trigger" "${WF_INPUT}")"
WF_RUN1_ID="$(json_query "${WF_RUN1_RESP}" "data['id']")"
wait_workflow_run_terminal "${WF_RUN1_ID}" "FAILED" "首轮跨组条件 WorkflowRun（模拟下游拨付 503）"

WF_RUN1_DETAIL="$(auth_get "${HUB_URL}/ateng-job/api/v1/workflow-runs/${WF_RUN1_ID}")"
"${PYTHON_BIN}" -c "
import json, sys
d = json.loads(sys.argv[1])
by_id = {n['nodeId']: n for n in d['nodes']}
assert by_id['extract']['status'] == 'SUCCEEDED', by_id['extract']
assert by_id['risk_eval']['status'] == 'SUCCEEDED', by_id['risk_eval']
assert by_id['compliance_review']['status'] == 'SUCCEEDED', by_id['compliance_review']
assert by_id['small_auto_settle']['status'] == 'SKIPPED', by_id['small_auto_settle']
assert by_id['fast_settle']['status'] == 'SKIPPED', by_id['fast_settle']
assert by_id['settle_payout']['status'] == 'FAILED', by_id['settle_payout']
print('[OK] 首轮工作流路由与剪枝准确：RULE_TREE + CEL 命中高风险路径，未命中分支均 SKIPPED，拨付节点 FAILED')
" "${WF_RUN1_DETAIL}"

# 修复故障并执行不可变「断点续跑」
curl -fsS -X POST "${SETTLEMENT_URL}/demo/faults/settlement?fail=false" >/dev/null
WF_RESUME_RESP="$(auth_post "${HUB_URL}/ateng-job/api/v1/workflow-runs/${WF_RUN1_ID}/resume" '{}')"
WF_RUN2_ID="$(json_query "${WF_RESUME_RESP}" "data['run']['id']")"
wait_workflow_run_terminal "${WF_RUN2_ID}" "SUCCEEDED" "不可变断点续跑派生 WorkflowRun"

WF_RUN2_DETAIL="$(auth_get "${HUB_URL}/ateng-job/api/v1/workflow-runs/${WF_RUN2_ID}")"
ETL1_FINAL="$(curl -fsS "${ETL1_URL}/demo/status")"
ETL2_FINAL="$(curl -fsS "${ETL2_URL}/demo/status")"
RISK_FINAL="$(curl -fsS "${RISK_URL}/demo/status")"
SETTLE_FINAL="$(curl -fsS "${SETTLEMENT_URL}/demo/status")"
"${PYTHON_BIN}" -c "
import json, sys
d = json.loads(sys.argv[1])
run = d['run']
by_id = {n['nodeId']: n for n in d['nodes']}
assert run['resumedFromRunId'] == sys.argv[2], f'resumedFromRunId 不匹配: {run}'
for reused in ('extract', 'risk_eval', 'compliance_review'):
    assert by_id[reused]['status'] == 'SUCCEEDED', by_id[reused]
    assert by_id[reused].get('reusedFromExecutionId'), f'期望节点 {reused} 复用原执行快照: {by_id[reused]}'
assert by_id['small_auto_settle']['status'] == 'SKIPPED'
assert by_id['fast_settle']['status'] == 'SKIPPED'
assert by_id['settle_payout']['status'] == 'SUCCEEDED'
assert by_id['final_report']['status'] == 'SUCCEEDED'
report_out = json.loads(by_id['final_report']['outputJson'])
assert report_out['activeRef'] == 'PAY-' + sys.argv[3], f'菱形汇聚报告未收到拨付回单号: {report_out}'

c_etl1 = json.loads(sys.argv[4]).get('counters', {})
c_etl2 = json.loads(sys.argv[5]).get('counters', {})
c_risk = json.loads(sys.argv[6]).get('counters', {})
c_settle = json.loads(sys.argv[7]).get('counters', {})
assert c_etl1.get('task:batch-extract', 0) + c_etl2.get('task:batch-extract', 0) == 1, 'extract 应零重算'
assert c_risk.get('task:risk-score-eval', 0) == 1, 'risk-score-eval 应零重算'
assert c_risk.get('task:risk-compliance-review', 0) == 1, 'risk-compliance-review 应零重算'
assert c_settle.get('task:settlement-payout', 0) == 2, 'settlement-payout 应仅失败+续跑共 2 次'
assert c_settle.get('task:settlement-final-report', 0) == 1, 'final_report 应执行 1 次'
print(f\"[OK] 工作流断点续跑零重算与菱形汇聚验证通过: resumedRunId={run['id']}, activeRef={report_out['activeRef']}\")
" "${WF_RUN2_DETAIL}" "${WF_RUN1_ID}" "${WF_BATCH}" "${ETL1_FINAL}" "${ETL2_FINAL}" "${RISK_FINAL}" "${SETTLE_FINAL}"

echo "=== 5. 跨执行全局日志检索验证（/api/v1/logs/search） ==="
LOG_SEARCH_OK=false
for _ in $(seq 1 25); do
  SHARD_SEARCH="$(auth_get "${HUB_URL}/ateng-job/api/v1/logs/search?keyword=${SHARD_BATCH}&workerGroup=etl&size=20")"
  WF_SEARCH="$(auth_get "${HUB_URL}/ateng-job/api/v1/logs/search?keyword=${WF_BATCH}&size=50")"
  if "${PYTHON_BIN}" -c "
import json, sys
s1 = json.loads(sys.argv[1])
s2 = json.loads(sys.argv[2])
if s1.get('total', 0) < 3:
    sys.exit(1)
groups = {item['workerGroup'] for item in s2.get('items', [])}
if not {'etl', 'risk', 'settlement'}.issubset(groups):
    sys.exit(1)
print(f\"[OK] 全局日志检索命中: 动态切片日志={s1['total']} 条, 跨 3 微服务工作流日志={s2['total']} 条 (groups={sorted(groups)})\")
" "${SHARD_SEARCH}" "${WF_SEARCH}"; then
    LOG_SEARCH_OK=true
    break
  fi
  sleep 1
done
[ "${LOG_SEARCH_OK}" = "true" ] || {
  echo "[ERROR] 全局日志检索未在预期窗口内同时命中分片与跨 3 组工作流日志" >&2
  exit 1
}

echo "=========================================================================="
echo "✅ sample-m3-orchestration 全部 5 项 M3 高阶编排与计算端到端演练通过！"
echo "=========================================================================="
