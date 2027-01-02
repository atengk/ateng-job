-- AtengJob v1.1 (V004 + SERVER_AUTH_V001) 文档截图专用 PostgreSQL 16 生产级仿真数据初始化脚本
-- 说明：
--   1. 前置要求：已通过 ateng-job-server 或 V001+V002+V003+V004 DDL 完成 12 张核心表（及可选 SERVER_AUTH_V001 令牌表）初始化；
--   2. 所有时间戳均以执行时刻 NOW() 为基准动态生成，确保近 24h 12 桶趋势、心跳与下次触发时刻始终鲜活；
--   3. 全部节点名、IP、租户、订单号、批次号与密钥占位符均为虚拟仿真数据，不含任何真实环境信息；
--   4. 若同时启动 ClickHouse 或 Elasticsearch 采集全局日志检索截图，可将 ateng_job_execution_log 联表同步至外置检索后端。

BEGIN;

TRUNCATE TABLE
  ateng_job_workflow_node_run,
  ateng_job_workflow_run,
  ateng_job_workflow_revision,
  ateng_job_workflow,
  ateng_job_execution_log,
  ateng_job_execution_active,
  ateng_job_execution,
  ateng_job_definition_revision,
  ateng_job_calendar,
  ateng_job_definition,
  ateng_job_worker_node;

DO $$
DECLARE
  v_now BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
  v_day BIGINT := 86400000;
  v_hour BIGINT := 3600000;
  v_min BIGINT := 60000;

  -- 核心定义 ID（UUIDv7 形态固定值，便于截图脚本与复现脚本稳定引用）
  def_archive     TEXT := '019b7a00-0001-7000-8000-000000000001';
  def_billing     TEXT := '019b7a00-0002-7000-8000-000000000002';
  def_bill_bc     TEXT := '019b7a00-0003-7000-8000-000000000003';
  def_http_erp    TEXT := '019b7a00-0004-7000-8000-000000000004';
  def_http_hb     TEXT := '019b7a00-0005-7000-8000-000000000005';
  def_inv         TEXT := '019b7a00-0006-7000-8000-000000000006';
  def_invoice     TEXT := '019b7a00-0007-7000-8000-000000000007';
  def_orphan      TEXT := '019b7a00-0008-7000-8000-000000000008';
  def_coupon      TEXT := '019b7a00-0009-7000-8000-000000000009';
  def_webhook     TEXT := '019b7a00-0010-7000-8000-000000000010';
  def_order_to    TEXT := '019b7a00-0011-7000-8000-000000000011';
  def_ord_bc      TEXT := '019b7a00-0012-7000-8000-000000000012';
  def_bi_etl      TEXT := '019b7a00-0013-7000-8000-000000000013';
  def_risk        TEXT := '019b7a00-0014-7000-8000-000000000014';
  def_recheck     TEXT := '019b7a00-0015-7000-8000-000000000015';
  -- M3 新增：DynamicSharding + 跨 3 微服务工作流任务定义
  def_shard_recon TEXT := '019b7a00-0016-7000-8000-000000000016';
  def_wf_extract  TEXT := '019b7a00-0017-7000-8000-000000000017';
  def_wf_risk     TEXT := '019b7a00-0018-7000-8000-000000000018';
  def_wf_comp     TEXT := '019b7a00-0019-7000-8000-000000000019';
  def_wf_small    TEXT := '019b7a00-0020-7000-8000-000000000020';
  def_wf_fast     TEXT := '019b7a00-0021-7000-8000-000000000021';
  def_wf_payout   TEXT := '019b7a00-0022-7000-8000-000000000022';
  def_wf_report   TEXT := '019b7a00-0023-7000-8000-000000000023';

  -- 代表执行 ID
  exec_shard_resumed_parent TEXT := '019b7f99-0021-7000-8000-000000000202';
  exec_shard_fail_parent    TEXT := '019b7f99-0020-7000-8000-000000000201';
  exec_bc_fail_parent       TEXT := '019b7f99-0001-7000-8000-000000000101';
  exec_bc_ok_parent         TEXT := '019b7f99-0002-7000-8000-000000000201';
  exec_http_ok              TEXT := '019b7f99-0003-7000-8000-000000000301';
  exec_sse_billing          TEXT := '019b7f99-0004-7000-8000-000000000401';

  -- 工作流定义与运行 ID
  wf_settlement_id  TEXT := '019b7w00-0001-7000-8000-000000000001';
  wf_delayed_id     TEXT := '019b7w00-0002-7000-8000-000000000002';
  wf_run_failed     TEXT := '019b7w10-0001-7000-8000-000000000001';
  wf_run_resumed    TEXT := '019b7w10-0002-7000-8000-000000000002';
  wf_run_delay_act  TEXT := '019b7w10-0003-7000-8000-000000000003';

  -- 工作流节点关联的标准 WORKFLOW_NODE 执行 ID
  exec_wf_f_extract TEXT := '019b7w20-0001-7000-8000-000000000001';
  exec_wf_f_risk    TEXT := '019b7w20-0001-7000-8000-000000000002';
  exec_wf_f_comp    TEXT := '019b7w20-0001-7000-8000-000000000003';
  exec_wf_f_payout  TEXT := '019b7w20-0001-7000-8000-000000000004';
  exec_wf_r_payout  TEXT := '019b7w20-0002-7000-8000-000000000004';
  exec_wf_r_report  TEXT := '019b7w20-0002-7000-8000-000000000005';

  -- 公共入参 Schema 与 HttpJob 配置 JSON
  v_order_schema TEXT := '{"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","required":["orderId","reason"],"properties":{"orderId":{"type":"string","title":"业务订单号","description":"需关闭的待支付订单编号"},"reason":{"type":"string","title":"关单原因","enum":["TIMEOUT_UNPAID","USER_CANCELLED","RISK_REJECTED"],"default":"TIMEOUT_UNPAID"},"notifyCustomer":{"type":"boolean","title":"发送客户通知","default":true},"batchSize":{"type":"integer","title":"补偿批大小","minimum":1,"maximum":500,"default":50}}}';
  v_shard_schema TEXT := '{"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","required":["batchId"],"properties":{"batchId":{"type":"string","description":"全局清分对账批次号","default":"BATCH-20261231"},"shardCount":{"type":"integer","description":"动态拆片总数（1~10000）","minimum":1,"maximum":10000,"default":8},"recordsPerShard":{"type":"integer","description":"单片模拟处理条数","minimum":10,"maximum":50000,"default":100}}}';
  v_extract_schema TEXT := '{"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","required":["batchId","totalAmount"],"properties":{"batchId":{"type":"string","description":"结算批次标识"},"totalAmount":{"type":"number","description":"批次总金额（元）"},"currency":{"type":"string","description":"结算币种","default":"CNY"},"vip":{"type":"boolean","description":"是否重点 VIP 商户批次","default":true}}}';
  v_http_erp_params TEXT := '{"url":"https://erp-api.svc.cluster.local/v2/reports/daily","method":"POST","headers":{"Authorization":"Bearer ${ATENG_JOB_HTTP_SECRET_ERP_TOKEN}","X-Api-Key":"${ATENG_JOB_HTTP_SECRET_ERP_SIGN_KEY}","X-Source":"ateng-job-scheduler"},"queryParams":{"region":"cn-east","format":"summary"},"body":"{\n  \"bizDate\": \"T-1\",\n  \"includeSettlement\": true,\n  \"currency\": \"CNY\"\n}","contentType":"application/json; charset=UTF-8","connectTimeoutMs":5000,"readTimeoutMs":20000,"followRedirects":true,"maxRedirects":3,"expectedStatusMin":200,"expectedStatusMax":299,"assertions":[{"path":"$.code","operator":"==","expected":0},{"path":"$.status","operator":"==","expected":"ok"},{"path":"$.items.length()","operator":">=","expected":1},{"path":"$.traceId","operator":"notNull"}],"logResponseBody":true}';
  v_http_hb_params TEXT := '{"url":"https://gateway.svc.cluster.local/actuator/health","method":"GET","headers":{"X-Probe-Token":"${ATENG_JOB_HTTP_SECRET_GW_TOKEN}"},"connectTimeoutMs":3000,"readTimeoutMs":5000,"followRedirects":false,"expectedStatusMin":200,"expectedStatusMax":200,"assertions":[{"path":"$.status","operator":"==","expected":"UP"}],"logResponseBody":true}';

  -- 跨 3 微服务 9 节点菱形条件工作流 DAG JSON
  v_wf_dag_json TEXT := '{"nodes":[{"id":"extract","name":"ETL 批次数据抽取","type":"TASK","definitionKey":"batch-extract","paramsTemplate":"{\"batchId\":\"${workflow.input.batchId}\",\"totalAmount\":\"${workflow.input.totalAmount}\",\"currency\":\"${workflow.input.currency}\",\"vip\":\"${workflow.input.vip}\"}"},{"id":"route_channel","name":"金额门槛路由 (RULE_TREE)","type":"CONDITION","matchMode":"FIRST_MATCH","branches":[{"name":"large-amount","expressionType":"RULE_TREE","expression":"{\"all\":[{\"path\":\"$.nodes.extract.output.totalAmount\",\"op\":\">=\",\"value\":100000}]}","targetNodeId":"risk_eval"}],"defaultTargetNodeId":"small_auto_settle"},{"id":"small_auto_settle","name":"小额自动清结算","type":"TASK","definitionKey":"small-auto-settle","paramsTemplate":"{\"batchId\":\"${nodes.extract.output.batchId}\",\"totalAmount\":\"${nodes.extract.output.totalAmount}\",\"channel\":\"SMALL_AUTO\"}"},{"id":"risk_eval","name":"风控实时评分","type":"TASK","definitionKey":"risk-score-eval","paramsTemplate":"{\"batchId\":\"${nodes.extract.output.batchId}\",\"totalAmount\":\"${nodes.extract.output.totalAmount}\",\"vip\":\"${workflow.input.vip}\"}"},{"id":"route_risk","name":"风控合规路由 (CEL)","type":"CONDITION","matchMode":"FIRST_MATCH","branches":[{"name":"high-risk-cel","expressionType":"CEL","expression":"nodes.risk_eval.output.riskScore >= 70 && nodes.extract.output.items.exists(x, x.score >= 90)","targetNodeId":"compliance_review"}],"defaultTargetNodeId":"fast_settle"},{"id":"fast_settle","name":"低风险极速结算","type":"TASK","definitionKey":"fast-settle","paramsTemplate":"{\"batchId\":\"${nodes.extract.output.batchId}\",\"totalAmount\":\"${nodes.extract.output.totalAmount}\",\"channel\":\"FAST_TRACK\"}"},{"id":"compliance_review","name":"深度合规复核","type":"TASK","definitionKey":"risk-compliance-review","paramsTemplate":"{\"batchId\":\"${nodes.extract.output.batchId}\",\"riskScore\":\"${nodes.risk_eval.output.riskScore}\",\"level\":\"${nodes.risk_eval.output.level}\"}"},{"id":"settle_payout","name":"合规大额资金拨付","type":"TASK","definitionKey":"settlement-payout","paramsTemplate":"{\"batchId\":\"${nodes.extract.output.batchId}\",\"totalAmount\":\"${nodes.extract.output.totalAmount}\",\"channel\":\"COMPLIANCE_PAYOUT\",\"riskScore\":\"${nodes.risk_eval.output.riskScore}\",\"complianceTicket\":\"${nodes.compliance_review.output.complianceTicket}\"}"},{"id":"final_report","name":"菱形汇聚终态报告","type":"TASK","joinPolicy":"ALL_ACTIVE_SUCCESS","definitionKey":"settlement-final-report","paramsTemplate":"{\"batchId\":\"${nodes.extract.output.batchId}\",\"totalAmount\":\"${nodes.extract.output.totalAmount}\",\"payoutRef\":\"${nodes.settle_payout.output.payoutRef}\",\"fastTrackRef\":\"${nodes.fast_settle.output.fastTrackRef}\",\"smallRef\":\"${nodes.small_auto_settle.output.smallRef}\"}"}],"edges":[{"from":"extract","to":"route_channel"},{"from":"route_channel","to":"risk_eval"},{"from":"route_channel","to":"small_auto_settle"},{"from":"risk_eval","to":"route_risk"},{"from":"route_risk","to":"compliance_review"},{"from":"route_risk","to":"fast_settle"},{"from":"compliance_review","to":"settle_payout"},{"from":"small_auto_settle","to":"final_report"},{"from":"fast_settle","to":"final_report"},{"from":"settle_payout","to":"final_report"}]}';

  -- 带 DELAY 与 DynamicSharding 节点的编排工作流 DAG JSON
  v_wf_delayed_dag TEXT := '{"nodes":[{"id":"extract_batch","name":"账单增量抽取","type":"TASK","definitionKey":"batch-extract","paramsTemplate":"{\"batchId\":\"${workflow.input.batchId}\",\"totalAmount\":85000,\"currency\":\"CNY\",\"vip\":false}"},{"id":"cool_down","name":"清分窗口静默等待 (30s)","type":"DELAY","delayMs":30000},{"id":"shard_reconcile","name":"动态切片并发对账","type":"TASK","definitionKey":"daily-ledger-reconcile","paramsTemplate":"{\"batchId\":\"${workflow.input.batchId}\",\"shardCount\":8,\"recordsPerShard\":100}"},{"id":"publish_summary","name":"生成日终对账报告","type":"TASK","definitionKey":"settlement-final-report","paramsTemplate":"{\"batchId\":\"${workflow.input.batchId}\",\"totalAmount\":85000}"}],"edges":[{"from":"extract_batch","to":"cool_down"},{"from":"cool_down","to":"shard_reconcile"},{"from":"shard_reconcile","to":"publish_summary"}]}';

  i INT;
  b INT;
  v_cnt INT;
  v_ts BIGINT;
  v_dur BIGINT;
  v_status TEXT;
  v_def_id TEXT;
  v_def_key TEXT;
  v_wg TEXT;
  v_handler TEXT;
  v_src TEXT;
  v_id TEXT;
  v_orig_shard_id TEXT;
  v_new_shard_id TEXT;
  v_regions TEXT[] := ARRAY['CN-EAST','CN-NORTH','EU-WEST','AP-SOUTH','CN-SOUTH','US-EAST','CN-WEST','AP-NORTH'];
  v_bucket_counts INT[] := ARRAY[48, 42, 36, 32, 46, 68, 76, 84, 62, 74, 58, 54];
  v_alpha_counts  INT[] := ARRAY[28, 24, 22, 20, 34, 48, 56, 46, 44, 48, 38, 32];
