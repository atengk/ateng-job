# sample-m3-orchestration（M3 动态切片、跨微服务菱形工作流与全文日志检索一键示例）

## 场景痛点

团队在评估大批量分布式对账、跨微服务条件编排与企业级跨执行全文日志检索时，希望无需手写基础设施胶水代码，也无需向业务微服务引入任何数据库驱动、`cel-java` 或重型日志客户端 SDK，仅用一条 `docker compose` 命令即可在本地跑通「`DynamicSharding` 多副本并发分片 + 失败分片不可变续跑」「跨 3 个零 DB 微服务菱形条件 `WorkflowDag`（`RULE_TREE` + `CEL` 沙箱 + `ALL_ACTIVE_SUCCESS` 汇聚 + 失败断点续跑零重算）」以及「ClickHouse / Elasticsearch 跨执行全局日志检索」全链路闭环。

## 集群与工作流拓扑

```mermaid
flowchart LR
    Console["React 19 控制台 / API<br/>(:18180/ateng-job/)"] --> Server["ateng-job-server<br/>(Scheduler + Console + CEL + Redis Wakeup)"]
    Etl1["worker-etl-1 (etl · :18301)<br/>零 DB 微服务"] -->|HTTP 长轮询 + HMAC| Server
    Etl2["worker-etl-2 (etl · :18302)<br/>零 DB 微服务"] -->|HTTP 长轮询 + HMAC| Server
    Risk["worker-risk (risk · :18303)<br/>零 DB 微服务"] -->|HTTP 长轮询 + HMAC| Server
    Settle["worker-settlement (settlement · :18304)<br/>零 DB 微服务"] -->|HTTP 长轮询 + HMAC| Server
    Server --> PG[("PostgreSQL 16<br/>V001→V002→V003")]
    Server <-->|Pub/Sub 毫秒唤醒| Redis[("Redis 7")]
    Server -->|默认日志与检索| CH[("ClickHouse 26.8<br/>(:18123)")]
    Server -.->|叠加 docker-compose.es.yml 切换| ES[("Elasticsearch 8.17<br/>(:19200)")]
```

跨 3 `WorkerGroup` 菱形条件工作流（`cross-group-settlement-dag`）：

```mermaid
flowchart LR
    extract["extract (etl)<br/>batch-extract"] --> rc{"route_channel<br/>RULE_TREE"}
    rc -->|amount >= 100000| risk["risk_eval (risk)<br/>risk-score-eval"]
    rc -->|default| small["small_auto_settle (settlement)<br/>小额直通"]
    risk --> rr{"route_risk<br/>CEL 沙箱"}
    rr -->|riskScore >= 70 && exists| comp["compliance_review (risk)<br/>深度合规复核"]
    rr -->|default| fast["fast_settle (settlement)<br/>极速结算"]
    comp --> payout["settle_payout (settlement)<br/>资金拨付（可注入首轮故障）"]
    small --> report["final_report (settlement)<br/>ALL_ACTIVE_SUCCESS 菱形汇聚"]
    fast --> report
    payout --> report
```

## 一键构建与启动

```bash
# 1. 构建带最新 M3 控制台（工作流画布/分片钻取/日志检索）的 Server Fat Jar 与零 DB 微服务 Fat Jar
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server,samples/sample-m3-orchestration -am package -DskipTests

# 2. （可选）复制 .env.example 为 .env 覆盖端口或凭据；本地评估亦可直接启动
cp samples/sample-m3-orchestration/.env.example samples/sample-m3-orchestration/.env

# 3. 一键拉起默认栈（PostgreSQL + Redis + ClickHouse + ateng-job-server + 4 个零 DB 微服务）
docker compose -f samples/sample-m3-orchestration/docker-compose.yml up -d --build
```

如需改用 **Elasticsearch 8.17.4** 作为跨执行全文日志检索后端（自动禁用 ClickHouse 容器并切换 `ateng-job-server` 至 ES 日志插件，零冗余容器）：

```bash
docker compose -f samples/sample-m3-orchestration/docker-compose.yml \
               -f samples/sample-m3-orchestration/docker-compose.es.yml up -d --build
```

启动完成后可访问：
- **AtengJob M3 控制台**：`http://127.0.0.1:18180/ateng-job/`（默认启用 `ACCESS_TOKEN` 托管令牌模式，引导根令牌见 `.env` 中 `ATENG_JOB_SERVER_STATIC_TOKEN`，默认占位 `YOUR_DEMO_M3_CONSOLE_TOKEN_32_CHARS`）
- **就绪探针插件明细**：`http://127.0.0.1:18180/actuator/health/readiness`
- **零 DB 业务微服务状态**：`http://127.0.0.1:18301/demo/status`（`etl-1`）、`18302`（`etl-2`）、`18303`（`risk`）、`18304`（`settlement`）

## 端到端一键冒烟验证与预期形态

```bash
# 预览全部 5 项演练步骤
bash samples/sample-m3-orchestration/smoke-orchestration.sh --dry-run

# 执行真实端到端全链路验收
bash samples/sample-m3-orchestration/smoke-orchestration.sh
```

### 预期输出与控制台观测形态

1. **零 DB 与能力发现**：4 个业务微服务 `/demo/status` 均返回 `hasDataSource: false`、`jobClientType: "HttpJobClient"`、`workflowClientType: "HttpWorkflowClient"`；中心 `/ateng-job/api/v1/bootstrap` 下发 `capabilities.logSearch: true` 与 `capabilities.celExpression: true`，控制台左侧自动呈现「工作流编排」与「日志检索」菜单；
2. **`DynamicSharding` 分布式切片与续跑**：8 个对账分片由 `worker-etl-1` 与 `worker-etl-2` 并发认领；首轮注入分片 `2, 5` 故障后父执行收口 `FAILED`（`/shards` 显示 `succeeded=6, failed=2`）；清障触发「续跑失败分片」后派生不可变新父执行，已成功的 6 个分片零重算、仅补跑 2 与 5 并自动流式 `SHARD_REDUCE` 汇总 8 片金额收口 `SUCCEEDED`；
3. **跨 3 组菱形条件 `WorkflowDag` 与断点续跑**：大额 VIP 批次依次经 `RULE_TREE`（`amount >= 100000`）与 `CEL`（`nodes.risk_eval.output.riskScore >= 70 && nodes.extract.output.items.exists(x, x.score >= 90)`）命中高风险路径，未命中分支 `small_auto_settle` 与 `fast_settle` 自动 `SKIPPED`；下游 `settle_payout` 模拟故障失败后，触发「断点续跑」派生新 `WorkflowRun`，上游已成功的 `etl`/`risk` 节点零重算（携带 `reusedFromExecutionId`），菱形汇聚节点 `final_report`（`ALL_ACTIVE_SUCCESS`）顺利收口 `SUCCEEDED`；
4. **跨执行全局日志检索**：`GET /ateng-job/api/v1/logs/search` 按批次关键字可一次性跨分片与跨 `etl`/`risk`/`settlement` 三个微服务工作组检索命中原始日志并精确定位到 `executionId` / `attempt` / `seq`。

## 清理环境

```bash
# 清理默认 ClickHouse 栈
docker compose -f samples/sample-m3-orchestration/docker-compose.yml down -v

# 若使用过 Elasticsearch 叠加栈，按叠加清单一并清理
docker compose -f samples/sample-m3-orchestration/docker-compose.yml \
               -f samples/sample-m3-orchestration/docker-compose.es.yml down -v
```
