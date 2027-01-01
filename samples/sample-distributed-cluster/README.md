# sample-distributed-cluster（跨库云原生分布式集群一键示例）

## 场景痛点

当业务微服务采用独立数据库、禁止直连调度数据库时，团队希望在不手工拼装 Redis、Loki、S3/MinIO 等复杂中间件依赖的前提下，用一条命令本地完整体验「多副本分布式调度中心 + 零 DB 微服务跨库 HTTP 长轮询 + Redis 无状态实时唤醒 + Grafana Loki / MinIO 云原生日志 + 广播与零代码 `HttpJob` + 单中心宕机自动切流」全链路生产形态。

## 集群拓扑

```mermaid
flowchart LR
    Console["React 19 控制台 / CLI"] --> Nginx["Nginx L7 负载均衡 (:18080)"]
    Orders["worker-orders 零 DB 微服务<br/>WorkerGroup: orders (:18201)"] -->|出站 HTTP 长轮询 + HMAC| Nginx
    Billing["worker-billing 零 DB 微服务<br/>WorkerGroup: billing (:18202)"] -->|出站 HTTP 长轮询 + HMAC| Nginx
    Nginx --> S1["ateng-job-server-1<br/>(Scheduler + Console + http-egress)"]
    Nginx --> S2["ateng-job-server-2<br/>(Scheduler + Console + http-egress)"]
    S1 & S2 --> PG[("PostgreSQL 16<br/>唯一事实源")]
    S1 & S2 <-->|Pub/Sub 毫秒唤醒| Redis[("Redis 7<br/>Lettuce 无状态唤醒")]
    S1 & S2 -->|默认日志后端| Loki[("Grafana Loki 3.7<br/>Structured Metadata")]
    S1 & S2 -.->|一变量切换冷归档| MinIO[("MinIO S3 (:19000/:19001)<br/>热缓冷归 .jsonl.gz")]
    S1 & S2 -.->|HttpJob ateng.http 回调| Orders
```

## 一键构建与启动

```bash
# 1. 构建带内置控制台的 ateng-job-server Fat Jar 与零 DB 微服务 Fat Jar
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server,samples/sample-distributed-cluster -am package -DskipTests

# 2. （可选）复制 .env.example 为 .env 自定义端口或凭据；本地评估也可直接启动
cp samples/sample-distributed-cluster/.env.example samples/sample-distributed-cluster/.env

# 3. 构建中心镜像并一键拉起 9 容器云原生分布式集群
docker compose -f samples/sample-distributed-cluster/docker-compose.yml up -d --build
```

启动完成后可访问：
- **AtengJob 控制台**：`http://127.0.0.1:18080/ateng-job/`（默认启用 `ACCESS_TOKEN` 托管令牌模式，引导根令牌见 `.env` 中的 `ATENG_JOB_SERVER_STATIC_TOKEN`，默认占位 `YOUR_DEMO_CONSOLE_TOKEN_MIN_32_CHARS`）
- **MinIO 控制台**：`http://127.0.0.1:19001/`（用于观察 S3 模式归档的 `.jsonl.gz` 冷日志对象）
- **Grafana Loki API**：`http://127.0.0.1:13100/ready`
- **零 DB 业务微服务**：`http://127.0.0.1:18201/demo/status`（`orders` 组）与 `http://127.0.0.1:18202/demo/status`（`billing` 组）

## 端到端 6 大演练与预期效果

可以直接运行一键自动化冒烟脚本（预览步骤可加 `--dry-run`）：

```bash
bash samples/sample-distributed-cluster/smoke-cluster.sh --dry-run
bash samples/sample-distributed-cluster/smoke-cluster.sh
```

或按需手工分步演练：

```bash
TOKEN="YOUR_DEMO_CONSOLE_TOKEN_MIN_32_CHARS"

# 1. 验证双业务微服务彻底零 DataSource 启动，且中心节点页出现 HTTP_PULL 接入模式
curl -s http://127.0.0.1:18201/demo/status
curl -s -H "Authorization: Bearer ${TOKEN}" http://127.0.0.1:18080/ateng-job/api/v1/nodes

# 2. 经由远程 HttpJobClient 向 orders / billing 工作组入队，由跨库微服务长轮询毫秒认领
curl -s -X POST "http://127.0.0.1:18201/demo/orders/enqueue?orderNo=ORD-2026-8801&batchSize=5"
curl -s -X POST "http://127.0.0.1:18202/demo/billing/enqueue?accountDate=2026-12-30&currency=CNY"

# 3. 触发 BROADCAST 广播执行（orders-cache-broadcast），查看父子进度聚合与子执行明细
curl -s -X POST http://127.0.0.1:18201/demo/orders/broadcast

# 4. 在控制台或 API 创建并触发内置零代码 HttpJob (ateng.http) 回调 worker-orders /demo/callback
curl -s http://127.0.0.1:18201/demo/callbacks

# 5. 一键切换接缝三日志后端为 MinIO S3 热缓冷归（与 Loki 二选一）
ATENG_JOB_LOG_LOKI_ENABLED=false ATENG_JOB_LOG_S3_ENABLED=true \
  docker compose -f samples/sample-distributed-cluster/docker-compose.yml up -d ateng-job-server-1 ateng-job-server-2

# 6. 停掉单台中心节点验证 Nginx 与远程 Worker 自动切流零中断
docker compose -f samples/sample-distributed-cluster/docker-compose.yml stop ateng-job-server-1
curl -s -X POST "http://127.0.0.1:18201/demo/orders/enqueue?orderNo=ORD-HA-001&batchSize=2"
docker compose -f samples/sample-distributed-cluster/docker-compose.yml start ateng-job-server-1
```

### 预期输出形态

- `/demo/status` 返回 `hasDataSource: false`、`jobClientType: "HttpJobClient"`；
- `/ateng-job/api/v1/nodes` 返回 4 个 `ONLINE` 节点：2 台 `DIRECT_JDBC` 中心节点（`server-hub-1`、`server-hub-2`）与 2 台 `HTTP_PULL` 远程微服务（`worker-orders-1`、`worker-billing-1`）；
- `/ateng-job/api/v1/definitions` 自动包含 `order-fulfillment`（含 Draft 2020-12 JSON Schema）、`orders-cache-broadcast`（`BROADCAST`）、`billing-reconcile` 与 `billing-rate-broadcast`；
- 在控制台执行详情页可实时通过 SSE 终端看到 `ctx.logInfo(...)` 与 Logback MDC 桥接的 SLF4J 日志；切至 MinIO S3 模式后，任务终态自动归档至 `ateng-job-logs/tenants/default/{yyyy}/{MM}/{dd}/{executionId}/attempt-1.jsonl.gz`；
- 停止 `ateng-job-server-1` 后，控制台请求与 `worker-orders` / `worker-billing` 均自动切流至 `ateng-job-server-2`，新入队任务持续收敛 `SUCCEEDED`。

## 清理环境

```bash
docker compose -f samples/sample-distributed-cluster/docker-compose.yml down -v
```
