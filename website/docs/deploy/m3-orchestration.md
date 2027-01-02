# M3 编排与全局检索集群实战（`sample-m3-orchestration`）

> **场景痛点**：团队希望在一个本地一键可复现的真实多容器集群中，完整演练「`DynamicSharding` 多副本并发分片 + 失败分片不可变续跑」「跨 3 个零 DB 业务微服务的菱形条件 `WorkflowDag`（`RULE_TREE` + `CEL` 沙箱 + `ALL_ACTIVE_SUCCESS` 汇聚 + 零重算断点续跑）」以及「ClickHouse / Elasticsearch 跨执行全局全文日志检索」全链路能力，并确认业务微服务零数据库驱动、零 `cel-java` 与零重型日志 SDK 侵入。

仓库 [`samples/sample-m3-orchestration`](https://github.com/atengk/ateng-job/tree/main/samples/sample-m3-orchestration) 提供了默认 **ClickHouse 栈** 与叠加 **Elasticsearch 8.17.4 栈** 两套开箱编排及全链路自动化冒烟脚本。

---

## 1. 集群架构与跨 3 组菱形 DAG 拓扑

```mermaid
flowchart LR
    Console["React 19 M3 控制台 / API<br/>(:18180/ateng-job/)"] --> Server["ateng-job-server<br/>Scheduler · Console<br/>CEL · Redis Wakeup"]
    Etl1["worker-etl-1 (etl · :18301)<br/>零 DB 微服务"] -->|"HTTP 长轮询 + HMAC"| Server
    Etl2["worker-etl-2 (etl · :18302)<br/>零 DB 微服务"] -->|"HTTP 长轮询 + HMAC"| Server
    Risk["worker-risk (risk · :18303)<br/>零 DB 微服务"] -->|"HTTP 长轮询 + HMAC"| Server
    Settle["worker-settlement (settlement · :18304)<br/>零 DB 微服务"] -->|"HTTP 长轮询 + HMAC"| Server
    Server --> PG[("PostgreSQL 16<br/>V001 → V002 → V003 → V004")]
    Server <-->|"Pub/Sub 毫秒唤醒"| Redis[("Redis 7")]
    Server -->|"默认列存日志与检索"| CH[("ClickHouse 26.8<br/>(:18123)")]
    Server -.->|"叠加 docker-compose.es.yml 切换"| ES[("Elasticsearch 8.17<br/>(:19200)")]
```

内置编排的跨 3 个 `WorkerGroup`（`etl` / `risk` / `settlement`）菱形条件工作流 `cross-group-settlement-dag`：

- `extract`（`etl` 组）→ `route_channel`（内核零反射 `RULE_TREE`，按 `amount >= 100000` 路由大额通道或默认小额直通 `small_auto_settle`）；
- `risk_eval`（`risk` 组）→ `route_risk`（`CEL` 沙箱，按 `nodes.risk_eval.output.riskScore >= 70 && nodes.extract.output.items.exists(x, x.score >= 90)` 路由深度合规复核 `compliance_review` 或极速结算 `fast_settle`）；
- `compliance_review` → `settle_payout`（支持首轮故障注入模拟）→ 与 `small_auto_settle` / `fast_settle` 在 `final_report`（`WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS`）完成菱形汇聚收口。

<DocDiagram
  src="/images/diagrams/workflow-dag-orchestration.svg"
  alt="sample-m3-orchestration 跨 3 微服务菱形条件工作流与断点续跑架构图"
  caption="图 1：跨 etl / risk / settlement 三个零 DB 微服务的菱形条件工作流拓扑、双引擎求值与断点续跑全景"
/>

---

## 2. 一键构建与启动（ClickHouse 默认栈 ↔ Elasticsearch 叠加栈）

### 方式一：启动默认栈（PostgreSQL + Redis + ClickHouse + Server + 4 个零 DB 微服务）

```bash
# 1. 构建带最新 M3 控制台的 ateng-job-server 与零 DB 微服务示例 Fat Jar
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server,samples/sample-m3-orchestration -am package -DskipTests

# 2. （可选）复制环境变量模板按需自定义端口或凭据
cp samples/sample-m3-orchestration/.env.example samples/sample-m3-orchestration/.env

# 3. 一键拉起默认 ClickHouse 栈
docker compose -f samples/sample-m3-orchestration/docker-compose.yml up -d --build
```

### 方式二：一键切换至 Elasticsearch 8.17.4 栈（零冗余容器）

叠加 `docker-compose.es.yml` 会自动禁用 ClickHouse 服务、拉起单节点 Elasticsearch 8.17.4 并将 `ateng-job-server` 切换为 `ATENG_JOB_LOG_ES_ENABLED=true`（自动遵守四日志后端单选互斥红线）：

```bash
docker compose -f samples/sample-m3-orchestration/docker-compose.yml \
               -f samples/sample-m3-orchestration/docker-compose.es.yml up -d --build
```

启动完成后可直接访问：
- **AtengJob M3 控制台**：`http://127.0.0.1:18180/ateng-job/`（默认启用 `ACCESS_TOKEN` 模式，引导根令牌见 `.env.example` 中 `ATENG_JOB_SERVER_STATIC_TOKEN`，解锁后可在左侧「访问令牌」菜单动态签发分级凭据）
- **就绪探针插件装配回执**：`http://127.0.0.1:18180/actuator/health/readiness`
- **4 个零 DB 微服务诊断接口**：`http://127.0.0.1:18301/demo/status`（`etl-1`）、`18302`（`etl-2`）、`18303`（`risk`）、`18304`（`settlement`）

---

## 3. 五阶段端到端冒烟验证与预期形态

```bash
# 仅预览全部 5 个端到端演练阶段（零容器依赖）
bash samples/sample-m3-orchestration/smoke-orchestration.sh --dry-run

# 真实执行端到端闭环验收（自动兼容当前运行中的 ClickHouse 或 ES 栈）
bash samples/sample-m3-orchestration/smoke-orchestration.sh
```

脚本按序自动验证以下 5 项闭环，同时可在控制台同步观测画面变化：

1. **零 DB 启动与能力自动发现**：4 个业务微服务 `/demo/status` 均返回 `hasDataSource: false`、`jobClientType: "HttpJobClient"`、`workflowClientType: "HttpWorkflowClient"`；中心 `GET /ateng-job/api/v1/bootstrap` 返回 `capabilities.logSearch: true`、`capabilities.celExpression: true` 与 `capabilities.accessTokens: true`（引导根令牌），控制台左侧自动呈现「工作流编排」「日志检索」与「访问令牌」菜单；
2. **动态切片并发消费与失败分片续跑**：触发 8 片对账作业由 `worker-etl-1` 与 `worker-etl-2` 并发拉取；首轮对分片 `2, 5` 注入故障使父执行收口 `FAILED`（`succeeded=6, failed=2`），清障后调用 `POST /executions/{id}/resume-failed-shards` 派生新父实例——已成功的 6 片零重算、仅补跑 2 与 5 并自动流式 `SHARD_REDUCE` 汇总 8 片收口 `SUCCEEDED`；
3. **跨 3 组菱形条件 `WorkflowDag`（`RULE_TREE` + `CEL`）与断点续跑**：大额高风险批次依次命中 `RULE_TREE` 与 `CEL` 分支，未命中分支自动 `SKIPPED`；下游 `settle_payout` 注入首次失败后调用 `POST /workflow-runs/{runId}/resume` 派生新 `WorkflowRun`，上游已成功的 `extract`/`risk_eval`/`compliance_review` 均携带 `reusedFromExecutionId` 零重算，`final_report` 经 `ALL_ACTIVE_SUCCESS` 菱形汇聚收口 `SUCCEEDED`；
4. **跨执行全局全文日志检索**：调用 `GET /ateng-job/api/v1/logs/search?keyword=<批次号>` 一次性跨分片与跨 `etl`/`risk`/`settlement` 三个工作组命中原始执行日志，并可直接携 `executionId`/`attempt`/`seq` 钻取定位到日志终端行；
5. **四日志后端启动期互斥守卫**：在 `ateng-job-server` 中任意同时开启两个外置日志后端（如 `ATENG_JOB_LOG_CLICKHOUSE_ENABLED=true` 与 `ATENG_JOB_LOG_ES_ENABLED=true`）将直接触发启动期快速失败，杜绝隐式覆盖。

### 控制台端到端验收实拍画面

<DocShot
  src="/images/screenshots/workflow-run-resumed-light.png"
  dark-src="/images/screenshots/workflow-run-failed-dark.png"
  alt="M3 跨 3 微服务工作流运行追踪与断点续跑控制台画面"
  caption="图 2：控制台工作流运行追踪——首轮下游失败（深色）与断点续跑零重算汇聚成功（浅色）对比"
/>

<DocShot
  src="/images/screenshots/log-search-light.png"
  dark-src="/images/screenshots/log-search-dark.png"
  alt="ClickHouse / Elasticsearch 跨工作组全局全文日志检索控制台画面"
  caption="图 3：全局日志检索——按批次关键字一次性跨越 settlement / risk / etl 三个工作组命中并 <mark> 高亮，支持直达 SSE 日志上下文（亮/暗双主题）"
/>

---

## 4. 清理环境

```bash
# 清理默认 ClickHouse 栈
docker compose -f samples/sample-m3-orchestration/docker-compose.yml down -v

# 如启动过 Elasticsearch 叠加栈，按叠加清单一并清理
docker compose -f samples/sample-m3-orchestration/docker-compose.yml \
               -f samples/sample-m3-orchestration/docker-compose.es.yml down -v
```
