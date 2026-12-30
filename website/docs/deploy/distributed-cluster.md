# 跨库云原生分布式集群实战（`sample-distributed-cluster`）

> **场景痛点**：大型微服务架构中，各业务服务按限界上下文独立建库、禁止直连调度数据库，同时运维希望在一个本地可复现集群里，一条命令完整体验「多副本 `ateng-job-server` + 零 DB 微服务长轮询 + Redis 无状态实时唤醒 + Grafana Loki / MinIO 云原生日志 + 广播与零代码 `HttpJob` + 单中心宕机自动切流」全链路能力。

仓库 [`samples/sample-distributed-cluster`](https://github.com/atengk/ateng-job/tree/main/samples/sample-distributed-cluster) 提供了开箱即用的跨库云原生分布式集群编排与端到端冒烟脚本。

## 1. 集群拓扑与职责分工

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

- **双副本 `ateng-job-server`**：原位内置全部 M2 官方插件，编排默认按需激活 Redis 唤醒、Grafana Loki 3.7 日志、`/internal/worker/*` 按 `WorkerGroup` 隔离的 `HMAC_SHA256` 机器鉴权以及独立 `http-egress` 出口工作组的 `HttpJob (ateng.http)`；
- **零 DB 依赖业务微服务（`worker-orders` / `worker-billing`）**：仅引入 `ateng-job-worker-spring-boot-starter`（零 `DataSource`、零 `spring-jdbc`、零 Netty），分别持有独立工作组密钥并演示跨组安全隔离；
- **Nginx L7 反向代理**：同时对 `/logs/stream` 关闭 SSE 响应缓冲、对 `/internal/worker/` 放宽长轮询读超时至 `90s` 并启用 `proxy_next_upstream` 故障摘除切流。

## 2. 一键构建与启动命令

```bash
# 1. 构建内置控制台的 ateng-job-server 与零 DB 微服务示例 Fat Jar
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server,samples/sample-distributed-cluster -am package -DskipTests

# 2. （可选）复制环境变量模板自定义端口或占位凭据
cp samples/sample-distributed-cluster/.env.example samples/sample-distributed-cluster/.env

# 3. 拉起完整 9 容器跨库分布式集群
docker compose -f samples/sample-distributed-cluster/docker-compose.yml up -d --build
```

启动后可直接打开：
- **可视化控制台**：`http://127.0.0.1:18080/ateng-job/`（默认示例静态令牌见 `.env.example` 中的 `ATENG_JOB_SERVER_STATIC_TOKEN`）
- **MinIO 对象存储控制台**：`http://127.0.0.1:19001/`
- **Grafana Loki 就绪探针**：`http://127.0.0.1:13100/ready`

## 3. 六大端到端演练与一键冒烟脚本

运行仓库内置的一键冒烟脚本，自动贯穿全部 6 项跨库分布式场景（仅预览演练步骤可追加 `--dry-run`）：

```bash
bash samples/sample-distributed-cluster/smoke-cluster.sh --dry-run
bash samples/sample-distributed-cluster/smoke-cluster.sh
```

脚本按序执行并断言以下全链路闭环：

1. **零 DB 启动与 `HTTP_PULL` 节点登记**：核验 `worker-orders` 与 `worker-billing` 的 `/demo/status` 均返回 `hasDataSource: false`、`jobClientType: "HttpJobClient"`，且中心 `/ateng-job/api/v1/nodes` 出现 2 个 `HTTP_PULL` 远程节点与 2 个 `DIRECT_JDBC` 中心节点；
2. **`@AtengJob` 跨库自动建档与 DTO Schema 上报**：核验 `order-fulfillment`、`orders-cache-broadcast`、`billing-reconcile` 与 `billing-rate-broadcast` 均自动幂等建档；
3. **远程 `HttpJobClient` 入队与云原生日志回查**：触发 `orders` 与 `billing` 跨库执行，经 Redis Pub/Sub 跨中心实时打断长轮询完成认领，并从云原生日志后端读回 `ctx.logInfo(...)` 与 Logback MDC 桥接日志；
4. **`BROADCAST` 广播执行**：触发 `orders-cache-broadcast`，核验 `BROADCAST_PARENT` 与 `BROADCAST_CHILD` 终态及 `targetNodeId` 关联；
5. **内置零代码 `HttpJob (ateng.http)` 回调与 JSONPath 断言**：建档并触发 `ateng.http` POST 回调 `http://worker-orders:18201/demo/callback`，校验状态码与 `$.code == 0` / `$.status == "ok"` 断言通过；
6. **单中心宕机自动切流**：执行 `docker compose stop ateng-job-server-1` 停掉一台中心副本，验证 Nginx 与零 DB 微服务无感知切流至 `ateng-job-server-2` 并继续完成新任务执行，随后自动拉起恢复。

## 4. 一键切换 Loki ↔ MinIO S3 热缓冷归日志

`ateng-job-server` 内置全部云原生日志后端且在启动期自动拦截同时开启 Loki 与 S3 的冲突配置。只需互换两个开关环境变量即可在同一集群中切换至 MinIO S3 热缓冷归模式：

```bash
ATENG_JOB_LOG_LOKI_ENABLED=false ATENG_JOB_LOG_S3_ENABLED=true \
  docker compose -f samples/sample-distributed-cluster/docker-compose.yml up -d ateng-job-server-1 ateng-job-server-2
```

切换完成后触发任意任务，待执行收敛终态即可在 MinIO 控制台的 `ateng-job-logs` 存储桶中看到按 `tenants/default/{yyyy}/{MM}/{dd}/{executionId}/attempt-1.jsonl.gz` 规范压缩归档的冷日志文件，并在控制台执行详情页透明流式解压查看。

## 5. 停止与清理

```bash
docker compose -f samples/sample-distributed-cluster/docker-compose.yml down -v
```