BEGIN
  -- =========================================================================
  -- 1. 集群节点（12 台：10 ONLINE + 2 OFFLINE；完整 V004 offline_reason 与 runtime_metadata）
  -- =========================================================================
  INSERT INTO ateng_job_worker_node
    (node_id, worker_group, host_name, ip_address, roles_mask, registered_handlers,
     max_concurrency, active_count, status, started_at, last_heartbeat_at, transport_mode,
     offline_reason, runtime_metadata)
  VALUES
    ('server-m3-hub-1', 'default', 'ateng-job-server-7c6d4f-hub01', '10.244.1.9', 5,
     '[]', 0, 0, 'ONLINE', v_now - 4 * v_day, v_now - 5000, 'DIRECT_JDBC',
     NULL, '{"appName":"ateng-job-server","appVersion":"1.1.0","sdkVersion":"1.1.0","port":8080,"pid":1,"bootId":"hub1a01c","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":true}'),
    ('http-egress-hub-1', 'http-egress', 'ateng-job-egress-6b9d8f-k8p2w', '10.244.1.10', 7,
     '["ateng.http","report-bi-etl-hourly","notify-webhook-retry","archive-cold-audit-log"]',
     16, 3, 'ONLINE', v_now - 3 * v_day, v_now - 11000, 'DIRECT_JDBC',
     NULL, '{"appName":"ateng-job-egress","appVersion":"1.1.0","sdkVersion":"1.1.0","port":8080,"pid":1,"bootId":"egr2b19d","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":true}'),
    ('order-svc-pod-1', 'orders', 'order-svc-7d9f6c-x2k9p', '10.244.1.18', 7,
     '["order-timeout-close","inventory-stock-reconcile","member-coupon-expire","orders-cache-broadcast","orders-sync"]',
     32, 10, 'ONLINE', v_now - 2 * v_day, v_now - 9000, 'DIRECT_JDBC',
     NULL, '{"appName":"order-service","appVersion":"2.4.1","sdkVersion":"1.1.0","port":18081,"pid":1,"bootId":"ord3c42e","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":true}'),
    ('worker-etl-1', 'etl', 'worker-etl-5a8d2c-a1b4k', '10.244.3.11', 2,
     '["daily-ledger-reconcile","batch-extract"]',
     8, 3, 'ONLINE', v_now - 3 * v_day, v_now - 4000, 'HTTP_PULL',
     NULL, '{"appName":"etl-reconcile-worker","appVersion":"1.8.0","sdkVersion":"1.1.0","port":18301,"pid":1,"bootId":"etl4d78f","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":true}'),
    ('worker-etl-2', 'etl', 'worker-etl-5a8d2c-c7m9p', '10.244.3.12', 2,
     '["daily-ledger-reconcile","batch-extract"]',
     8, 2, 'ONLINE', v_now - 3 * v_day, v_now - 5000, 'HTTP_PULL',
     NULL, '{"appName":"etl-reconcile-worker","appVersion":"1.8.0","sdkVersion":"1.1.0","port":18302,"pid":1,"bootId":"etl5e91a","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":true}'),
    ('worker-risk-1', 'risk', 'worker-risk-4f9e1b-r2v8n', '10.244.3.21', 2,
     '["risk-score-eval","risk-compliance-review"]',
     8, 2, 'ONLINE', v_now - 2 * v_day, v_now - 6000, 'HTTP_PULL',
     NULL, '{"appName":"risk-engine-worker","appVersion":"3.1.2","sdkVersion":"1.1.0","port":18303,"pid":1,"bootId":"rsk6f02b","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":false}'),
    ('worker-settlement-1', 'settlement', 'worker-settlement-9d2a6f-s5t3w', '10.244.3.31', 2,
     '["small-auto-settle","fast-settle","settlement-payout","settlement-final-report"]',
     8, 2, 'ONLINE', v_now - 2 * v_day, v_now - 6000, 'HTTP_PULL',
     NULL, '{"appName":"settlement-worker","appVersion":"2.9.0","sdkVersion":"1.1.0","port":18304,"pid":1,"bootId":"stl7a15c","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":true}'),
    ('worker-orders-remote-1', 'orders', 'worker-orders-5c8b7a-m4q2v', '10.244.4.21', 2,
     '["order-timeout-close","inventory-stock-reconcile","orders-cache-broadcast","orders-sync"]',
     16, 6, 'ONLINE', v_now - 2 * v_day, v_now - 6000, 'HTTP_PULL',
     NULL, '{"appName":"orders-remote-worker","appVersion":"2.4.1","sdkVersion":"1.1.0","port":18201,"pid":1,"bootId":"orr8b33d","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":true}'),
    ('worker-billing-remote-1', 'billing', 'worker-billing-6a4e2d-p9w3x', '10.244.5.12', 2,
     '["billing-daily-settlement","invoice-tax-sync","risk-trade-audit","billing-rate-broadcast","settlement-recheck-manual","billing-reconcile"]',
     16, 7, 'ONLINE', v_now - 4 * v_day, v_now - 8000, 'HTTP_PULL',
     NULL, '{"appName":"billing-remote-worker","appVersion":"2.1.0","sdkVersion":"1.1.0","port":18202,"pid":1,"bootId":"bil9c44e","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":false}'),
    ('worker-demo-1', 'demo', 'worker-demo-8a2c1e-d4f6g', '10.244.6.10', 2,
     '["demo-health-check","demo-order-summary"]',
     4, 0, 'ONLINE', v_now - 5 * v_day, v_now - 7000, 'HTTP_PULL',
     NULL, '{"appName":"demo-sandbox-worker","appVersion":"1.1.0","sdkVersion":"1.1.0","port":18401,"pid":1,"bootId":"dmo0d55f","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":true}'),
    ('order-svc-pod-3', 'orders', 'order-svc-7d9f6c-z8w1n', '10.244.1.20', 3,
     '["order-timeout-close","orders-cache-broadcast"]',
     16, 0, 'OFFLINE', v_now - 3 * v_day, v_now - 18 * v_min, 'DIRECT_JDBC',
     'GRACEFUL_SHUTDOWN', '{"appName":"order-service","appVersion":"2.4.0","sdkVersion":"1.1.0","port":18083,"pid":1,"bootId":"ord0e66a","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":true}'),
    ('worker-etl-3', 'etl', 'worker-etl-5a8d2c-k9z2q', '10.244.3.13', 2,
     '["daily-ledger-reconcile","batch-extract"]',
     8, 0, 'OFFLINE', v_now - 2 * v_day, v_now - 27 * v_min, 'HTTP_PULL',
     'HEARTBEAT_TIMEOUT', '{"appName":"etl-reconcile-worker","appVersion":"1.8.0","sdkVersion":"1.1.0","port":18305,"pid":1,"bootId":"etl1f77b","javaVersion":"21.0.13","osName":"Linux","osArch":"amd64","virtualThreadsActive":true}');

  -- =========================================================================
  -- 2. 业务排除日历（4 条：2 条 global 公共只读 + 2 条租户私有，覆盖全部 4 类规则）
  -- =========================================================================
  INSERT INTO ateng_job_calendar
    (id, tenant_id, calendar_key, display_name, description, zone_id, rules_json, updated_by, version, created_at, updated_at)
  VALUES
    ('019b7c00-0001-7000-8000-000000000001', 'global', 'cn-statutory-holidays-2026',
     '2026 中国法定节假日（平台公共）',
     '全平台账务、动态切片与工作流共享的法定节假日及周末排除日历，普通租户只读复用',
     'Asia/Shanghai',
     '{"excludedDates":["2026-01-01","2026-04-05","2026-05-01","2026-06-19","2026-09-25","2026-10-01","2026-10-02","2027-01-01"],"excludedRanges":[{"start":"2026-02-16T00:00:00","end":"2026-02-23T00:00:00"}],"excludedDaysOfWeek":["SATURDAY","SUNDAY"],"excludedDailyWindows":[]}',
     'platform-admin', 3, v_now - 30 * v_day, v_now - 2 * v_day),
    ('019b7c00-0002-7000-8000-000000000002', 'global', 'weekly-release-freeze',
     '例行发布跨午夜封网窗（平台公共）',
     '规避每晚 23:30 至次日 01:30 发版切流与核心库备份窗口，防止报表任务争抢 I/O',
     'Asia/Shanghai',
     '{"excludedDates":[],"excludedRanges":[{"start":"2026-12-31T20:00:00","end":"2027-01-01T08:00:00"}],"excludedDaysOfWeek":[],"excludedDailyWindows":[{"start":"23:30:00","end":"01:30:00"}]}',
     'sre-release-bot', 2, v_now - 20 * v_day, v_now - 4 * v_day),
    ('019b7c00-0003-7000-8000-000000000003', 'default', 'billing-month-end-window',
     '财务月末结账静默日历',
     '同时包含固定关账日、周末、跨午夜维护时段与季度审计精确区间的 4 类组合规则示例',
     'Asia/Shanghai',
     '{"excludedDates":["2026-12-31","2027-01-01","2027-01-31"],"excludedRanges":[{"start":"2026-12-30T22:00:00","end":"2026-12-31T06:00:00"}],"excludedDaysOfWeek":["SATURDAY","SUNDAY"],"excludedDailyWindows":[{"start":"22:00:00","end":"06:00:00"}]}',
     'fin-ops-alice', 4, v_now - 14 * v_day, v_now - 6 * v_hour),
    ('019b7c00-0004-7000-8000-000000000004', 'default', 'promo-peak-blackout',
     '大促峰值非核心任务封窗',
     '用于大促零点流量洪峰期间按需挂载至非核心统计任务，当前暂未绑定任何定义',
     'Asia/Shanghai',
     '{"excludedDates":["2026-11-11","2026-12-12"],"excludedRanges":[{"start":"2026-11-10T23:00:00","end":"2026-11-11T03:00:00"}],"excludedDaysOfWeek":[],"excludedDailyWindows":[{"start":"19:55:00","end":"20:30:00"}]}',
     'ops-chen', 1, v_now - 10 * v_day, v_now - 10 * v_day);

  -- =========================================================================
  -- 3. 任务定义（default 租户 23 条：覆盖 CLUSTER / BROADCAST / SHARDING / HttpJob / 工作流节点 / 孤儿）
  -- =========================================================================
  INSERT INTO ateng_job_definition
    (id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
     trigger_type, trigger_config, default_params, params_schema,
     overlapping_policy, misfire_policy, misfire_threshold_ms, max_concurrency, max_queue_size, running_count,
     max_retries, retry_backoff_ms, failover_max_retries, timeout_ms, enabled,
     next_fire_at, last_fire_at, consecutive_failures, alert_failure_threshold, alert_cooldown_ms,
     last_alert_at, suppressed_alert_count, calendar_key, source, updated_by, version, created_at, updated_at,
     execution_mode, shard_max_concurrency, shard_fail_fast, shard_reduce_on_partial_failure)
  VALUES
    (def_archive, 'default', 'archive-cold-audit-log', 'http-egress', 'archive-cold-audit-log',
     '季度审计冷数据归档', '按季将低频合规日志压缩转存至对象存储归档桶',
     'CRON', '{"cron":"0 0 3 1 * *","zoneId":"Asia/Shanghai"}', '{"retentionDays":180}', NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 1, 5000, 1, 300000, 0,
     NULL, v_now - 2 * v_day, 0, 1, 300000, NULL, 0, NULL, 'CODE', 'ops-chen', 2, v_now - 20 * v_day, v_now - 5 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_wf_extract, 'default', 'batch-extract', 'etl', 'batch-extract',
     '工作流 ETL 批次数据抽取', '抽取待结算渠道流水并输出结构化金额与风险条目明细供下游条件路由',
     'MANUAL', '{}', '{"batchId":"BATCH-20261231","totalAmount":268000,"currency":"CNY","vip":true}', v_extract_schema,
     'CONCURRENT', 'IGNORE', 60000, 4, 0, 0, 1, 5000, 1, 120000, 1,
     NULL, v_now - 8 * v_min, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'etl-svc', 2, v_now - 10 * v_day, v_now - 2 * v_hour,
     'CLUSTER', 0, 0, 0),

    (def_billing, 'default', 'billing-daily-settlement', 'billing', 'billing-daily-settlement',
     '商户日终清分对账', '工作日自动汇总多渠道交易流水并与银联/网联清分文件逐笔核对（自动跳过法定节假日）',
     'CRON', '{"cron":"0 0 9 * * MON-FRI","zoneId":"Asia/Shanghai"}', '{"channel":"UNIONPAY","limitFen":100}', NULL,
     'SKIP', 'FIRE_ONCE', 60000, 1, 0, 0, 3, 5000, 1, 180000, 1,
     v_now + 45 * v_min, v_now - 12 * v_min, 0, 2, 300000, NULL, 0, 'cn-statutory-holidays-2026', 'CONSOLE', 'sre-alice', 5, v_now - 25 * v_day, v_now - 2 * v_hour,
     'CLUSTER', 0, 0, 0),

    (def_bill_bc, 'default', 'billing-rate-broadcast', 'billing', 'billing-rate-broadcast',
     '账务费率表全节点广播刷新', '向 billing 工作组全部在线跨库节点广播重载最新渠道费率与汇率缓存',
     'CRON', '{"cron":"0 */30 * * * *","zoneId":"Asia/Shanghai"}', '{"scope":"fx-rates"}', NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 1, 5000, 1, 30000, 1,
     v_now + 18 * v_min, v_now - 12 * v_min, 0, 1, 300000, NULL, 0, NULL, 'CODE', 'billing-svc', 2, v_now - 12 * v_day, v_now - 1 * v_day,
     'BROADCAST', 0, 0, 0),

    (def_shard_recon, 'default', 'daily-ledger-reconcile', 'etl', 'daily-ledger-reconcile',
     '全球多区域日终账单动态切片对账', '按地理大区与账户区间动态拆分为 8 个分片，由双副本零 DB etl 节点并发拉取消费并流式 Reduce 汇总',
     'CRON', '{"cron":"0 30 2 * * *","zoneId":"Asia/Shanghai"}', '{"batchId":"BATCH-20261231","shardCount":8,"recordsPerShard":100}', v_shard_schema,
     'SKIP', 'FIRE_ONCE', 60000, 1, 0, 0, 2, 5000, 1, 300000, 1,
     v_now + 3 * v_hour, v_now - 1 * v_min, 0, 2, 300000, NULL, 0, 'cn-statutory-holidays-2026', 'CODE', 'etl-svc', 3, v_now - 9 * v_day, v_now - 1 * v_hour,
     'SHARDING', 4, 0, 0),

    (def_http_erp, 'default', 'erp-daily-report-http', 'http-egress', 'ateng.http',
     'ERP 日报零代码回调（HttpJob）', '经独立 http-egress 出口组回调内网 ERP 报表接口，通过 ${ENV_VAR} 注入鉴权并执行 JSONPath 断言',
     'CRON', '{"cron":"0 0 8 * * MON-FRI","zoneId":"Asia/Shanghai"}', v_http_erp_params, NULL,
     'SKIP', 'FIRE_ONCE', 60000, 1, 0, 0, 2, 5000, 1, 30000, 1,
     v_now + 65 * v_min, v_now - 25 * v_min, 0, 2, 300000, NULL, 0, 'cn-statutory-holidays-2026', 'CONSOLE', 'sre-alice', 3, v_now - 8 * v_day, v_now - 3 * v_hour,
     'CLUSTER', 0, 0, 0),

    (def_wf_fast, 'default', 'fast-settle', 'settlement', 'fast-settle',
     '低风险极速结算通道', '风控评分低于阈值时自动直通极速清算通道',
     'MANUAL', '{}', '{"channel":"FAST_TRACK"}', NULL,
     'CONCURRENT', 'IGNORE', 60000, 4, 0, 0, 1, 5000, 1, 60000, 1,
     NULL, v_now - 4 * v_hour, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'settlement-svc', 1, v_now - 10 * v_day, v_now - 2 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_http_hb, 'default', 'heartbeat-http-probe', 'http-egress', 'ateng.http',
     '核心网关健康探活（HttpJob）', '定时探测内网业务网关 /actuator/health 并断言 $.status == UP',
     'FIXED_RATE', '{"intervalMs":60000}', v_http_hb_params, NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 0, 5000, 0, 10000, 1,
     v_now + 24000, v_now - 36000, 0, 3, 300000, NULL, 0, NULL, 'CONSOLE', 'sre-alice', 1, v_now - 7 * v_day, v_now - 7 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_inv, 'default', 'inventory-stock-reconcile', 'orders', 'inventory-stock-reconcile',
     '全渠道库存差异校验', '每 15 分钟比对总仓账面库存与各门店预占库存并触发差异告警',
     'CRON', '{"cron":"0 */15 * * * *","zoneId":"Asia/Shanghai"}', '{"warehouse":"ALL"}', NULL,
     'QUEUE', 'IGNORE', 60000, 1, 10, 1, 2, 5000, 1, 120000, 1,
     v_now + 11 * v_min, v_now - 4 * v_min, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'orders-svc', 2, v_now - 18 * v_day, v_now - 3 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_invoice, 'default', 'invoice-tax-sync', 'billing', 'invoice-tax-sync',
     '电子发票税控回执同步', '拉取税控平台异步开票结果并更新账单发票状态（跳过节假日）',
     'FIXED_DELAY', '{"delayMs":30000}', '{"batchSize":100}', NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 2, 5000, 1, 60000, 1,
     v_now + 22000, v_now - 8000, 0, 2, 300000, NULL, 0, 'cn-statutory-holidays-2026', 'CODE', 'billing-svc', 1, v_now - 15 * v_day, v_now - 2 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_orphan, 'default', 'legacy-erp-export', 'orders', 'legacy-erp-export-removed',
     '历史 ERP 凭证导出（已下线）', '旧版财务接口已迁移至 erp-daily-report-http，留作孤儿定义告警示例',
     'CRON', '{"cron":"0 30 1 * * *","zoneId":"Asia/Shanghai"}', NULL, NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 0, 5000, 1, 60000, 0,
     NULL, v_now - 12 * v_day, 0, 1, 300000, NULL, 0, NULL, 'CODE', 'ops-chen', 4, v_now - 40 * v_day, v_now - 10 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_coupon, 'default', 'member-coupon-expire', 'orders', 'member-coupon-expire',
     '会员到期券自动核销', '每日零点扫描已过期营销优惠券并批量回退预算额度',
     'CRON', '{"cron":"0 0 0 * * *","zoneId":"Asia/Shanghai"}', '{"chunkSize":500}', NULL,
     'SKIP', 'FIRE_ONCE', 60000, 1, 0, 0, 1, 5000, 1, 180000, 1,
     v_now + 12 * v_hour, v_now - 12 * v_hour, 0, 1, 300000, NULL, 0, NULL, 'CODE', 'orders-svc', 1, v_now - 18 * v_day, v_now - 5 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_webhook, 'default', 'notify-webhook-retry', 'http-egress', 'notify-webhook-retry',
     '外部回调失败兜底重试', '扫描商户异步通知死信队列并按指数退避重推签名回调',
     'FIXED_RATE', '{"intervalMs":120000}', '{"maxBatch":50}', NULL,
     'CONCURRENT', 'IGNORE', 60000, 4, 0, 0, 3, 5000, 1, 60000, 1,
     v_now + 85000, v_now - 35000, 1, 3, 300000, NULL, 0, NULL, 'CODE', 'ops-chen', 2, v_now - 16 * v_day, v_now - 1 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_order_to, 'default', 'order-timeout-close', 'orders', 'order-timeout-close',
     '未支付订单超时自动关单', '由业务同事务 TransactionalEnqueue 延迟 30 分钟投递，支持 bizKey 幂等改期与撤单',
     'MANUAL', '{}', '{"orderId":"ORD-20261231-8801","reason":"TIMEOUT_UNPAID","notifyCustomer":true,"batchSize":50}', v_order_schema,
     'CONCURRENT', 'IGNORE', 60000, 16, 0, 1, 1, 5000, 1, 30000, 1,
     NULL, v_now - 2 * v_min, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'orders-svc', 3, v_now - 22 * v_day, v_now - 1 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_ord_bc, 'default', 'orders-cache-broadcast', 'orders', 'orders-cache-broadcast',
     '订单集群本地缓存全节点刷新', '按在线 WorkerNode 快照扇出定向子执行刷新各节点商品价格与风控白名单本地缓存',
     'CRON', '{"cron":"0 */20 * * * *","zoneId":"Asia/Shanghai"}', '{"cacheRegion":"sku-price","forceReload":true}', NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 1, 5000, 1, 45000, 1,
     v_now + 15 * v_min, v_now - 5 * v_min, 1, 2, 300000, NULL, 0, NULL, 'CODE', 'orders-svc', 3, v_now - 12 * v_day, v_now - 4 * v_hour,
     'BROADCAST', 0, 0, 0),

    (def_bi_etl, 'default', 'report-bi-etl-hourly', 'http-egress', 'report-bi-etl-hourly',
     '经营看板小时级宽表汇总', '汇总近 1 小时 GMV、支付转化与退款指标写入分析库（自动避开发布封网窗）',
     'CRON', '{"cron":"0 5 * * * *","zoneId":"Asia/Shanghai"}', '{"windowHours":1}', NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 1, 1, 5000, 1, 240000, 1,
     v_now + 32 * v_min, v_now - 28 * v_min, 0, 2, 300000, NULL, 0, 'weekly-release-freeze', 'CODE', 'analytics-svc', 2, v_now - 15 * v_day, v_now - 1 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_wf_comp, 'default', 'risk-compliance-review', 'risk', 'risk-compliance-review',
     '高风险大额交易合规复核', '执行反洗钱名单交叉核验并签发合规放行凭据（complianceTicket）',
     'MANUAL', '{}', '{}', NULL,
     'CONCURRENT', 'IGNORE', 60000, 4, 0, 0, 1, 5000, 1, 90000, 1,
     NULL, v_now - 6 * v_min, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'risk-svc', 1, v_now - 10 * v_day, v_now - 2 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_wf_risk, 'default', 'risk-score-eval', 'risk', 'risk-score-eval',
     '实时交易风险评分引擎', '依据批次总金额与商户画像计算综合风控得分供 CEL 沙箱路由',
     'MANUAL', '{}', '{}', NULL,
     'CONCURRENT', 'IGNORE', 60000, 4, 0, 0, 1, 5000, 1, 60000, 1,
     NULL, v_now - 7 * v_min, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'risk-svc', 1, v_now - 10 * v_day, v_now - 2 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_risk, 'default', 'risk-trade-audit', 'billing', 'risk-trade-audit',
     '交易风控反欺诈巡检', '实时扫描异常高频大额交易流水并生成风控复核工单',
     'CRON', '{"cron":"0 */10 * * * *","zoneId":"Asia/Shanghai"}', '{"thresholdYuan":50000}', NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 1, 2, 5000, 1, 120000, 1,
     v_now + 7 * v_min, v_now - 3 * v_min, 0, 2, 300000, NULL, 0, 'billing-month-end-window', 'CODE', 'risk-svc', 2, v_now - 14 * v_day, v_now - 1 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_wf_report, 'default', 'settlement-final-report', 'settlement', 'settlement-final-report',
     '菱形汇聚终态结算报告', '汇总合规拨付/极速/小额通道产出并发布最终清结算回执',
     'MANUAL', '{}', '{}', NULL,
     'CONCURRENT', 'IGNORE', 60000, 4, 0, 0, 1, 5000, 1, 90000, 1,
     NULL, v_now - 4 * v_min, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'settlement-svc', 1, v_now - 10 * v_day, v_now - 2 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_wf_payout, 'default', 'settlement-payout', 'settlement', 'settlement-payout',
     '合规大额资金拨付执行器', '凭合规放行票据调用银行银企直连通道发起资金划拨',
     'MANUAL', '{}', '{}', NULL,
     'CONCURRENT', 'IGNORE', 60000, 4, 0, 0, 1, 5000, 1, 90000, 1,
     NULL, v_now - 5 * v_min, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'settlement-svc', 1, v_now - 10 * v_day, v_now - 2 * v_day,
     'CLUSTER', 0, 0, 0),

    (def_recheck, 'default', 'settlement-recheck-manual', 'billing', 'settlement-recheck-manual',
     '清分差错手工重核任务', '仅支持财务运维按需触发或人工重跑指定清分批次',
     'MANUAL', '{}', '{"batchDate":"2026-12-30"}', NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 0, 5000, 0, 180000, 1,
     NULL, v_now - 6 * v_hour, 0, 1, 300000, NULL, 0, NULL, 'API', 'fin-ops-alice', 1, v_now - 10 * v_day, v_now - 6 * v_hour,
     'CLUSTER', 0, 0, 0),

    (def_wf_small, 'default', 'small-auto-settle', 'settlement', 'small-auto-settle',
     '小额自动清结算通道', '金额低于 100,000 元时免风控直通自动结算通道',
     'MANUAL', '{}', '{"channel":"SMALL_AUTO"}', NULL,
     'CONCURRENT', 'IGNORE', 60000, 4, 0, 0, 1, 5000, 1, 60000, 1,
     NULL, v_now - 5 * v_hour, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'settlement-svc', 1, v_now - 10 * v_day, v_now - 2 * v_day,
     'CLUSTER', 0, 0, 0),

    ('019b7a00-0024-7000-8000-000000000024', 'default', 'demo-health-check', 'demo', 'demo-health-check',
     '在线演示服务巡检', 'demo 只读体验工作组下的周期巡检任务，用于演示工作组隔离与只读锁保护',
     'CRON', '{"cron":"0 */5 * * * *","zoneId":"Asia/Shanghai"}', '{"region":"demo"}', NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 1, 5000, 1, 30000, 1,
     v_now + 3 * v_min, v_now - 2 * v_min, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'demo-svc', 1, v_now - 5 * v_day, v_now - 1 * v_day,
     'CLUSTER', 0, 0, 0),

    ('019b7a00-0025-7000-8000-000000000025', 'default', 'demo-order-summary', 'demo', 'demo-order-summary',
     '在线演示订单汇总', 'demo 工作组只读展示示例，配合 demo-viewer 受限令牌验证跨组隔离',
     'CRON', '{"cron":"0 0 * * * *","zoneId":"Asia/Shanghai"}', '{"window":"1h"}', NULL,
     'SKIP', 'FIRE_ONCE', 60000, 1, 0, 0, 1, 5000, 1, 60000, 1,
     v_now + 28 * v_min, v_now - 32 * v_min, 0, 2, 300000, NULL, 0, 'cn-statutory-holidays-2026', 'CODE', 'demo-svc', 2, v_now - 5 * v_day, v_now - 4 * v_hour,
     'CLUSTER', 0, 0, 0);

  -- tenant-alpha 租户仿真定义（供 sample-host-integration 企业门户免登嵌入截图展示饱满大盘）
  INSERT INTO ateng_job_definition
    (id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
     trigger_type, trigger_config, default_params, params_schema,
     overlapping_policy, misfire_policy, misfire_threshold_ms, max_concurrency, max_queue_size, running_count,
     max_retries, retry_backoff_ms, failover_max_retries, timeout_ms, enabled,
     next_fire_at, last_fire_at, consecutive_failures, alert_failure_threshold, alert_cooldown_ms,
     last_alert_at, suppressed_alert_count, calendar_key, source, updated_by, version, created_at, updated_at,
     execution_mode, shard_max_concurrency, shard_fail_fast, shard_reduce_on_partial_failure)
  VALUES
    ('019b7a10-0001-7000-8000-000000000001', 'tenant-alpha', 'alpha-orders-sync', 'orders', 'orders-sync',
     'Alpha 商户订单定时同步', '同步 Alpha 租户渠道增量订单至统一履约中台',
     'CRON', '{"cron":"0 */5 * * * *","zoneId":"Asia/Shanghai"}', '{"tenant":"tenant-alpha"}', NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 1, 2, 5000, 1, 60000, 1,
     v_now + 3 * v_min, v_now - 2 * v_min, 0, 2, 300000, NULL, 0, 'cn-statutory-holidays-2026', 'CODE', 'platform-admin', 2, v_now - 10 * v_day, v_now - 1 * v_day, 'CLUSTER', 0, 0, 0),
    ('019b7a10-0002-7000-8000-000000000002', 'tenant-alpha', 'alpha-billing-reconcile', 'billing', 'billing-reconcile',
     'Alpha 租户账单日终对账', '按租户隔离核对每日账务实收实付明细',
     'CRON', '{"cron":"0 0 2 * * *","zoneId":"Asia/Shanghai"}', '{"tenant":"tenant-alpha"}', NULL,
     'SKIP', 'FIRE_ONCE', 60000, 1, 0, 1, 2, 5000, 1, 120000, 1,
     v_now + 8 * v_hour, v_now - 16 * v_hour, 0, 2, 300000, NULL, 0, 'cn-statutory-holidays-2026', 'CODE', 'platform-admin', 2, v_now - 10 * v_day, v_now - 1 * v_day, 'CLUSTER', 0, 0, 0),
    ('019b7a10-0003-7000-8000-000000000003', 'tenant-alpha', 'alpha-cache-broadcast', 'orders', 'orders-cache-broadcast',
     'Alpha 节点缓存广播刷新', '全节点广播刷新 Alpha 租户价格策略本地缓存',
     'CRON', '{"cron":"0 */30 * * * *","zoneId":"Asia/Shanghai"}', '{"tenant":"tenant-alpha"}', NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 1, 5000, 1, 30000, 1,
     v_now + 14 * v_min, v_now - 16 * v_min, 0, 1, 300000, NULL, 0, NULL, 'CODE', 'platform-admin', 1, v_now - 8 * v_day, v_now - 1 * v_day, 'BROADCAST', 0, 0, 0),
    ('019b7a10-0004-7000-8000-000000000004', 'tenant-alpha', 'alpha-erp-webhook', 'http-egress', 'ateng.http',
     'Alpha ERP 回调（HttpJob）', '零代码回调 Alpha 商户 ERP 回调地址',
     'CRON', '{"cron":"0 0 9 * * MON-FRI","zoneId":"Asia/Shanghai"}', v_http_erp_params, NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 1, 5000, 1, 30000, 1,
     v_now + 55 * v_min, v_now - 1 * v_hour, 0, 2, 300000, NULL, 0, 'cn-statutory-holidays-2026', 'CONSOLE', 'platform-admin', 1, v_now - 6 * v_day, v_now - 6 * v_day, 'CLUSTER', 0, 0, 0),
    ('019b7a10-0005-7000-8000-000000000005', 'tenant-alpha', 'alpha-order-timeout', 'orders', 'order-timeout-close',
     'Alpha 延迟超时关单', '同事务延迟关单处理器',
     'MANUAL', '{}', '{"orderId":"ALP-1001"}', v_order_schema,
     'CONCURRENT', 'IGNORE', 60000, 8, 0, 1, 1, 5000, 1, 30000, 1,
     NULL, v_now - 4 * v_min, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'platform-admin', 1, v_now - 9 * v_day, v_now - 1 * v_day, 'CLUSTER', 0, 0, 0),
    ('019b7a10-0006-7000-8000-000000000006', 'tenant-alpha', 'alpha-inventory-check', 'orders', 'inventory-stock-reconcile',
     'Alpha 渠道库存盘点', '定时盘点 Alpha 独立仓库存差异',
     'FIXED_RATE', '{"intervalMs":300000}', NULL, NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 1, 5000, 1, 60000, 1,
     v_now + 190000, v_now - 110000, 0, 2, 300000, NULL, 0, NULL, 'CODE', 'platform-admin', 1, v_now - 9 * v_day, v_now - 2 * v_day, 'CLUSTER', 0, 0, 0),
    ('019b7a10-0007-7000-8000-000000000007', 'tenant-alpha', 'alpha-legacy-archive', 'orders', 'orders-sync',
     'Alpha 季度手工归档', '按需停用归档定义',
     'CRON', '{"cron":"0 0 4 1 * *","zoneId":"Asia/Shanghai"}', NULL, NULL,
     'SKIP', 'IGNORE', 60000, 1, 0, 0, 0, 5000, 1, 120000, 0,
     NULL, v_now - 10 * v_day, 0, 1, 300000, NULL, 0, NULL, 'CONSOLE', 'platform-admin', 1, v_now - 10 * v_day, v_now - 5 * v_day, 'CLUSTER', 0, 0, 0);

  -- =========================================================================
  -- 4. DefinitionRevision 完整 5 版本审计链（billing-daily-settlement）
  -- =========================================================================
  INSERT INTO ateng_job_definition_revision
    (id, tenant_id, definition_id, definition_key, revision_no, action, rollback_from_revision,
     reason, operator, snapshot_json, diff_summary, created_at)
  VALUES
    ('019b7d00-0001-7000-8000-000000000001', 'default', def_billing, 'billing-daily-settlement', 1, 'CREATE', NULL,
     '应用首次自动发现 @AtengJob 建档', 'billing-svc',
     '{"workerGroup":"billing","handlerName":"billing-daily-settlement","displayName":"商户日终清分对账","description":"每日汇总交易流水并核对银联清分文件","triggerType":"CRON","triggerConfig":"{\"cron\":\"0 0 2 * * *\",\"zoneId\":\"Asia/Shanghai\"}","defaultParams":"{\"channel\":\"UNIONPAY\",\"limitFen\":100}","paramsSchema":null,"overlappingPolicy":"SKIP","misfirePolicy":"IGNORE","misfireThresholdMs":60000,"maxConcurrency":1,"maxQueueSize":0,"maxRetries":1,"retryBackoffMs":5000,"failoverMaxRetries":1,"timeoutMs":60000,"enabled":true,"alertFailureThreshold":1,"alertCooldownMs":300000,"calendarKey":null,"executionMode":"CLUSTER"}',
     '{"changes":[{"field":"triggerConfig","before":null,"after":"{\"cron\":\"0 0 2 * * *\",\"zoneId\":\"Asia/Shanghai\"}"},{"field":"maxRetries","before":null,"after":"1"},{"field":"timeoutMs","before":null,"after":"60000"},{"field":"enabled","before":null,"after":"true"}]}',
     v_now - 25 * v_day),

    ('019b7d00-0002-7000-8000-000000000002', 'default', def_billing, 'billing-daily-settlement', 2, 'UPDATE', NULL,
     '绑定 2026 法定节假日排除日历，改至工作日 09:00 并放宽超时与重试保护', 'sre-alice',
     '{"workerGroup":"billing","handlerName":"billing-daily-settlement","displayName":"商户日终清分对账","description":"工作日自动汇总多渠道交易流水并与银联/网联清分文件逐笔核对（自动跳过法定节假日）","triggerType":"CRON","triggerConfig":"{\"cron\":\"0 0 9 * * MON-FRI\",\"zoneId\":\"Asia/Shanghai\"}","defaultParams":"{\"channel\":\"UNIONPAY\",\"limitFen\":100}","paramsSchema":null,"overlappingPolicy":"SKIP","misfirePolicy":"FIRE_ONCE","misfireThresholdMs":60000,"maxConcurrency":1,"maxQueueSize":0,"maxRetries":3,"retryBackoffMs":5000,"failoverMaxRetries":1,"timeoutMs":180000,"enabled":true,"alertFailureThreshold":2,"alertCooldownMs":300000,"calendarKey":"cn-statutory-holidays-2026","executionMode":"CLUSTER"}',
     '{"changes":[{"field":"triggerConfig","before":"{\"cron\":\"0 0 2 * * *\",\"zoneId\":\"Asia/Shanghai\"}","after":"{\"cron\":\"0 0 9 * * MON-FRI\",\"zoneId\":\"Asia/Shanghai\"}"},{"field":"calendarKey","before":null,"after":"cn-statutory-holidays-2026"},{"field":"misfirePolicy","before":"IGNORE","after":"FIRE_ONCE"},{"field":"maxRetries","before":"1","after":"3"},{"field":"timeoutMs","before":"60000","after":"180000"},{"field":"alertFailureThreshold","before":"1","after":"2"}]}',
     v_now - 6 * v_day),

    ('019b7d00-0003-7000-8000-000000000003', 'default', def_billing, 'billing-daily-settlement', 3, 'UPDATE', NULL,
     '压测窗口临时调小超时阈值并误切为高频每 15 分钟触发', 'ops-bob',
     '{"workerGroup":"billing","handlerName":"billing-daily-settlement","displayName":"商户日终清分对账","description":"工作日自动汇总多渠道交易流水并与银联/网联清分文件逐笔核对（自动跳过法定节假日）","triggerType":"CRON","triggerConfig":"{\"cron\":\"0 */15 * * * *\",\"zoneId\":\"Asia/Shanghai\"}","defaultParams":"{\"channel\":\"UNIONPAY\",\"limitFen\":100}","paramsSchema":null,"overlappingPolicy":"SKIP","misfirePolicy":"FIRE_ONCE","misfireThresholdMs":60000,"maxConcurrency":1,"maxQueueSize":0,"maxRetries":0,"retryBackoffMs":5000,"failoverMaxRetries":1,"timeoutMs":30000,"enabled":true,"alertFailureThreshold":2,"alertCooldownMs":300000,"calendarKey":null,"executionMode":"CLUSTER"}',
     '{"changes":[{"field":"triggerConfig","before":"{\"cron\":\"0 0 9 * * MON-FRI\",\"zoneId\":\"Asia/Shanghai\"}","after":"{\"cron\":\"0 */15 * * * *\",\"zoneId\":\"Asia/Shanghai\"}"},{"field":"calendarKey","before":"cn-statutory-holidays-2026","after":null},{"field":"maxRetries","before":"3","after":"0"},{"field":"timeoutMs","before":"180000","after":"30000"}]}',
     v_now - 5 * v_hour),

    ('019b7d00-0004-7000-8000-000000000004', 'default', def_billing, 'billing-daily-settlement', 4, 'DISABLE', NULL,
     '值班巡检发现清分频率异常，紧急停用核查', 'sre-alice',
     '{"workerGroup":"billing","handlerName":"billing-daily-settlement","displayName":"商户日终清分对账","description":"工作日自动汇总多渠道交易流水并与银联/网联清分文件逐笔核对（自动跳过法定节假日）","triggerType":"CRON","triggerConfig":"{\"cron\":\"0 */15 * * * *\",\"zoneId\":\"Asia/Shanghai\"}","defaultParams":"{\"channel\":\"UNIONPAY\",\"limitFen\":100}","paramsSchema":null,"overlappingPolicy":"SKIP","misfirePolicy":"FIRE_ONCE","misfireThresholdMs":60000,"maxConcurrency":1,"maxQueueSize":0,"maxRetries":0,"retryBackoffMs":5000,"failoverMaxRetries":1,"timeoutMs":30000,"enabled":false,"alertFailureThreshold":2,"alertCooldownMs":300000,"calendarKey":null,"executionMode":"CLUSTER"}',
     '{"changes":[{"field":"enabled","before":"true","after":"false"}]}',
     v_now - 3 * v_hour),

    ('019b7d00-0005-7000-8000-000000000005', 'default', def_billing, 'billing-daily-settlement', 5, 'ROLLBACK', 2,
     '一键追加式回滚至稳态版本 #2（恢复工作日 Cron、节假日日历与 180s 超时）', 'sre-alice',
     '{"workerGroup":"billing","handlerName":"billing-daily-settlement","displayName":"商户日终清分对账","description":"工作日自动汇总多渠道交易流水并与银联/网联清分文件逐笔核对（自动跳过法定节假日）","triggerType":"CRON","triggerConfig":"{\"cron\":\"0 0 9 * * MON-FRI\",\"zoneId\":\"Asia/Shanghai\"}","defaultParams":"{\"channel\":\"UNIONPAY\",\"limitFen\":100}","paramsSchema":null,"overlappingPolicy":"SKIP","misfirePolicy":"FIRE_ONCE","misfireThresholdMs":60000,"maxConcurrency":1,"maxQueueSize":0,"maxRetries":3,"retryBackoffMs":5000,"failoverMaxRetries":1,"timeoutMs":180000,"enabled":true,"alertFailureThreshold":2,"alertCooldownMs":300000,"calendarKey":"cn-statutory-holidays-2026","executionMode":"CLUSTER"}',
     '{"changes":[{"field":"triggerConfig","before":"{\"cron\":\"0 */15 * * * *\",\"zoneId\":\"Asia/Shanghai\"}","after":"{\"cron\":\"0 0 9 * * MON-FRI\",\"zoneId\":\"Asia/Shanghai\"}"},{"field":"calendarKey","before":null,"after":"cn-statutory-holidays-2026"},{"field":"maxRetries","before":"0","after":"3"},{"field":"timeoutMs","before":"30000","after":"180000"},{"field":"enabled","before":"false","after":"true"}]}',
     v_now - 2 * v_hour);

  -- =========================================================================
  -- 5. 近 24h 12 桶大盘历史执行数据（default 680 条 + tenant-alpha 420 条）
  -- =========================================================================
  FOR b IN 1..12 LOOP
    v_cnt := v_bucket_counts[b];
    FOR i IN 1..v_cnt LOOP
      v_ts := v_now - (13 - b) * 2 * v_hour + ((i * 6800000) / v_cnt);
      IF v_ts > v_now - 20 * v_min THEN
        v_ts := v_now - 22 * v_min - i * 1000;
      END IF;
      v_dur := 120 + ((b * 97 + i * 53) % 1450);
      IF (i % 37 = 0) THEN
        v_status := 'FAILED';
      ELSIF (i % 59 = 0) THEN
        v_status := 'CANCELLED';
      ELSIF (i % 79 = 0) THEN
        v_status := 'DISCARDED';
      ELSE
        v_status := 'SUCCEEDED';
      END IF;

      CASE (i % 7)
        WHEN 0 THEN v_def_id := def_billing; v_def_key := 'billing-daily-settlement'; v_wg := 'billing'; v_handler := 'billing-daily-settlement'; v_src := 'SCHEDULED';
        WHEN 1 THEN v_def_id := def_inv;     v_def_key := 'inventory-stock-reconcile'; v_wg := 'orders'; v_handler := 'inventory-stock-reconcile'; v_src := 'SCHEDULED';
        WHEN 2 THEN v_def_id := def_order_to; v_def_key := 'order-timeout-close'; v_wg := 'orders'; v_handler := 'order-timeout-close'; v_src := 'ONE_SHOT';
        WHEN 3 THEN v_def_id := def_http_erp; v_def_key := 'erp-daily-report-http'; v_wg := 'http-egress'; v_handler := 'ateng.http'; v_src := 'SCHEDULED';
        WHEN 4 THEN v_def_id := def_invoice; v_def_key := 'invoice-tax-sync'; v_wg := 'billing'; v_handler := 'invoice-tax-sync'; v_src := 'SCHEDULED';
        WHEN 5 THEN v_def_id := def_risk;    v_def_key := 'risk-trade-audit'; v_wg := 'billing'; v_handler := 'risk-trade-audit'; v_src := 'SCHEDULED';
        ELSE        v_def_id := def_bi_etl;  v_def_key := 'report-bi-etl-hourly'; v_wg := 'http-egress'; v_handler := 'report-bi-etl-hourly'; v_src := 'SCHEDULED';
      END CASE;

      v_id := format('019b7e%02s-%04s-7000-8000-%012s', lpad(b::TEXT, 2, '0'), lpad(i::TEXT, 4, '0'), lpad((b * 1000 + i)::TEXT, 12, '0'));
      INSERT INTO ateng_job_execution
        (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
         trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
         attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
         params_snapshot, result_summary, error_code, error_message, error_stack,
         trace_parent, target_node_id, parent_execution_id, root_execution_id,
         created_at, updated_at, execution_kind)
      VALUES
        (v_id, 'default', v_def_id, v_def_key, v_wg, v_handler,
         v_src, CASE WHEN v_src = 'ONE_SHOT' THEN 'order-service' ELSE 'scheduler' END,
         v_status, v_ts,
         CASE WHEN v_status = 'DISCARDED' THEN NULL ELSE v_ts + 25 END,
         v_ts + v_dur,
         CASE WHEN v_status = 'FAILED' THEN 2 ELSE 1 END, 2, 0,
         CASE v_wg WHEN 'billing' THEN 'worker-billing-remote-1' WHEN 'http-egress' THEN 'http-egress-hub-1' ELSE 'worker-orders-remote-1' END,
         CASE WHEN v_status = 'CANCELLED' THEN 1 ELSE 0 END,
         CASE WHEN v_src = 'ONE_SHOT' THEN format('ORD-20261231-%04s', b * 100 + i) ELSE NULL END,
         NULL,
         CASE WHEN v_status = 'SUCCEEDED' THEN 'processed=120, ok' ELSE NULL END,
         CASE WHEN v_status = 'FAILED' THEN 'DOWNSTREAM_TIMEOUT' WHEN v_status = 'CANCELLED' THEN 'CANCELLED' ELSE NULL END,
         CASE WHEN v_status = 'FAILED' THEN '下游接口响应超时，已达最大重试上限' ELSE NULL END,
         NULL, NULL, NULL, NULL, NULL,
         v_ts, v_ts + v_dur, 'STANDARD');
    END LOOP;
  END LOOP;

  -- tenant-alpha 近 24h 12 桶执行数据
  FOR b IN 1..12 LOOP
    v_cnt := v_alpha_counts[b];
    FOR i IN 1..v_cnt LOOP
      v_ts := v_now - (13 - b) * 2 * v_hour + ((i * 6800000) / v_cnt);
      IF v_ts > v_now - 10 * v_min THEN
        v_ts := v_now - 12 * v_min - i * 1000;
      END IF;
      v_dur := 95 + ((b * 71 + i * 41) % 620);
      IF (i % 33 = 0) THEN v_status := 'FAILED';
      ELSIF (i % 61 = 0) THEN v_status := 'CANCELLED';
      ELSE v_status := 'SUCCEEDED';
      END IF;
      v_id := format('019b7a%02s-%04s-7000-8000-%012s', lpad(b::TEXT, 2, '0'), lpad(i::TEXT, 4, '0'), lpad((b * 1000 + i)::TEXT, 12, '0'));
      INSERT INTO ateng_job_execution
        (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
         trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
         attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
         params_snapshot, result_summary, error_code, error_message, error_stack,
         trace_parent, target_node_id, parent_execution_id, root_execution_id,
         created_at, updated_at, execution_kind)
      VALUES
        (v_id, 'tenant-alpha',
         CASE WHEN i % 2 = 0 THEN '019b7a10-0001-7000-8000-000000000001' ELSE '019b7a10-0002-7000-8000-000000000002' END,
         CASE WHEN i % 2 = 0 THEN 'alpha-orders-sync' ELSE 'alpha-billing-reconcile' END,
         CASE WHEN i % 2 = 0 THEN 'orders' ELSE 'billing' END,
         CASE WHEN i % 2 = 0 THEN 'orders-sync' ELSE 'billing-reconcile' END,
         'SCHEDULED', 'scheduler', v_status, v_ts, v_ts + 20, v_ts + v_dur,
         1, 2, 0,
         CASE WHEN i % 2 = 0 THEN 'worker-orders-remote-1' ELSE 'worker-billing-remote-1' END,
         0, NULL, NULL, 'synced=64', NULL, NULL, NULL, NULL, NULL, NULL, NULL,
         v_ts, v_ts + v_dur, 'STANDARD');
    END LOOP;
  END LOOP;

  -- =========================================================================
  -- 6. M3 动态切片置顶样本（续跑成功 SHARD_PARENT + 首轮 6/8 失败 SHARD_PARENT）
  -- =========================================================================

  -- (6.1) 首轮失败 SHARD_PARENT（6 成功 + 2 失败：索引 2、5）
  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind, output_json, shard_index, shard_total,
     shard_dedup_key, resumed_from_execution_id, workflow_node_id)
  VALUES
    (exec_shard_fail_parent, 'default', def_shard_recon, 'daily-ledger-reconcile', 'etl', 'daily-ledger-reconcile',
     'MANUAL', 'sre-alice', 'FAILED', v_now - 26000, v_now - 25960, v_now - 21200,
     1, 2, 0, NULL, 0, 'RECON-BATCH-20261231',
     '{"batchId":"BATCH-20261231","shardCount":8,"recordsPerShard":100}',
     'total=8, succeeded=6, failed=2, cancelled=0',
     'SHARD_PARTIAL_FAILED', '2 个分片执行失败（索引 2、5 遇区域对账接口瞬时超时），支持一键不可变续跑失败分片', NULL,
     '00-3c8e7a1044b29f61a1e0c9d3f4a5b6c7-1234567890abcdef-01', NULL, NULL, exec_shard_fail_parent,
     v_now - 26000, v_now - 21200, 'SHARD_PARENT', NULL, NULL, 8, NULL, NULL, NULL);

  -- 首轮 SHARD_MAP
  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind, output_json, shard_index, shard_total,
     shard_dedup_key, resumed_from_execution_id, workflow_node_id)
  VALUES
    ('019b7f99-0020-7000-8000-000000000210', 'default', def_shard_recon, 'daily-ledger-reconcile', 'etl', 'daily-ledger-reconcile',
     'MANUAL', 'sre-alice', 'SUCCEEDED', v_now - 25950, v_now - 25920, v_now - 25510,
     1, 2, 0, 'worker-etl-1', 0, NULL,
     '{"batchId":"BATCH-20261231","shardCount":8,"recordsPerShard":100}',
     'mapped 8 shards (batchSize=500)', NULL, NULL, NULL,
     '00-3c8e7a1044b29f61a1e0c9d3f4a5b6c7-1234567890abcdef-01', NULL, exec_shard_fail_parent, exec_shard_fail_parent,
     v_now - 25950, v_now - 25510, 'SHARD_MAP',
     '{"batchId":"BATCH-20261231","mappedShards":8,"dispatchBatches":1}', NULL, 8, NULL, NULL, NULL);

  -- 首轮 8 个 SHARD_TASK（索引 2、5 FAILED，其余 6 片 SUCCEEDED）
  FOR i IN 0..7 LOOP
    v_orig_shard_id := format('019b7f99-0020-7000-8000-00000000022%s', i);
    INSERT INTO ateng_job_execution
      (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
       trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
       attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
       params_snapshot, result_summary, error_code, error_message, error_stack,
       trace_parent, target_node_id, parent_execution_id, root_execution_id,
       created_at, updated_at, execution_kind, output_json, shard_index, shard_total,
       shard_dedup_key, resumed_from_execution_id, workflow_node_id)
    VALUES
      (v_orig_shard_id, 'default', def_shard_recon, 'daily-ledger-reconcile', 'etl', 'daily-ledger-reconcile',
       'MANUAL', 'sre-alice',
       CASE WHEN i IN (2, 5) THEN 'FAILED' ELSE 'SUCCEEDED' END,
       v_now - 25500 + i * 20, v_now - 25400 + i * 80, v_now - 23800 + i * 160,
       CASE WHEN i IN (2, 5) THEN 2 ELSE 1 END, 2, 0,
       CASE WHEN i % 2 = 0 THEN 'worker-etl-1' ELSE 'worker-etl-2' END,
       0, NULL,
       format('{"batchId":"BATCH-20261231","shardIndex":%s,"region":"%s","rangeStart":%s,"rangeEnd":%s}', i, v_regions[i + 1], i * 100000 + 1, (i + 1) * 100000),
       CASE WHEN i IN (2, 5) THEN NULL ELSE format('region=%s, records=%s, ok', v_regions[i + 1], 100 + i * 10) END,
       CASE WHEN i IN (2, 5) THEN 'LEDGER_RPC_TIMEOUT' ELSE NULL END,
       CASE WHEN i IN (2, 5) THEN format('区域 %s 账务总账接口超时（shardIndex=%s/8, batchId=BATCH-20261231）', v_regions[i + 1], i) ELSE NULL END,
       NULL,
       '00-3c8e7a1044b29f61a1e0c9d3f4a5b6c7-1234567890abcdef-01', NULL, exec_shard_fail_parent, exec_shard_fail_parent,
       v_now - 25500 + i * 20, v_now - 23800 + i * 160, 'SHARD_TASK',
       CASE WHEN i IN (2, 5) THEN NULL ELSE format('{"batchId":"BATCH-20261231","shardIndex":%s,"region":"%s","processedRecords":%s,"matchedAmount":%s.50,"worker":"%s"}', i, v_regions[i + 1], 100 + i * 10, 124000 + i * 18500, CASE WHEN i % 2 = 0 THEN 'worker-etl-1' ELSE 'worker-etl-2' END) END,
       i, 8, md5(exec_shard_fail_parent || ':' || i), NULL, NULL);
  END LOOP;

  -- 首轮成功分片 #0 与失败分片 #2 的真实日志（供复用分片跳原日志 + 跨执行全文检索命中）
  INSERT INTO ateng_job_execution_log (execution_id, attempt, seq, tenant_id, level, logged_at, message)
  VALUES
    ('019b7f99-0020-7000-8000-000000000220', 1, 1, 'default', 'SYSTEM', v_now - 25400, 'Worker worker-etl-1 (HTTP_PULL) 认领动态分片索引 0/8，签发租约 (attempt=#1, lease=30s)'),
    ('019b7f99-0020-7000-8000-000000000220', 1, 2, 'default', 'INFO',   v_now - 25100, '开始动态切片对账: batchId=BATCH-20261231, shardIndex=0/8, region=CN-EAST, range=[1, 100000]'),
    ('019b7f99-0020-7000-8000-000000000220', 1, 3, 'default', 'INFO',   v_now - 24100, '分片核验完成: batchId=BATCH-20261231, region=CN-EAST, processedRecords=100, matchedAmount=124000.50 CNY'),
    ('019b7f99-0020-7000-8000-000000000220', 1, 4, 'default', 'SYSTEM', v_now - 23800, '回传受控 output_json (128 bytes) 并收口 SUCCEEDED'),

    ('019b7f99-0020-7000-8000-000000000222', 1, 1, 'default', 'SYSTEM', v_now - 25240, 'Worker worker-etl-1 (HTTP_PULL) 认领动态分片索引 2/8，签发租约 (attempt=#1, lease=30s)'),
    ('019b7f99-0020-7000-8000-000000000222', 1, 2, 'default', 'INFO',   v_now - 24980, '开始动态切片对账: batchId=BATCH-20261231, shardIndex=2/8, region=EU-WEST, endpoint=https://ledger-eu.svc.cluster.local/v2/reconcile?batchId=BATCH-20261231&range=200001-300000&strictChecksum=true'),
    ('019b7f99-0020-7000-8000-000000000222', 1, 3, 'default', 'WARN',   v_now - 24400, '欧盟节点账务查询慢响应: batchId=BATCH-20261231, shardIndex=2/8, region=EU-WEST, elapsedMs=4280'),
    ('019b7f99-0020-7000-8000-000000000222', 1, 4, 'default', 'ERROR',  v_now - 24100, 'LEDGER_RPC_TIMEOUT: 区域 EU-WEST 账务接口读取超时 (batchId=BATCH-20261231, shardIndex=2/8)，触发重试 #2'),
    ('019b7f99-0020-7000-8000-000000000222', 2, 1, 'default', 'SYSTEM', v_now - 23900, 'Worker worker-etl-2 (HTTP_PULL) 接管重试分片索引 2/8 (attempt=#2)'),
    ('019b7f99-0020-7000-8000-000000000222', 2, 2, 'default', 'ERROR',  v_now - 23480, 'LEDGER_RPC_TIMEOUT: 重试耗尽仍无法连接欧盟对账节点 (batchId=BATCH-20261231, shardIndex=2/8, region=EU-WEST)');

  -- (6.2) 置顶第 1 行：不可变「续跑失败分片」派生的新 SHARD_PARENT（6 片复用快照 + 2 片补跑 + Reduce SUCCEEDED）
  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind, output_json, shard_index, shard_total,
     shard_dedup_key, resumed_from_execution_id, workflow_node_id)
  VALUES
    (exec_shard_resumed_parent, 'default', def_shard_recon, 'daily-ledger-reconcile', 'etl', 'daily-ledger-reconcile',
     'RERUN', 'sre-alice', 'SUCCEEDED', v_now - 14000, v_now - 13960, v_now - 11400,
     1, 2, 0, NULL, 0, 'RECON-BATCH-20261231-R1',
     '{"batchId":"BATCH-20261231","shardCount":8,"recordsPerShard":100}',
     'reduced: 8 shards (6 reused, 2 retried), totalRecords=1080', NULL, NULL, NULL,
     '00-3c8e7a1044b29f61a1e0c9d3f4a5b6c7-abcdef1234567890-01', NULL, NULL, exec_shard_fail_parent,
     v_now - 14000, v_now - 11400, 'SHARD_PARENT',
     '{"batchId":"BATCH-20261231","shardCount":8,"reusedShards":6,"retriedShards":2,"totalRecords":1080,"grandTotalCny":1510004.00,"workers":["worker-etl-1","worker-etl-2"]}',
     NULL, 8, NULL, exec_shard_fail_parent, NULL);

  -- 续跑父实例下 8 个 SHARD_TASK：6 片复用快照（attempt=0, started_at < created_at）+ 2 片补跑（索引 2、5，attempt=1）
  FOR i IN 0..7 LOOP
    v_orig_shard_id := format('019b7f99-0020-7000-8000-00000000022%s', i);
    v_new_shard_id  := format('019b7f99-0021-7000-8000-00000000022%s', i);
    IF i IN (2, 5) THEN
      -- 真实补跑分片（琥珀色「补跑」徽标：resumed_from_execution_id 指向原失败分片，attempt=1，started_at >= created_at）
      INSERT INTO ateng_job_execution
        (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
         trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
         attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
         params_snapshot, result_summary, error_code, error_message, error_stack,
         trace_parent, target_node_id, parent_execution_id, root_execution_id,
         created_at, updated_at, execution_kind, output_json, shard_index, shard_total,
         shard_dedup_key, resumed_from_execution_id, workflow_node_id)
      VALUES
        (v_new_shard_id, 'default', def_shard_recon, 'daily-ledger-reconcile', 'etl', 'daily-ledger-reconcile',
         'RERUN', 'sre-alice', 'SUCCEEDED', v_now - 13900, v_now - 13840 + i * 20, v_now - 12600 + i * 40,
         1, 2, 0, CASE WHEN i = 2 THEN 'worker-etl-2' ELSE 'worker-etl-1' END, 0, NULL,
         format('{"batchId":"BATCH-20261231","shardIndex":%s,"region":"%s","rangeStart":%s,"rangeEnd":%s}', i, v_regions[i + 1], i * 100000 + 1, (i + 1) * 100000),
         format('retried region=%s, records=%s, ok', v_regions[i + 1], 100 + i * 10), NULL, NULL, NULL,
         '00-3c8e7a1044b29f61a1e0c9d3f4a5b6c7-abcdef1234567890-01', NULL, exec_shard_resumed_parent, exec_shard_fail_parent,
         v_now - 13900, v_now - 12600 + i * 40, 'SHARD_TASK',
         format('{"batchId":"BATCH-20261231","shardIndex":%s,"region":"%s","processedRecords":%s,"matchedAmount":%s.50,"worker":"%s","retried":true}', i, v_regions[i + 1], 100 + i * 10, 124000 + i * 18500, CASE WHEN i = 2 THEN 'worker-etl-2' ELSE 'worker-etl-1' END),
         i, 8, md5(exec_shard_resumed_parent || ':' || i), v_orig_shard_id, NULL);
    ELSE
      -- 零重算复用快照（紫色「复用快照」徽标：attempt=0, started_at 保留原分片时间戳 < created_at）
      INSERT INTO ateng_job_execution
        (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
         trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
         attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
         params_snapshot, result_summary, error_code, error_message, error_stack,
         trace_parent, target_node_id, parent_execution_id, root_execution_id,
         created_at, updated_at, execution_kind, output_json, shard_index, shard_total,
         shard_dedup_key, resumed_from_execution_id, workflow_node_id)
      VALUES
        (v_new_shard_id, 'default', def_shard_recon, 'daily-ledger-reconcile', 'etl', 'daily-ledger-reconcile',
         'RERUN', 'sre-alice', 'SUCCEEDED', v_now - 13920, v_now - 25400 + i * 80, v_now - 23800 + i * 160,
         0, 2, 0, CASE WHEN i % 2 = 0 THEN 'worker-etl-1' ELSE 'worker-etl-2' END, 0, NULL,
         format('{"batchId":"BATCH-20261231","shardIndex":%s,"region":"%s","rangeStart":%s,"rangeEnd":%s}', i, v_regions[i + 1], i * 100000 + 1, (i + 1) * 100000),
         format('reused snapshot region=%s, records=%s', v_regions[i + 1], 100 + i * 10), NULL, NULL, NULL,
         '00-3c8e7a1044b29f61a1e0c9d3f4a5b6c7-abcdef1234567890-01', NULL, exec_shard_resumed_parent, exec_shard_fail_parent,
         v_now - 13920, v_now - 13920, 'SHARD_TASK',
         format('{"batchId":"BATCH-20261231","shardIndex":%s,"region":"%s","processedRecords":%s,"matchedAmount":%s.50,"worker":"%s"}', i, v_regions[i + 1], 100 + i * 10, 124000 + i * 18500, CASE WHEN i % 2 = 0 THEN 'worker-etl-1' ELSE 'worker-etl-2' END),
         i, 8, md5(exec_shard_resumed_parent || ':' || i), v_orig_shard_id, NULL);
    END IF;
  END LOOP;

  -- 续跑父实例下 SHARD_REDUCE 子执行
  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind, output_json, shard_index, shard_total,
     shard_dedup_key, resumed_from_execution_id, workflow_node_id)
  VALUES
    ('019b7f99-0021-7000-8000-000000000230', 'default', def_shard_recon, 'daily-ledger-reconcile', 'etl', 'daily-ledger-reconcile',
     'RERUN', 'sre-alice', 'SUCCEEDED', v_now - 12200, v_now - 12150, v_now - 11420,
     1, 2, 0, 'worker-etl-1', 0, NULL,
     '{"batchId":"BATCH-20261231","shardCount":8}',
     'streaming reduced 8 shards in 1 page (730ms)', NULL, NULL, NULL,
     '00-3c8e7a1044b29f61a1e0c9d3f4a5b6c7-abcdef1234567890-01', NULL, exec_shard_resumed_parent, exec_shard_fail_parent,
     v_now - 12200, v_now - 11420, 'SHARD_REDUCE',
     '{"batchId":"BATCH-20261231","shardCount":8,"reusedShards":6,"retriedShards":2,"totalRecords":1080,"grandTotalCny":1510004.00,"workers":["worker-etl-1","worker-etl-2"]}',
     NULL, 8, NULL, NULL, NULL);

  -- 补跑分片 #2 与 SHARD_REDUCE 日志
  INSERT INTO ateng_job_execution_log (execution_id, attempt, seq, tenant_id, level, logged_at, message)
  VALUES
    ('019b7f99-0021-7000-8000-000000000222', 1, 1, 'default', 'SYSTEM', v_now - 13800, 'Worker worker-etl-2 (HTTP_PULL) 认领补跑分片索引 2/8，签发租约 (attempt=#1, lease=30s)'),
    ('019b7f99-0021-7000-8000-000000000222', 1, 2, 'default', 'INFO',   v_now - 13500, '补跑分片处理成功: batchId=BATCH-20261231, shardIndex=2/8, region=EU-WEST, processedRecords=120, matchedAmount=161000.50 CNY'),
    ('019b7f99-0021-7000-8000-000000000222', 1, 3, 'default', 'SYSTEM', v_now - 12520, '补跑分片回传 output_json 收口 SUCCEEDED'),
    ('019b7f99-0021-7000-8000-000000000230', 1, 1, 'default', 'INFO',   v_now - 12100, 'SHARD_REDUCE 游标分页流式拉取全 8 片输出 (pageSize=200, batchId=BATCH-20261231)'),
    ('019b7f99-0021-7000-8000-000000000230', 1, 2, 'default', 'INFO',   v_now - 11450, '流式 Reduce 汇总完成: batchId=BATCH-20261231, reusedShards=6, retriedShards=2, totalRecords=1080, grandTotalCny=1510004.00');

  -- =========================================================================
  -- 7. 置顶精选常规与 M2 执行样本（广播父子 / HttpJob / 双 Attempt SSE 日志 / 6 态齐全）
  -- =========================================================================

  -- (A) BROADCAST_PARENT 部分失败（4 节点扇出：3 SUCCEEDED + 1 TARGET_NODE_OFFLINE）
  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind)
  VALUES
    (exec_bc_fail_parent, 'default', def_ord_bc, 'orders-cache-broadcast', 'orders', 'orders-cache-broadcast',
     'SCHEDULED', 'scheduler', 'FAILED', v_now - 35000, v_now - 34950, v_now - 32100,
     1, 1, 0, NULL, 0, 'BC-CACHE-20261231-1150',
     '{"cacheRegion":"sku-price","forceReload":true}',
     'total=4, succeeded=3, failed=1, cancelled=0',
     'BROADCAST_PARTIAL_FAILED', '1 个目标节点执行失败（order-svc-pod-3 离线：TARGET_NODE_OFFLINE）', NULL,
     '00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01', NULL, NULL, exec_bc_fail_parent,
     v_now - 35000, v_now - 32100, 'BROADCAST_PARENT');

  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind)
  VALUES
    ('019b7f99-0001-7000-8000-000000000111', 'default', def_ord_bc, 'orders-cache-broadcast', 'orders', 'orders-cache-broadcast',
     'SCHEDULED', 'scheduler', 'SUCCEEDED', v_now - 34920, v_now - 34880, v_now - 34210,
     1, 1, 0, 'order-svc-pod-1', 0, NULL,
     '{"cacheRegion":"sku-price","forceReload":true}', 'refreshed 14,820 SKU prices @ order-svc-pod-1 (670ms)', NULL, NULL, NULL,
     '00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01', 'order-svc-pod-1', exec_bc_fail_parent, exec_bc_fail_parent,
     v_now - 14 * v_min, v_now - 34210, 'BROADCAST_CHILD'),
    ('019b7f99-0001-7000-8000-000000000112', 'default', def_ord_bc, 'orders-cache-broadcast', 'orders', 'orders-cache-broadcast',
     'SCHEDULED', 'scheduler', 'SUCCEEDED', v_now - 34920, v_now - 34860, v_now - 34040,
     1, 1, 0, 'worker-orders-remote-1', 0, NULL,
     '{"cacheRegion":"sku-price","forceReload":true}', 'refreshed 14,820 SKU prices @ worker-orders-remote-1 (820ms)', NULL, NULL, NULL,
     '00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01', 'worker-orders-remote-1', exec_bc_fail_parent, exec_bc_fail_parent,
     v_now - 14 * v_min + 100, v_now - 34040, 'BROADCAST_CHILD'),
    ('019b7f99-0001-7000-8000-000000000113', 'default', def_ord_bc, 'orders-cache-broadcast', 'orders', 'orders-cache-broadcast',
     'SCHEDULED', 'scheduler', 'SUCCEEDED', v_now - 34920, v_now - 34850, v_now - 33990,
     1, 1, 0, 'worker-billing-remote-1', 0, NULL,
     '{"cacheRegion":"sku-price","forceReload":true}', 'refreshed 14,820 SKU prices @ worker-billing-remote-1 (860ms)', NULL, NULL, NULL,
     '00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01', 'worker-billing-remote-1', exec_bc_fail_parent, exec_bc_fail_parent,
     v_now - 14 * v_min + 200, v_now - 33990, 'BROADCAST_CHILD'),
    ('019b7f99-0001-7000-8000-000000000114', 'default', def_ord_bc, 'orders-cache-broadcast', 'orders', 'orders-cache-broadcast',
     'SCHEDULED', 'scheduler', 'FAILED', v_now - 34920, NULL, v_now - 32120,
     1, 1, 0, NULL, 0, NULL,
     '{"cacheRegion":"sku-price","forceReload":true}', NULL, 'TARGET_NODE_OFFLINE',
     '目标节点 order-svc-pod-3 已优雅停机下线（OFFLINE），禁止跨节点漂移并自动收口', NULL,
     '00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01', 'order-svc-pod-3', exec_bc_fail_parent, exec_bc_fail_parent,
     v_now - 14 * v_min + 300, v_now - 32120, 'BROADCAST_CHILD');

  -- (B) 全成功广播父实例（3/3）
  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind)
  VALUES
    (exec_bc_ok_parent, 'default', def_bill_bc, 'billing-rate-broadcast', 'billing', 'billing-rate-broadcast',
     'SCHEDULED', 'scheduler', 'SUCCEEDED', v_now - 52000, v_now - 51960, v_now - 51120,
     1, 1, 0, NULL, 0, 'BC-RATE-20261231-1130',
     '{"scope":"fx-rates"}', 'total=3, succeeded=3, failed=0, cancelled=0', NULL, NULL, NULL,
     NULL, NULL, NULL, exec_bc_ok_parent,
     v_now - 52000, v_now - 51120, 'BROADCAST_PARENT');

  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind)
  VALUES
    ('019b7f99-0002-7000-8000-000000000211', 'default', def_bill_bc, 'billing-rate-broadcast', 'billing', 'billing-rate-broadcast',
     'SCHEDULED', 'scheduler', 'SUCCEEDED', v_now - 51940, v_now - 51900, v_now - 51300,
     1, 1, 0, 'worker-billing-remote-1', 0, NULL, '{"scope":"fx-rates"}', 'reloaded 28 FX channels', NULL, NULL, NULL,
     NULL, 'worker-billing-remote-1', exec_bc_ok_parent, exec_bc_ok_parent, v_now - 15 * v_min, v_now - 51300, 'BROADCAST_CHILD'),
    ('019b7f99-0002-7000-8000-000000000212', 'default', def_bill_bc, 'billing-rate-broadcast', 'billing', 'billing-rate-broadcast',
     'SCHEDULED', 'scheduler', 'SUCCEEDED', v_now - 51940, v_now - 51890, v_now - 51210,
     1, 1, 0, 'worker-orders-remote-1', 0, NULL, '{"scope":"fx-rates"}', 'reloaded 28 FX channels', NULL, NULL, NULL,
     NULL, 'worker-orders-remote-1', exec_bc_ok_parent, exec_bc_ok_parent, v_now - 15 * v_min + 100, v_now - 51210, 'BROADCAST_CHILD'),
    ('019b7f99-0002-7000-8000-000000000213', 'default', def_bill_bc, 'billing-rate-broadcast', 'billing', 'billing-rate-broadcast',
     'SCHEDULED', 'scheduler', 'SUCCEEDED', v_now - 51940, v_now - 51880, v_now - 51140,
     1, 1, 0, 'order-svc-pod-1', 0, NULL, '{"scope":"fx-rates"}', 'reloaded 28 FX channels', NULL, NULL, NULL,
     NULL, 'order-svc-pod-1', exec_bc_ok_parent, exec_bc_ok_parent, v_now - 15 * v_min + 200, v_now - 51140, 'BROADCAST_CHILD');

  -- (C) 零代码 HttpJob 成功实例（带脱敏日志 + JSONPath 断言通过）
  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind)
  VALUES
    (exec_http_ok, 'default', def_http_erp, 'erp-daily-report-http', 'http-egress', 'ateng.http',
     'SCHEDULED', 'scheduler', 'SUCCEEDED', v_now - 70000, v_now - 69960, v_now - 69772,
     1, 2, 0, 'http-egress-hub-1', 0, 'ERP-RPT-20261231',
     v_http_erp_params, 'HTTP 200 (188ms, 4 项 JSONPath 断言全部通过)', NULL, NULL, NULL,
     '00-8a1c4d90e3f21b77c1093a4d5e6f7081-11aa22bb33cc44dd-01', NULL, NULL, NULL,
     v_now - 70000, v_now - 69772, 'STANDARD');

  INSERT INTO ateng_job_execution_log (execution_id, attempt, seq, tenant_id, level, logged_at, message)
  VALUES
    (exec_http_ok, 1, 1, 'default', 'SYSTEM', v_now - 69960, 'Worker http-egress-hub-1 认领任务并签发租约 (attempt=#1, lease=30s)'),
    (exec_http_ok, 1, 2, 'default', 'INFO',   v_now - 69952, 'HttpJob 防 SSRF DNS 校验通过: host=erp-api.svc.cluster.local -> 10.20.4.18 (命中白名单 *.svc.cluster.local)'),
    (exec_http_ok, 1, 3, 'default', 'INFO',   v_now - 69945, 'HttpJob 发起请求: POST https://erp-api.svc.cluster.local/v2/reports/daily?region=cn-east&format=summary, headers={Authorization=***, X-Api-Key=***, X-Source=ateng-job-scheduler}'),
    (exec_http_ok, 1, 4, 'default', 'INFO',   v_now - 69788, 'HttpJob 收到响应: status=200, durationMs=157, bodyBytes=412, batchId=BATCH-20261231'),
    (exec_http_ok, 1, 5, 'default', 'INFO',   v_now - 69782, 'JSONPath 断言通过 [1/4]: $.code == 0 (actual=0)'),
    (exec_http_ok, 1, 6, 'default', 'INFO',   v_now - 69780, 'JSONPath 断言通过 [2/4]: $.status == "ok" (actual="ok")'),
    (exec_http_ok, 1, 7, 'default', 'INFO',   v_now - 69778, 'JSONPath 断言通过 [3/4]: $.items.length() >= 1 (actual=18)'),
    (exec_http_ok, 1, 8, 'default', 'INFO',   v_now - 69776, 'JSONPath 断言通过 [4/4]: $.traceId notNull (actual="tr-9831a7")'),
    (exec_http_ok, 1, 9, 'default', 'SYSTEM', v_now - 69772, '进入不可变终态 SUCCEEDED，同事务删除热表并归档冷表');

  -- (D) 双 Attempt 19 行彩色分级日志对账样本（供 execution-sse-logs.png）
  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind, output_json)
  VALUES
    (exec_sse_billing, 'default', def_billing, 'billing-daily-settlement', 'billing', 'billing-daily-settlement',
     'SCHEDULED', 'scheduler', 'SUCCEEDED', v_now - 95000, v_now - 94950, v_now - 82620,
     2, 3, 0, 'worker-billing-remote-1', 0, 'SETTLE-20261231-CN',
     '{"channel":"UNIONPAY","limitFen":100,"bizDate":"2026-12-30","batchId":"BATCH-20261231"}',
     'total=12480, matched=12479, adjusted=1, cost=1842ms', NULL, NULL, NULL,
     '00-9f3c81e24b117700a2b4c6d8e0f12345-77bb88cc99dd00ee-01', NULL, NULL, NULL,
     v_now - 95000, v_now - 82620, 'STANDARD',
     '{"batchId":"BATCH-20261231","channel":"UNIONPAY","total":12480,"matched":12479,"adjusted":1}');

  INSERT INTO ateng_job_execution_log (execution_id, attempt, seq, tenant_id, level, logged_at, message)
  VALUES
    (exec_sse_billing, 1, 1,  'default', 'SYSTEM', v_now - 94950, 'Worker worker-billing-remote-1 (HTTP_PULL) 抢占成功，签发租约 (attempt=#1, lease=30s)'),
    (exec_sse_billing, 1, 2,  'default', 'INFO',   v_now - 94830, '初始化日终清分任务: date=2026-12-30, channel=UNIONPAY, limitFen=100, batchId=BATCH-20261231'),
    (exec_sse_billing, 1, 3,  'default', 'INFO',   v_now - 94610, '拉取账单 unionpay_20261230.dat: 12,480 笔，总额 18,426,950.40 CNY'),
    (exec_sse_billing, 1, 4,  'default', 'INFO',   v_now - 94270, '分批核对 [1/4] 完成: 已核验 3,120 笔，差异 0 笔，耗时 340ms'),
    (exec_sse_billing, 1, 5,  'default', 'WARN',   v_now - 93000, '通道 CH-UNIONPAY 响应时延升至 1,270ms (基线 800ms)，等待批次 [2/4]'),
    (exec_sse_billing, 1, 6,  'default', 'WARN',   v_now - 91530, '批次 [2/4] 首次读取超时，触发 HTTP 客户端重连 (retry=1/1)'),
    (exec_sse_billing, 1, 7,  'default', 'ERROR',  v_now - 89770, '清分接口超时: SocketTimeoutException: Read timed out (/v2/batch/2?batchId=BATCH-20261231&channel=UNIONPAY)'),
    (exec_sse_billing, 1, 8,  'default', 'SYSTEM', v_now - 89740, 'Attempt #1 失败，按指数退避重排至 PENDING (backoff=5,240ms -> #2)'),
    (exec_sse_billing, 2, 1,  'default', 'SYSTEM', v_now - 84450, 'Worker worker-billing-remote-1 (HTTP_PULL) 重新认领任务并签发租约 (attempt=#2)'),
    (exec_sse_billing, 2, 2,  'default', 'INFO',   v_now - 84340, '命中幂等断点 checkpoint=batch-1，自动跳过已核验的 3,120 笔交易'),
    (exec_sse_billing, 2, 3,  'default', 'INFO',   v_now - 84060, '开始核对批次 [2/4] (3,121~6,240)，启用虚拟线程并发校验 (slots=8)'),
    (exec_sse_billing, 2, 4,  'default', 'INFO',   v_now - 83710, '分批核对 [2/4] 完成: 3,120 笔账实一致，差异 0 笔，耗时 350ms'),
    (exec_sse_billing, 2, 5,  'default', 'INFO',   v_now - 83360, '分批核对 [3/4] 完成: 3,120 笔账实一致，差异 0 笔，耗时 348ms'),
    (exec_sse_billing, 2, 6,  'default', 'WARN',   v_now - 83070, '商户 MCH-90421 汇率尾差 +0.01 CNY (<= 1.00)，已自动记入调账科目'),
    (exec_sse_billing, 2, 7,  'default', 'INFO',   v_now - 82830, '分批核对 [4/4] 完成: 3,120 笔完成 (精准 3,119，自动调账 1)，240ms'),
    (exec_sse_billing, 2, 8,  'default', 'INFO',   v_now - 82740, '总账平账校验通过: 18,426,950.40 CNY, checksum=sha256:9f3c81e2, batchId=BATCH-20261231'),
    (exec_sse_billing, 2, 9,  'default', 'INFO',   v_now - 82670, '已生成日终清分报表并投递财务总账系统 (batchNo=FIN-20261231-001)'),
    (exec_sse_billing, 2, 10, 'default', 'INFO',   v_now - 82640, '指标上报完成: total=12480, matched=12479, adjusted=1, cost=1842ms'),
    (exec_sse_billing, 2, 11, 'default', 'SYSTEM', v_now - 82620, '进入不可变终态 SUCCEEDED，同事务删除热表并归档冷表 (失败计数清零)');

  -- (E) RUNNING / PENDING(ONE_SHOT) / FAILED(#3) / CANCELLED / RERUN / DISCARDED + 热表同步
  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind)
  VALUES
    ('019b7f99-0005-7000-8000-000000000501', 'default', def_bi_etl, 'report-bi-etl-hourly', 'http-egress', 'report-bi-etl-hourly',
     'SCHEDULED', 'scheduler', 'RUNNING', v_now - 110000, v_now - 109950, NULL,
     1, 1, 0, 'http-egress-hub-1', 0, 'ETL-20261231-11', '{"windowHours":1}', NULL, NULL, NULL, NULL,
     NULL, NULL, NULL, NULL, v_now - 110000, v_now - 109950, 'STANDARD'),

    ('019b7f99-0006-7000-8000-000000000601', 'default', def_inv, 'inventory-stock-reconcile', 'orders', 'inventory-stock-reconcile',
     'SCHEDULED', 'scheduler', 'RUNNING', v_now - 125000, v_now - 124900, NULL,
     1, 2, 0, 'worker-orders-remote-1', 0, 'INV-20261231-3310', '{"warehouse":"ALL"}', NULL, NULL, NULL, NULL,
     NULL, NULL, NULL, NULL, v_now - 125000, v_now - 124900, 'STANDARD'),

    ('019b7f99-0007-7000-8000-000000000701', 'default', def_order_to, 'order-timeout-close', 'orders', 'order-timeout-close',
     'ONE_SHOT', 'order-service', 'PENDING', v_now + 18 * v_min, NULL, NULL,
     1, 1, 0, NULL, 0, 'ORD-20261231-88042', '{"orderId":"ORD-20261231-88042","reason":"TIMEOUT_UNPAID","notifyCustomer":true}', NULL, NULL, NULL, NULL,
     NULL, NULL, NULL, NULL, v_now - 140000, v_now - 140000, 'STANDARD'),

    ('019b7f99-0008-7000-8000-000000000801', 'default', def_webhook, 'notify-webhook-retry', 'http-egress', 'notify-webhook-retry',
     'SCHEDULED', 'scheduler', 'FAILED', v_now - 160000, v_now - 159900, v_now - 154880,
     3, 3, 0, 'http-egress-hub-1', 0, 'WH-20261231-0092', '{"maxBatch":50}', NULL, 'HTTP_502',
     '外部商户回调持续返回 502 Bad Gateway（已耗尽 3 次重试）', NULL,
     NULL, NULL, NULL, NULL, v_now - 160000, v_now - 154880, 'STANDARD'),

    ('019b7f99-0009-7000-8000-000000000901', 'default', def_order_to, 'order-timeout-close', 'orders', 'order-timeout-close',
     'ONE_SHOT', 'order-service', 'CANCELLED', v_now - 175000, NULL, v_now - 170000,
     1, 1, 0, NULL, 1, 'ORD-20261231-88039', '{"orderId":"ORD-20261231-88039"}', NULL, 'CANCELLED',
     '用户提前完成支付，同事务 cancelByBizKey 撤销延迟关单', NULL,
     NULL, NULL, NULL, NULL, v_now - 175000, v_now - 170000, 'STANDARD'),

    ('019b7f99-0010-7000-8000-000000001001', 'default', def_invoice, 'invoice-tax-sync', 'billing', 'invoice-tax-sync',
     'RERUN', 'sre-alice', 'SUCCEEDED', v_now - 190000, v_now - 189950, v_now - 189524,
     1, 2, 0, 'worker-billing-remote-1', 0, 'TAX-20261231-5190', '{"batchSize":100}', 'synced=42 invoices', NULL, NULL, NULL,
     NULL, NULL, NULL, NULL, v_now - 190000, v_now - 189524, 'STANDARD'),

    ('019b7f99-0011-7000-8000-000000001101', 'default', def_risk, 'risk-trade-audit', 'billing', 'risk-trade-audit',
     'SCHEDULED', 'scheduler', 'DISCARDED', v_now - 205000, NULL, v_now - 205000,
     1, 2, 0, NULL, 0, NULL, NULL, NULL, 'OVERLAP_SKIPPED', '前序执行仍在运行中，按 OverlappingPolicy=SKIP 跳过本次触发', NULL,
     NULL, NULL, NULL, NULL, v_now - 205000, v_now - 205000, 'STANDARD');

  -- 活跃热表（含 V003 parent_execution_id / execution_kind）
  INSERT INTO ateng_job_execution_active
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     status, scheduled_at, attempt, lease_owner, lease_until, cancel_requested,
     biz_key, active_biz_key_hash, target_node_id, version, created_at, parent_execution_id, execution_kind)
  VALUES
    ('019b7f99-0005-7000-8000-000000000501', 'default', def_bi_etl, 'report-bi-etl-hourly', 'http-egress', 'report-bi-etl-hourly',
     'RUNNING', v_now - 110000, 1, 'http-egress-hub-1', v_now + 600000, 0,
     'ETL-20261231-11', md5('default:report-bi-etl-hourly:ETL-20261231-11'), NULL, 1, v_now - 110000, NULL, 'STANDARD'),
    ('019b7f99-0006-7000-8000-000000000601', 'default', def_inv, 'inventory-stock-reconcile', 'orders', 'inventory-stock-reconcile',
     'RUNNING', v_now - 125000, 1, 'worker-orders-remote-1', v_now + 600000, 0,
     'INV-20261231-3310', md5('default:inventory-stock-reconcile:INV-20261231-3310'), NULL, 1, v_now - 125000, NULL, 'STANDARD'),
    ('019b7f99-0007-7000-8000-000000000701', 'default', def_order_to, 'order-timeout-close', 'orders', 'order-timeout-close',
     'PENDING', v_now + 18 * v_min, 1, NULL, NULL, 0,
     'ORD-20261231-88042', md5('default:order-timeout-close:ORD-20261231-88042'), NULL, 1, v_now - 140000, NULL, 'STANDARD');

  FOR i IN 1..8 LOOP
    v_id := format('019b7f80-0001-7000-8000-%012s', lpad(i::TEXT, 12, '0'));
    INSERT INTO ateng_job_execution
      (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
       trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
       attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
       params_snapshot, result_summary, error_code, error_message, error_stack,
       trace_parent, target_node_id, parent_execution_id, root_execution_id,
       created_at, updated_at, execution_kind)
    VALUES
      (v_id, 'default', def_order_to, 'order-timeout-close', 'orders', 'order-timeout-close',
       'ONE_SHOT', 'order-service', 'PENDING', v_now + (15 + i * 2) * v_min, NULL, NULL,
       1, 1, 0, NULL, 0, format('ORD-20261231-89%03s', i),
       format('{"orderId":"ORD-20261231-89%03s","reason":"TIMEOUT_UNPAID"}', i), NULL, NULL, NULL, NULL,
       NULL, NULL, NULL, NULL, v_now - (20 + i) * v_min, v_now - (20 + i) * v_min, 'STANDARD');
    INSERT INTO ateng_job_execution_active
      (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
       status, scheduled_at, attempt, lease_owner, lease_until, cancel_requested,
       biz_key, active_biz_key_hash, target_node_id, version, created_at, parent_execution_id, execution_kind)
    VALUES
      (v_id, 'default', def_order_to, 'order-timeout-close', 'orders', 'order-timeout-close',
       'PENDING', v_now + (15 + i * 2) * v_min, 1, NULL, NULL, 0,
       format('ORD-20261231-89%03s', i), md5(format('default:order-timeout-close:ORD-20261231-89%03s', i)),
       NULL, 1, v_now - (20 + i) * v_min, NULL, 'STANDARD');
  END LOOP;

  -- tenant-alpha 活跃热表（3 RUNNING + 6 PENDING）
  FOR i IN 1..3 LOOP
    v_id := format('019b7a90-0001-7000-8000-%012s', lpad(i::TEXT, 12, '0'));
    INSERT INTO ateng_job_execution
      (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
       trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
       attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
       params_snapshot, result_summary, error_code, error_message, error_stack,
       trace_parent, target_node_id, parent_execution_id, root_execution_id,
       created_at, updated_at, execution_kind)
    VALUES
      (v_id, 'tenant-alpha', '019b7a10-0001-7000-8000-000000000001', 'alpha-orders-sync', 'orders', 'orders-sync',
       'SCHEDULED', 'scheduler', 'RUNNING', v_now - i * 30000, v_now - i * 29000, NULL,
       1, 2, 0, 'worker-orders-remote-1', 0, NULL, NULL, NULL, NULL, NULL, NULL,
       NULL, NULL, NULL, NULL, v_now - i * 30000, v_now - i * 29000, 'STANDARD');
    INSERT INTO ateng_job_execution_active
      (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
       status, scheduled_at, attempt, lease_owner, lease_until, cancel_requested,
       biz_key, active_biz_key_hash, target_node_id, version, created_at, parent_execution_id, execution_kind)
    VALUES
      (v_id, 'tenant-alpha', '019b7a10-0001-7000-8000-000000000001', 'alpha-orders-sync', 'orders', 'orders-sync',
       'RUNNING', v_now - i * 30000, 1, 'worker-orders-remote-1', v_now + 600000, 0,
       NULL, NULL, NULL, 1, v_now - i * 30000, NULL, 'STANDARD');
  END LOOP;

  FOR i IN 1..6 LOOP
    v_id := format('019b7a90-0002-7000-8000-%012s', lpad(i::TEXT, 12, '0'));
    INSERT INTO ateng_job_execution
      (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
       trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
       attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
       params_snapshot, result_summary, error_code, error_message, error_stack,
       trace_parent, target_node_id, parent_execution_id, root_execution_id,
       created_at, updated_at, execution_kind)
    VALUES
      (v_id, 'tenant-alpha', '019b7a10-0005-7000-8000-000000000005', 'alpha-order-timeout', 'orders', 'order-timeout-close',
       'ONE_SHOT', 'order-service', 'PENDING', v_now + (10 + i * 3) * v_min, NULL, NULL,
       1, 1, 0, NULL, 0, format('ALP-ORD-20261231-%03s', i), NULL, NULL, NULL, NULL, NULL,
       NULL, NULL, NULL, NULL, v_now - i * v_min, v_now - i * v_min, 'STANDARD');
    INSERT INTO ateng_job_execution_active
      (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
       status, scheduled_at, attempt, lease_owner, lease_until, cancel_requested,
       biz_key, active_biz_key_hash, target_node_id, version, created_at, parent_execution_id, execution_kind)
    VALUES
      (v_id, 'tenant-alpha', '019b7a10-0005-7000-8000-000000000005', 'alpha-order-timeout', 'orders', 'order-timeout-close',
       'PENDING', v_now + (10 + i * 3) * v_min, 1, NULL, NULL, 0,
       format('ALP-ORD-20261231-%03s', i), md5(format('tenant-alpha:alpha-order-timeout:ALP-ORD-20261231-%03s', i)),
       NULL, 1, v_now - i * v_min, NULL, 'STANDARD');
  END LOOP;

  -- =========================================================================
  -- 8. M3 轻量工作流定义、修订审计与运行实例（跨 3 组 9 节点菱形 DAG + 断点续跑 + DELAY）
  -- =========================================================================

  INSERT INTO ateng_job_workflow
    (id, tenant_id, workflow_key, display_name, description, dag_json,
     trigger_type, trigger_config, default_input, overlapping_policy, misfire_policy,
     misfire_threshold_ms, failure_policy, max_concurrency, max_queue_size, running_count,
     enabled, next_fire_at, last_fire_at, consecutive_failures, alert_failure_threshold,
     alert_cooldown_ms, last_alert_at, suppressed_alert_count, calendar_key,
     source, updated_by, version, created_at, updated_at)
  VALUES
    (wf_settlement_id, 'default', 'cross-group-settlement-dag',
     '跨 3 微服务大额风控与菱形结算编排流',
     '横跨 etl / risk / settlement 三个零 DB 微服务组，结合内核 RULE_TREE + CEL 沙箱条件分支与 ALL_ACTIVE_SUCCESS 菱形汇聚，支持下游失败一键零重算断点续跑',
     v_wf_dag_json,
     'CRON', '{"cron":"0 0 2 * * *","zoneId":"Asia/Shanghai"}',
     '{"batchId":"BATCH-20261231","totalAmount":268000,"currency":"CNY","vip":true}',
     'SKIP', 'FIRE_ONCE', 60000, 'FAIL_FAST', 1, 0, 0,
     1, v_now + 6 * v_hour, v_now - 4 * v_min, 0, 2,
     300000, NULL, 0, 'cn-statutory-holidays-2026',
     'CONSOLE', 'sre-alice', 3, v_now - 7 * v_day, v_now - 2 * v_hour),

    (wf_delayed_id, 'default', 'order-delayed-reconcile-flow',
     '账单抽取、静默等待与动态切片组合流',
     '串联 TASK、30s 零线程 DELAY 节点与 DynamicSharding 切片作业，演示复杂批处理与工作流无缝组合',
     v_wf_delayed_dag,
     'CRON', '{"cron":"0 15 3 * * *","zoneId":"Asia/Shanghai"}',
     '{"batchId":"BATCH-20261231-D1"}',
     'SKIP', 'IGNORE', 60000, 'FAIL_FAST', 1, 0, 1,
     1, v_now + 7 * v_hour, v_now - 2 * v_min, 0, 2,
     300000, NULL, 0, 'cn-statutory-holidays-2026',
     'CONSOLE', 'sre-alice', 1, v_now - 5 * v_day, v_now - 1 * v_day);

  -- WorkflowRevision（3 版本变更审计链含 dagDiff）
  INSERT INTO ateng_job_workflow_revision
    (id, tenant_id, workflow_id, workflow_key, revision_no, action, rollback_from_revision,
     reason, operator, snapshot_json, diff_summary, created_at)
  VALUES
    ('019b7w01-0001-7000-8000-000000000001', 'default', wf_settlement_id, 'cross-group-settlement-dag', 1, 'CREATE', NULL,
     '初始化跨组结算基础工作流（仅含 RULE_TREE 金额门槛分支）', 'sre-alice',
     json_build_object('displayName', '跨 3 微服务大额风控与菱形结算编排流', 'triggerType', 'CRON', 'failurePolicy', 'FAIL_FAST', 'enabled', true, 'dagJson', v_wf_dag_json)::TEXT,
     '{"changes":[{"field":"triggerConfig","before":null,"after":"{\"cron\":\"0 0 2 * * *\",\"zoneId\":\"Asia/Shanghai\"}"}],"dagDiff":{"addedNodes":["extract","route_channel","small_auto_settle","risk_eval","final_report"],"addedEdges":["extract->route_channel","route_channel->risk_eval","route_channel->small_auto_settle"]}}',
     v_now - 7 * v_day),

    ('019b7w01-0002-7000-8000-000000000002', 'default', wf_settlement_id, 'cross-group-settlement-dag', 2, 'UPDATE', NULL,
     '接入 CEL 沙箱风控路由节点与深度合规复核子链路', 'sre-alice',
     json_build_object('displayName', '跨 3 微服务大额风控与菱形结算编排流', 'triggerType', 'CRON', 'failurePolicy', 'FAIL_FAST', 'enabled', true, 'dagJson', v_wf_dag_json)::TEXT,
     '{"changes":[{"field":"calendarKey","before":null,"after":"cn-statutory-holidays-2026"}],"dagDiff":{"addedNodes":["route_risk","compliance_review","fast_settle","settle_payout"],"addedEdges":["risk_eval->route_risk","route_risk->compliance_review","route_risk->fast_settle","compliance_review->settle_payout"]}}',
     v_now - 3 * v_day),

    ('019b7w01-0003-7000-8000-000000000003', 'default', wf_settlement_id, 'cross-group-settlement-dag', 3, 'UPDATE', NULL,
     '将汇聚节点 final_report 设为 ALL_ACTIVE_SUCCESS 并补充三路汇聚边', 'sre-alice',
     json_build_object('displayName', '跨 3 微服务大额风控与菱形结算编排流', 'triggerType', 'CRON', 'failurePolicy', 'FAIL_FAST', 'enabled', true, 'dagJson', v_wf_dag_json)::TEXT,
     '{"changes":[{"field":"misfirePolicy","before":"IGNORE","after":"FIRE_ONCE"}],"dagDiff":{"modifiedNodes":["final_report"],"addedEdges":["small_auto_settle->final_report","fast_settle->final_report","settle_payout->final_report"]}}',
     v_now - 2 * v_hour);

  -- 工作流节点关联的标准 WORKFLOW_NODE 执行记录 + 跨组日志
  INSERT INTO ateng_job_execution
    (id, tenant_id, definition_id, definition_key, worker_group, handler_name,
     trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
     attempt, max_retries, failover_attempts, lease_owner, cancel_requested, biz_key,
     params_snapshot, result_summary, error_code, error_message, error_stack,
     trace_parent, target_node_id, parent_execution_id, root_execution_id,
     created_at, updated_at, execution_kind, output_json, workflow_node_id)
  VALUES
    (exec_wf_f_extract, 'default', def_wf_extract, 'batch-extract', 'etl', 'batch-extract',
     'MANUAL', 'workflow:cross-group-settlement-dag', 'SUCCEEDED', v_now - 8 * v_min, v_now - 8 * v_min + 40, v_now - 8 * v_min + 620,
     1, 1, 0, 'worker-etl-1', 0, NULL,
     '{"batchId":"BATCH-20261231","totalAmount":268000,"currency":"CNY","vip":true}',
     'extracted 4 items, totalAmount=268000', NULL, NULL, NULL,
     NULL, NULL, NULL, wf_run_failed,
     v_now - 8 * v_min, v_now - 8 * v_min + 620, 'WORKFLOW_NODE',
     '{"batchId":"BATCH-20261231","totalAmount":268000,"currency":"CNY","items":[{"id":"TX-01","score":94},{"id":"TX-02","score":62}]}',
     'extract'),

    (exec_wf_f_risk, 'default', def_wf_risk, 'risk-score-eval', 'risk', 'risk-score-eval',
     'MANUAL', 'workflow:cross-group-settlement-dag', 'SUCCEEDED', v_now - 8 * v_min + 700, v_now - 8 * v_min + 750, v_now - 8 * v_min + 1290,
     1, 1, 0, 'worker-risk-1', 0, NULL,
     '{"batchId":"BATCH-20261231","totalAmount":268000,"vip":true}',
     'riskScore=86, level=HIGH', NULL, NULL, NULL,
     NULL, NULL, NULL, wf_run_failed,
     v_now - 8 * v_min + 700, v_now - 8 * v_min + 1290, 'WORKFLOW_NODE',
     '{"batchId":"BATCH-20261231","riskScore":86,"level":"HIGH"}',
     'risk_eval'),

    (exec_wf_f_comp, 'default', def_wf_comp, 'risk-compliance-review', 'risk', 'risk-compliance-review',
     'MANUAL', 'workflow:cross-group-settlement-dag', 'SUCCEEDED', v_now - 8 * v_min + 1400, v_now - 8 * v_min + 1460, v_now - 8 * v_min + 2150,
     1, 1, 0, 'worker-risk-1', 0, NULL,
     '{"batchId":"BATCH-20261231","riskScore":86,"level":"HIGH"}',
     'approved complianceTicket=CMP-20261231-904', NULL, NULL, NULL,
     NULL, NULL, NULL, wf_run_failed,
     v_now - 8 * v_min + 1400, v_now - 8 * v_min + 2150, 'WORKFLOW_NODE',
     '{"complianceTicket":"CMP-20261231-904","approved":true}',
     'compliance_review'),

    (exec_wf_f_payout, 'default', def_wf_payout, 'settlement-payout', 'settlement', 'settlement-payout',
     'MANUAL', 'workflow:cross-group-settlement-dag', 'FAILED', v_now - 8 * v_min + 2200, v_now - 8 * v_min + 2250, v_now - 8 * v_min + 3980,
     2, 1, 0, 'worker-settlement-1', 0, NULL,
     '{"batchId":"BATCH-20261231","totalAmount":268000,"channel":"COMPLIANCE_PAYOUT","riskScore":86,"complianceTicket":"CMP-20261231-904"}',
     NULL, 'PAYOUT_GATEWAY_503', '银企直连拨付通道瞬时维护返回 HTTP 503（可故障恢复后从本节点断点续跑）', NULL,
     NULL, NULL, NULL, wf_run_failed,
     v_now - 8 * v_min + 2200, v_now - 8 * v_min + 3980, 'WORKFLOW_NODE',
     NULL,
     'settle_payout'),

    (exec_wf_r_payout, 'default', def_wf_payout, 'settlement-payout', 'settlement', 'settlement-payout',
     'RERUN', 'workflow:cross-group-settlement-dag', 'SUCCEEDED', v_now - 4 * v_min + 120, v_now - 4 * v_min + 160, v_now - 4 * v_min + 910,
     1, 1, 0, 'worker-settlement-1', 0, NULL,
     '{"batchId":"BATCH-20261231","totalAmount":268000,"channel":"COMPLIANCE_PAYOUT","riskScore":86,"complianceTicket":"CMP-20261231-904"}',
     'payoutRef=PAY-20261231-88412, amount=268000 CNY', NULL, NULL, NULL,
     NULL, NULL, NULL, wf_run_resumed,
     v_now - 4 * v_min + 120, v_now - 4 * v_min + 910, 'WORKFLOW_NODE',
     '{"payoutRef":"PAY-20261231-88412","amount":268000,"settled":true}',
     'settle_payout'),

    (exec_wf_r_report, 'default', def_wf_report, 'settlement-final-report', 'settlement', 'settlement-final-report',
     'RERUN', 'workflow:cross-group-settlement-dag', 'SUCCEEDED', v_now - 4 * v_min + 960, v_now - 4 * v_min + 1000, v_now - 4 * v_min + 1480,
     1, 1, 0, 'worker-settlement-1', 0, NULL,
     '{"batchId":"BATCH-20261231","totalAmount":268000,"payoutRef":"PAY-20261231-88412"}',
     'report published for BATCH-20261231', NULL, NULL, NULL,
     NULL, NULL, NULL, wf_run_resumed,
     v_now - 4 * v_min + 960, v_now - 4 * v_min + 1480, 'WORKFLOW_NODE',
     '{"batchId":"BATCH-20261231","reportId":"RPT-20261231-FIN","payoutRef":"PAY-20261231-88412","status":"PUBLISHED"}',
     'final_report');

  -- 跨 etl / risk / settlement 工作流日志（时间置顶，保证全局日志检索首屏同屏展示 4 个工作组）
  INSERT INTO ateng_job_execution_log (execution_id, attempt, seq, tenant_id, level, logged_at, message)
  VALUES
    (exec_wf_f_extract, 1, 1, 'default', 'INFO',  v_now - 10200, 'ETL 抽取批次流水完成: batchId=BATCH-20261231, totalAmount=268000 CNY, vip=true, highScoreItems=[{"id":"TX-01","score":94}]'),
    (exec_wf_f_risk,    1, 1, 'default', 'INFO',  v_now - 9600,  '风控实时评分完成: batchId=BATCH-20261231, riskScore=86, level=HIGH, 触发 CEL 沙箱高风险合规分支'),
    (exec_wf_f_comp,    1, 1, 'default', 'WARN',  v_now - 8900,  '大额交易合规复核通过并留痕: batchId=BATCH-20261231, complianceTicket=CMP-20261231-904, reviewer=auto-aml-rule-v3'),
    (exec_wf_f_payout,  1, 1, 'default', 'ERROR', v_now - 8200,  'PAYOUT_GATEWAY_503: 银企直连拨付失败 (batchId=BATCH-20261231, complianceTicket=CMP-20261231-904, endpoint=https://bank-gw.svc.cluster.local/v1/payout?batchId=BATCH-20261231&amount=268000)'),
    (exec_wf_r_payout,  1, 1, 'default', 'INFO',  v_now - 7400,  '断点续跑资金拨付成功: batchId=BATCH-20261231, payoutRef=PAY-20261231-88412, reusedUpstream=["extract","risk_eval","compliance_review"]'),
    (exec_wf_r_report,  1, 1, 'default', 'INFO',  v_now - 6800,  '菱形汇聚终态报告已发布: batchId=BATCH-20261231, reportId=RPT-20261231-FIN, joinPolicy=ALL_ACTIVE_SUCCESS');

  -- WorkflowRun #1：首轮失败 Run（下游 settle_payout 失败，未命中互斥分支 SKIPPED）
  INSERT INTO ateng_job_workflow_run
    (id, tenant_id, workflow_id, workflow_key, trigger_source, triggered_by, status,
     failure_policy, scheduled_at, started_at, finished_at, cancel_requested,
     biz_key, active_biz_key_hash, input_json, dag_snapshot_json, resumed_from_run_id,
     result_summary, error_code, error_message, version, created_at, updated_at)
  VALUES
    (wf_run_failed, 'default', wf_settlement_id, 'cross-group-settlement-dag',
     'MANUAL', 'sre-alice', 'FAILED', 'FAIL_FAST',
     v_now - 8 * v_min, v_now - 8 * v_min + 20, v_now - 8 * v_min + 4100, 0,
     'WF-BATCH-20261231', NULL,
     '{"batchId":"BATCH-20261231","totalAmount":268000,"currency":"CNY","vip":true}',
     v_wf_dag_json, NULL,
     'nodes: 5 succeeded, 1 failed (settle_payout), 3 skipped',
     'PAYOUT_GATEWAY_503', '节点 settle_payout 执行失败：银企直连拨付通道瞬时维护返回 HTTP 503',
     4, v_now - 8 * v_min, v_now - 8 * v_min + 4100);

  INSERT INTO ateng_job_workflow_node_run
    (id, run_id, tenant_id, node_id, node_type, status, definition_key, execution_id,
     reused_from_execution_id, resume_at, output_json, error_code, error_message,
     started_at, finished_at, version, created_at, updated_at)
  VALUES
    ('019b7w31-0001-7000-8000-000000000001', wf_run_failed, 'default', 'extract', 'TASK', 'SUCCEEDED', 'batch-extract', exec_wf_f_extract,
     NULL, NULL, '{"batchId":"BATCH-20261231","totalAmount":268000,"currency":"CNY","items":[{"id":"TX-01","score":94},{"id":"TX-02","score":62}]}', NULL, NULL,
     v_now - 8 * v_min + 40, v_now - 8 * v_min + 620, 2, v_now - 8 * v_min, v_now - 8 * v_min + 620),
    ('019b7w31-0001-7000-8000-000000000002', wf_run_failed, 'default', 'route_channel', 'CONDITION', 'SUCCEEDED', NULL, NULL,
     NULL, NULL, '{"matchedBranches":["large-amount"],"selectedTargets":["risk_eval"]}', NULL, NULL,
     v_now - 8 * v_min + 630, v_now - 8 * v_min + 650, 2, v_now - 8 * v_min, v_now - 8 * v_min + 650),
    ('019b7w31-0001-7000-8000-000000000003', wf_run_failed, 'default', 'small_auto_settle', 'TASK', 'SKIPPED', 'small-auto-settle', NULL,
     NULL, NULL, NULL, NULL, NULL, NULL, v_now - 8 * v_min + 650, 2, v_now - 8 * v_min, v_now - 8 * v_min + 650),
    ('019b7w31-0001-7000-8000-000000000004', wf_run_failed, 'default', 'risk_eval', 'TASK', 'SUCCEEDED', 'risk-score-eval', exec_wf_f_risk,
     NULL, NULL, '{"batchId":"BATCH-20261231","riskScore":86,"level":"HIGH"}', NULL, NULL,
     v_now - 8 * v_min + 750, v_now - 8 * v_min + 1290, 2, v_now - 8 * v_min, v_now - 8 * v_min + 1290),
    ('019b7w31-0001-7000-8000-000000000005', wf_run_failed, 'default', 'route_risk', 'CONDITION', 'SUCCEEDED', NULL, NULL,
     NULL, NULL, '{"matchedBranches":["high-risk-cel"],"selectedTargets":["compliance_review"]}', NULL, NULL,
     v_now - 8 * v_min + 1310, v_now - 8 * v_min + 1340, 2, v_now - 8 * v_min, v_now - 8 * v_min + 1340),
    ('019b7w31-0001-7000-8000-000000000006', wf_run_failed, 'default', 'fast_settle', 'TASK', 'SKIPPED', 'fast-settle', NULL,
     NULL, NULL, NULL, NULL, NULL, NULL, v_now - 8 * v_min + 1340, 2, v_now - 8 * v_min, v_now - 8 * v_min + 1340),
    ('019b7w31-0001-7000-8000-000000000007', wf_run_failed, 'default', 'compliance_review', 'TASK', 'SUCCEEDED', 'risk-compliance-review', exec_wf_f_comp,
     NULL, NULL, '{"complianceTicket":"CMP-20261231-904","approved":true}', NULL, NULL,
     v_now - 8 * v_min + 1460, v_now - 8 * v_min + 2150, 2, v_now - 8 * v_min, v_now - 8 * v_min + 2150),
    ('019b7w31-0001-7000-8000-000000000008', wf_run_failed, 'default', 'settle_payout', 'TASK', 'FAILED', 'settlement-payout', exec_wf_f_payout,
     NULL, NULL, NULL, 'PAYOUT_GATEWAY_503', '银企直连拨付通道瞬时维护返回 HTTP 503',
     v_now - 8 * v_min + 2250, v_now - 8 * v_min + 3980, 2, v_now - 8 * v_min, v_now - 8 * v_min + 3980),
    ('019b7w31-0001-7000-8000-000000000009', wf_run_failed, 'default', 'final_report', 'TASK', 'SKIPPED', 'settlement-final-report', NULL,
     NULL, NULL, NULL, NULL, NULL, NULL, v_now - 8 * v_min + 4080, 2, v_now - 8 * v_min, v_now - 8 * v_min + 4080);

  -- WorkflowRun #2：不可变断点续跑成功 Run（上游 extract/risk_eval/compliance_review 复用快照零重算）
  INSERT INTO ateng_job_workflow_run
    (id, tenant_id, workflow_id, workflow_key, trigger_source, triggered_by, status,
     failure_policy, scheduled_at, started_at, finished_at, cancel_requested,
     biz_key, active_biz_key_hash, input_json, dag_snapshot_json, resumed_from_run_id,
     result_summary, error_code, error_message, version, created_at, updated_at)
  VALUES
    (wf_run_resumed, 'default', wf_settlement_id, 'cross-group-settlement-dag',
     'RERUN', 'sre-alice', 'SUCCEEDED', 'FAIL_FAST',
     v_now - 4 * v_min, v_now - 4 * v_min + 20, v_now - 4 * v_min + 1520, 0,
     'WF-BATCH-20261231-R1', NULL,
     '{"batchId":"BATCH-20261231","totalAmount":268000,"currency":"CNY","vip":true}',
     v_wf_dag_json, wf_run_failed,
     'nodes: 7 succeeded (3 reused snapshots), 2 skipped, diamond converged',
     NULL, NULL,
     4, v_now - 4 * v_min, v_now - 4 * v_min + 1520);

  INSERT INTO ateng_job_workflow_node_run
    (id, run_id, tenant_id, node_id, node_type, status, definition_key, execution_id,
     reused_from_execution_id, resume_at, output_json, error_code, error_message,
     started_at, finished_at, version, created_at, updated_at)
  VALUES
    ('019b7w32-0001-7000-8000-000000000001', wf_run_resumed, 'default', 'extract', 'TASK', 'SUCCEEDED', 'batch-extract', NULL,
     exec_wf_f_extract, NULL, '{"batchId":"BATCH-20261231","totalAmount":268000,"currency":"CNY","items":[{"id":"TX-01","score":94},{"id":"TX-02","score":62}]}', NULL, NULL,
     v_now - 8 * v_min + 40, v_now - 8 * v_min + 620, 1, v_now - 4 * v_min, v_now - 4 * v_min),
    ('019b7w32-0001-7000-8000-000000000002', wf_run_resumed, 'default', 'route_channel', 'CONDITION', 'SUCCEEDED', NULL, NULL,
     NULL, NULL, '{"matchedBranches":["large-amount"],"selectedTargets":["risk_eval"]}', NULL, NULL,
     v_now - 8 * v_min + 630, v_now - 8 * v_min + 650, 1, v_now - 4 * v_min, v_now - 4 * v_min),
    ('019b7w32-0001-7000-8000-000000000003', wf_run_resumed, 'default', 'small_auto_settle', 'TASK', 'SKIPPED', 'small-auto-settle', NULL,
     NULL, NULL, NULL, NULL, NULL, NULL, v_now - 4 * v_min, 1, v_now - 4 * v_min, v_now - 4 * v_min),
    ('019b7w32-0001-7000-8000-000000000004', wf_run_resumed, 'default', 'risk_eval', 'TASK', 'SUCCEEDED', 'risk-score-eval', NULL,
     exec_wf_f_risk, NULL, '{"batchId":"BATCH-20261231","riskScore":86,"level":"HIGH"}', NULL, NULL,
     v_now - 8 * v_min + 750, v_now - 8 * v_min + 1290, 1, v_now - 4 * v_min, v_now - 4 * v_min),
    ('019b7w32-0001-7000-8000-000000000005', wf_run_resumed, 'default', 'route_risk', 'CONDITION', 'SUCCEEDED', NULL, NULL,
     NULL, NULL, '{"matchedBranches":["high-risk-cel"],"selectedTargets":["compliance_review"]}', NULL, NULL,
     v_now - 8 * v_min + 1310, v_now - 8 * v_min + 1340, 1, v_now - 4 * v_min, v_now - 4 * v_min),
    ('019b7w32-0001-7000-8000-000000000006', wf_run_resumed, 'default', 'fast_settle', 'TASK', 'SKIPPED', 'fast-settle', NULL,
     NULL, NULL, NULL, NULL, NULL, NULL, v_now - 4 * v_min, 1, v_now - 4 * v_min, v_now - 4 * v_min),
    ('019b7w32-0001-7000-8000-000000000007', wf_run_resumed, 'default', 'compliance_review', 'TASK', 'SUCCEEDED', 'risk-compliance-review', NULL,
     exec_wf_f_comp, NULL, '{"complianceTicket":"CMP-20261231-904","approved":true}', NULL, NULL,
     v_now - 8 * v_min + 1460, v_now - 8 * v_min + 2150, 1, v_now - 4 * v_min, v_now - 4 * v_min),
    ('019b7w32-0001-7000-8000-000000000008', wf_run_resumed, 'default', 'settle_payout', 'TASK', 'SUCCEEDED', 'settlement-payout', exec_wf_r_payout,
     NULL, NULL, '{"payoutRef":"PAY-20261231-88412","amount":268000,"settled":true}', NULL, NULL,
     v_now - 4 * v_min + 160, v_now - 4 * v_min + 910, 2, v_now - 4 * v_min, v_now - 4 * v_min + 910),
    ('019b7w32-0001-7000-8000-000000000009', wf_run_resumed, 'default', 'final_report', 'TASK', 'SUCCEEDED', 'settlement-final-report', exec_wf_r_report,
     NULL, NULL, '{"batchId":"BATCH-20261231","reportId":"RPT-20261231-FIN","payoutRef":"PAY-20261231-88412","status":"PUBLISHED"}', NULL, NULL,
     v_now - 4 * v_min + 1000, v_now - 4 * v_min + 1480, 2, v_now - 4 * v_min, v_now - 4 * v_min + 1480);

  -- WorkflowRun #3：运行中 DELAY 挂起示例（展示 WAITING_DELAY 节点态）
  INSERT INTO ateng_job_workflow_run
    (id, tenant_id, workflow_id, workflow_key, trigger_source, triggered_by, status,
     failure_policy, scheduled_at, started_at, finished_at, cancel_requested,
     biz_key, active_biz_key_hash, input_json, dag_snapshot_json, resumed_from_run_id,
     result_summary, error_code, error_message, version, created_at, updated_at)
  VALUES
    (wf_run_delay_act, 'default', wf_delayed_id, 'order-delayed-reconcile-flow',
     'SCHEDULED', 'scheduler', 'RUNNING', 'FAIL_FAST',
     v_now - 2 * v_min, v_now - 2 * v_min + 30, NULL, 0,
     'WF-DELAY-20261231', md5('default:order-delayed-reconcile-flow:WF-DELAY-20261231'),
     '{"batchId":"BATCH-20261231-D1"}',
     v_wf_delayed_dag, NULL, NULL, NULL, NULL,
     2, v_now - 2 * v_min, v_now - 1 * v_min);

  INSERT INTO ateng_job_workflow_node_run
    (id, run_id, tenant_id, node_id, node_type, status, definition_key, execution_id,
     reused_from_execution_id, resume_at, output_json, error_code, error_message,
     started_at, finished_at, version, created_at, updated_at)
  VALUES
    ('019b7w33-0001-7000-8000-000000000001', wf_run_delay_act, 'default', 'extract_batch', 'TASK', 'SUCCEEDED', 'batch-extract', NULL,
     NULL, NULL, '{"batchId":"BATCH-20261231-D1","totalAmount":85000}', NULL, NULL,
     v_now - 2 * v_min + 40, v_now - 2 * v_min + 420, 2, v_now - 2 * v_min, v_now - 2 * v_min + 420),
    ('019b7w33-0001-7000-8000-000000000002', wf_run_delay_act, 'default', 'cool_down', 'DELAY', 'WAITING_DELAY', NULL, NULL,
     NULL, v_now + 5 * v_min, NULL, NULL, NULL,
     v_now - 2 * v_min + 430, NULL, 2, v_now - 2 * v_min, v_now - 2 * v_min + 430),
    ('019b7w33-0001-7000-8000-000000000003', wf_run_delay_act, 'default', 'shard_reconcile', 'TASK', 'PENDING', 'daily-ledger-reconcile', NULL,
     NULL, NULL, NULL, NULL, NULL, NULL, NULL, 1, v_now - 2 * v_min, v_now - 2 * v_min),
    ('019b7w33-0001-7000-8000-000000000004', wf_run_delay_act, 'default', 'publish_summary', 'TASK', 'PENDING', 'settlement-final-report', NULL,
     NULL, NULL, NULL, NULL, NULL, NULL, NULL, 1, v_now - 2 * v_min, v_now - 2 * v_min);

  -- =========================================================================
  -- 9. 独立服务端托管访问令牌仿真数据（仅在已执行 SERVER_AUTH_V001 时按需灌入）
  -- =========================================================================
  IF to_regclass('public.ateng_job_access_token') IS NOT NULL THEN
    TRUNCATE TABLE ateng_job_access_token;
    INSERT INTO ateng_job_access_token
      (id, principal_id, display_name, token_prefix, token_hash,
       permissions_json, allowed_worker_groups_json, can_manage_tokens,
       description, expires_at, revoked_at, revoked_by, last_used_at,
       created_by, created_at, updated_by, updated_at)
    VALUES
      ('019b7t00-0001-7000-8000-000000000001', 'ops-platform-bot', '平台全权运维管理员',
       'ajk_OpsAdm01', encode(sha256('ajk_OpsAdm01_DEMO_ADMIN_TOKEN_PLACEHOLDER'::bytea), 'hex'),
       '["ateng-job:read","ateng-job:definition:write","ateng-job:execution:trigger","ateng-job:execution:cancel","ateng-job:log:read","ateng-job:tenant:admin"]',
       '[]', 1, 'SRE 平台全局运维与令牌签发专用凭据（全工作组、永不过期）',
       NULL, NULL, NULL, v_now - 3 * v_min,
       'server-admin', v_now - 14 * v_day, 'server-admin', v_now - 2 * v_day),

      ('019b7t00-0002-7000-8000-000000000002', 'oncall-orders-sre', '订单与账务值班触发令牌',
       'ajk_Oncall02', encode(sha256('ajk_Oncall02_DEMO_ONCALL_TOKEN_PLACEHOLDER'::bytea), 'hex'),
       '["ateng-job:read","ateng-job:log:read","ateng-job:execution:trigger","ateng-job:execution:cancel"]',
       '["orders","billing"]', 0, '值班排障专用：仅限 orders / billing 工作组触发、重跑与取消，禁止修改定义',
       v_now + 30 * v_day, NULL, NULL, v_now - 19 * v_min,
       'server-admin', v_now - 7 * v_day, 'ops-platform-bot', v_now - 1 * v_day),

      ('019b7t00-0003-7000-8000-000000000003', 'demo-viewer', '公网只读体验访客',
       'ajk_DemoVw03', encode(sha256('ajk_DemoVw03_DEMO_READONLY_VIEWER_PLACEHOLDER'::bytea), 'hex'),
       '["ateng-job:read","ateng-job:log:read"]',
       '["demo"]', 0, '仅授予只读与日志查看权限，严格限定 demo 工作组且隐藏访问令牌菜单',
       NULL, NULL, NULL, v_now - 1 * v_min,
       'server-admin', v_now - 5 * v_day, 'server-admin', v_now - 5 * v_day),

      ('019b7t00-0004-7000-8000-000000000004', 'legacy-ci-runner', '历史 CI 构建触发令牌（已轮换）',
       'ajk_LegCi004', encode(sha256('ajk_LegCi004_DEMO_REVOKED_TOKEN_PLACEHOLDER'::bytea), 'hex'),
       '["ateng-job:read","ateng-job:execution:trigger"]',
       '["etl"]', 0, '旧版 CI 流水线迁移后已执行 0 秒吊销，保留只读审计轨迹',
       v_now + 60 * v_day, v_now - 3 * v_day, 'server-admin', v_now - 4 * v_day,
       'server-admin', v_now - 25 * v_day, 'server-admin', v_now - 3 * v_day);
  END IF;
END $$;

COMMIT;
