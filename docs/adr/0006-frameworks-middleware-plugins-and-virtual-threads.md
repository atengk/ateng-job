---
status: accepted
date: 2026-12-27
---

# ADR-0006：成熟后端框架借力白名单、M2/M3 中间件合理性裁决与 JDK 21/25 虚拟线程规范

在 [ADR-0002](./0002-backend-tech-stack-and-dependency-governance.md)（纯 Java/JDBC 框架无关内核与三层依赖隔离）和 [ADR-0003](./0003-pull-based-unified-topology-and-dual-mode-roadmap.md)（三大插件接缝）的基础上，结合一手源码、许可证与分布式调度工程复盘调研（[frameworks-and-middleware-eval.md](https://github.com/atengk/ateng-job/blob/research/frameworks-and-middleware-eval/docs/research/frameworks-and-middleware-eval.md)），我们正式裁决后端成熟框架的借力边界、M2/M3 可选中间件插件的合理定位与落地梯队，收口四大一等插件接缝契约，并固化全链路 JDK 21 / JDK 25 虚拟线程一等兼容硬守则。

### 1. 成熟后端框架分层借力裁决

- **批准引入（严格限定在适配层或独立插件层，绝不进入内核层）**：
  - **DTO JSON Schema 推导**：内核暴露零依赖 `JobSchemaGenerator` SPI；框架适配层引入 **`victools/jsonschema-generator`**（Apache-2.0，仅轻依赖 `classmate`，`jackson` 与 `jakarta-validation` 模块依赖均为 `provided`；`v4.x` 适配 Spring Boot 3.5 / Jackson 2，`v5.x` 适配 Spring Boot 4 / Jackson 3）；
  - **可观测性底座**：框架适配层软依赖 **`micrometer-core` / `micrometer-observation`**，自然桥接 Prometheus 与 OpenTelemetry；
  - **M2 跨服务传输**：独立传输插件基于 **JDK 17 原生 `java.net.http.HttpClient`**（HTTP/1.1 & HTTP/2 长轮询），零第三方网络框架依赖；
  - **测试期对拍**：仅在 `test` scope 使用 Spring `CronExpression` 对拍校验内核自研纯 Java 6 位 Cron 解析器。
- **确定内核轻薄自研**：轻量幂等 JDBC 版本迁移器（约 150~250 行，支持 `auto-migrate=false` 供 DBA 导出执行全量 DDL）、M3 零反射结构化 JSON 条件树 DSL 与数据库持久化 DAG 状态机，以及内聚于执行状态机的退避重试、硬超时与租约回收。
- **明确否决引入**：
  - `Flyway`（商业版功能墙、无达梦 DM8 / 人大金仓开源支持、嵌入时易与宿主业务 Flyway 冲突且 `13.x` 切向 Jackson 3）与 `Liquibase`（`5.0+` 已弃用 Apache-2.0 改用非 OSI 协议 `FSL-1.1-ALv2` 且强拉 Apache Commons / SnakeYAML）；
  - `gRPC` / 原生 `Netty` 作为默认 M2 传输（强拉 ~10 MB + `Guava` / Netty 宿主版本冲突 + K8s L4 长连接负载不均陷阱）；
  - `LiteFlow`（内存态无持久化断点且强绑 `Hutool` / `Commons-*` / `QLExpress` / Jackson 2）、`AviatorScript`（实测 `pom.xml` 为 LGPL 协议）、`Spring SpEL`（持续高危 RCE 注入面）；
  - `Resilience4j`（避免其方法级重试与调度持久化重试叠加形成重试乘法风暴）。
  - *(注：`cel-java` 因强拉 `Guava`/`protobuf`/`antlr4`，仅保留为未来 M3+ 极客向独立可选高级表达式插件，绝不进核心。)*

### 2. 四大一等插件接缝与 M2/M3 中间件插件裁决

始终坚守 **RDBMS 是调度状态唯一事实源** 与 **默认零重中间件启动** 铁律，任何可选中间件插件故障均不得破坏调度正确性：

1. **接缝一 — `ExecutionTransport`（执行传输）**：
   - **M1 默认**：`DirectJdbcTransport`（进程内零跳数直连 JDBC）；
   - **M2 独立插件**：`HttpPullTransport`（基于 JDK 17 原生 `HttpClient` 单向出站长轮询 + Token/HMAC 鉴权与幂等键，Worker 零入站端口）。
2. **接缝二 — `ScheduleWakeupNotifier`（无状态触发唤醒）**：
   - **M1 默认**：自适应数据库轮询（PostgreSQL 方言可额外启用可选的零中间件原生 `LISTEN/NOTIFY`，PgBouncer 事务池模式下自动降级轮询）；
   - **M2 独立插件**：**`plugin-wakeup-redis`**，采用 MIT 协议 **`Lettuce`** 客户端，**唯一职责是无状态 Pub/Sub 唤醒信号**（新任务入队/改期时发轻量广播，实现亚 10ms 唤醒并削减 90%+ 空轮询 DB 压力；Redis 故障零丢任务，自动静默回退 DB 轮询）；
   - **明确否决**：坚决不做 `Redis ZSet` 延迟主队列（双写一致死局）、坚决不做 Redis 分布式锁 / `Redlock`（在 `SKIP LOCKED` + `ExecutionLease` 下属伪需求）、坚决不引入 **`Redisson`**（巨量 Netty/RxJava3/Kryo 依赖 + PRO 商业墙）。
3. **接缝三 — `JobLogStore`（云原生海量日志存储）**：
   - **M1 默认**：纯 JDBC 裁剪日志表（配合小批量 Retention 自动清理）；
   - **M2 第一梯队官方插件**：
     - **`plugin-log-loki`**（Grafana Loki 3.0+）：借助 Structured Metadata 根治 `execution_id` 高基数流问题，使用 **JDK 17 原生 `HttpClient` + WebSocket** 零第三方 SDK、零 AGPL 传染直连 `/loki/api/v1/push` 与 `/tail` 实时日志流；
     - **`plugin-log-s3`**（S3 / MinIO 兼容对象存储）：采用“运行期短期热缓冲支撑 SSE + 终态按 `executionId` 分段冷归档”双段架构，极低成本满足海量审计留存；
   - **M2+/M3 第二梯队按需扩展**：**`plugin-log-es`**（Elasticsearch / OpenSearch，服务既有 ELK 客户全文检索）；`ClickHouse` 列为远期按需扩展。
4. **接缝四 — `ExecutionEventSink`（外围只读旁路事件总线）**：
   - **明确否决 MQ 进入调度派发主链路**：吸收 `Hatchet v1` 回归纯 Postgres 队列的一线复盘，严禁将 Kafka / RocketMQ / RabbitMQ 引入调度派发或延迟主队列（防止击穿任务取消、长任务租约心跳、防重叠与同事务入队）；
   - **唯一合理定位**：M1 提供进程内事件/SPI 回调，M2/M3 可按需提供 Kafka / RocketMQ / RabbitMQ / Webhook 独立插件，仅单向异步广播任务终态、三阶告警与审计事件，绝不回写核心调度状态。

### 3. JDK 21 / JDK 25 虚拟线程一等兼容硬守则

全内核及所有官方插件保持 **JDK 17 最低编译兼容**，同时将 **JDK 21 / JDK 25 虚拟线程** 作为一等运行环境：
1. **零 Carrier Pinning 防线**：任何包含阻塞 I/O（JDBC、HTTP、Redis 网络调用、日志刷新）的临界区严禁使用 `synchronized`，统一采用 `ReentrantLock`（确保 JDK 21 零 Pinning，同时兼容 JDK 25 JEP 491）；
2. **背压控制虚拟线程化**：Worker 并发槽位上限严格通过 `Semaphore`（或令牌桶）管控，不依赖固定平台线程池有界队列；
3. **内存友好上下文**：严禁在 `ThreadLocal` 中缓存大对象或池化重量级缓冲区（避免高并发虚拟线程下内存膨胀，并为未来平滑利用 JDK 25 `ScopedValue` 保持轻量上下文载体）；
4. **全代际 CI 验证矩阵**：自动化测试矩阵必须覆盖 **JDK 17 + JDK 21 + JDK 25**（并在 JDK 21 / 25 下开启虚拟线程模式回归并发抢占与租约心跳测试）。

## Considered Options

- **引入 Flyway / Liquibase 管理内置表迁移**：已被否决，受限于国产信创库覆盖缺失、宿主版本撕裂与 Liquibase 5 非 OSI 协议变更。
- **使用 Redis ZSet 或消息队列（Kafka / RocketMQ / RabbitMQ）承担延迟/派发主队列**：已被否决，会导致严重的状态双写割裂、任务取消失步、租约心跳与 Rebalance 冲突，大幅拉低系统一致性与可维护性。
- **默认引入 gRPC + Netty 作为 M2 跨服务传输协议**：已被否决，会向三方业务宿主引入近 10 MB 级 `grpc-netty-shaded`、`Guava` 与 `protobuf` 依赖冲突，并增加 K8s 7 层负载均衡与运维抓包门槛。

## Consequences

- **CI 自动化依赖与运行时门禁**：后续工程交付阶段必须通过 Maven Enforcer 强制拦截黑名单框架（含 `Flyway`/`Liquibase`/`LiteFlow`/`Aviator`/`Redisson`/`Resilience4j`/`Guava`/`Hutool`/`Lombok` 等），同时配置许可证扫描拦截 GPL/LGPL/FSL 传染依赖，并启用 JDK 17/21/25（含虚拟线程）矩阵测试。
- **插件模块物理隔离**：`plugin-wakeup-redis`、`plugin-log-loki`、`plugin-log-s3`、`plugin-log-es`、`transport-http` 与各类 `ExecutionEventSink` 插件均作为独立可选 Maven 模块交付，绝不通过默认 Starter 隐式传递。
- **PG `LISTEN/NOTIFY` 部署文档提示**：若启用 PostgreSQL 原生唤醒，需在文档明确说明其要求直连会话或 Session Pooling，在 PgBouncer Transaction Pooling 下自动安全降级至 DB 轮询。
