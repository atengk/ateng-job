---
status: accepted
date: 2026-12-29
---

# ADR-0010：M2 跨库 HTTP 长轮询传输、插件分层依赖治理与云原生中间件插件架构

在 [ADR-0003](./0003-pull-based-unified-topology-and-dual-mode-roadmap.md)（Pull 统一拓扑与四大插件接缝）、[ADR-0006](./0006-frameworks-middleware-plugins-and-virtual-threads.md)（中间件合理性裁决与虚拟线程规范）与 [ADR-0007](./0007-project-coordinates-server-distribution-and-dx-standards.md)（工程分层与发行壳）的基础上，面向 M2 跨库分布式中心与全量云原生中间件插件交付阶段，我们确立以下六项难以逆转的底层传输、依赖治理与插件架构裁决：

1. **跨库 HTTP Pull 协议、远程 Worker 能力同源与 Server 单一时钟主权**：
   - `ateng-job-transport-http` 与 `ateng-job-worker-spring-boot-starter` 保持零数据库连接依赖，通过 JDK 17 原生 `java.net.http.HttpClient` 与 `ateng-job-server` 暴露的 `/internal/worker/*` 端点通信，支持单 LB/Ingress 域名或逗号分隔多 Hub 地址列表（轮询 + 失败节点短熔断切流）；
   - `JobEngine` 支持零数据库 Store 的纯 Worker 运行模式；远程 Worker 启动时经 `ExecutionTransport` 上报本地 `@AtengJob` 元数据与 DTO JSON Schema，由 `ateng-job-server` 沿用统一 DB-Wins 规则幂等建档；同时 `ateng-job-worker-spring-boot-starter` 提供同接口的远程 `HttpJobClient`（覆盖显式非同事务 `enqueue`、`cancelByBizKey` 与动态定义管控）；
   - **纯远程 Worker 启动期注册容错与后台补偿建档（增量修订）**：外置调度中心作为业务微服务的非核心异步外设，其冷启动竞态、滚动升级或短暂不可达不得阻断宿主业务进程启动。内核层 `ateng-job-core` 提供无插件反向依赖的轻量基类 `TransportException`（承载 `statusCode()`、`errorCode()` 与 `isRetryable()`，由 `HttpTransportException` 继承）；默认配置 `ateng.job.remote.fail-fast-on-startup-register=false`（`ATENG_JOB_REMOTE_FAIL_FAST_ON_STARTUP_REGISTER`）时：
     - 本地 `JobHandler` 元数据与触发器校验错误（`JobValidationException` / `IllegalArgumentException`）**始终快速失败**；
     - 远端网络/超时/408/429/5xx 瞬态失败记录 `WARN`，远端 401/403/400 等确定性拒绝升级记录醒目 `ERROR`（严禁泄露凭据），均按 `WorkerGroup` 粒度留存待补报元数据并放行 `JobEngine.start()`；
     - 后台心跳循环（`runHeartbeatLoop`）在 `running=true` 且节点探活心跳（`registerNodeHeartbeat`）连通成功后，自动联动按组补报待建档处理器（单组成功后精确移除，重复失败执行指数退避/限频告警，避免中心持续离线时叠加重试风暴，停机排空期不发起新补报）；
     - 显式开启 `ateng.job.remote.fail-fast-on-startup-register=true` 时，任意远端注册失败均在启动期快速失败，且 `JobEngine.start()` 遇任意初始化异常均原子清理资源并回滚 `started` / `running` 状态位；同库嵌入式模式的本地数据库建档维持原有强一致 Fail-Fast 语义不变；
   - **双 Starter 同类路径共存与 `ateng.job.mode` 原生切换契约（增量修订）**：面向企业级统一脚手架与单镜像双形态交付场景，在零 Spring 依赖的 `ateng-job-core` 中新增共享模式枚举 `io.github.atengk.job.spring.AtengJobMode`（`auto` / `embedded` / `remote`，配置项 `ateng.job.mode` / 环境变量 `ATENG_JOB_MODE`，大小写不敏感，默认 `auto`；`null` 或纯空白回落 `auto`，非法取值在条件求值阶段 Fail-Fast 抛 `IllegalArgumentException`；`ateng.job.enabled=false` 时直接短路跳过模式校验）：
     - `auto`（默认，100% 向下兼容）：存在可用 `DataSource` 时由嵌入式 Starter 装配、远程 Worker 4 个自动配置类按 `JobExecutionStore` 退让；无 `DataSource` 时嵌入式 7 个自动配置类零残留整体退让（可观测 3 类对齐 `DataSource`，控制面 3 类锚定 `JobExecutionStore` 防远程 Worker 的 `JobEngine` 误唤醒），由远程 Worker 干净接管；
     - `embedded`：显式锁定嵌入式模式，强制远程 Worker 4 类整体退让；若类路径缺失 `ateng-job-spring-boot-starter` 或容器缺失 `DataSource` 则启动期 Fail-Fast 抛 `IllegalStateException`；
     - `remote`：显式锁定远程执行器模式，即使容器持有 `DataSource` 与 WebMVC 也强制嵌入式 7 类与全部 10 个官方嵌入式/服务端扩展插件（`wakeup-redis`、4 类 `log-*`、4 类 `event-*`、`expr-cel`）在 `PARSE_CONFIGURATION` 阶段整体退让（零表迁移、零 `AtengJobProperties` 绑定、零控制面控制器/过滤器、零外部中间件连接），仅由零 DB 远程 Worker Starter 装配；若类路径缺失 `ateng-job-worker-spring-boot-starter` 或在独立服务端 `ateng-job-server` 中误配 `remote`，启动期 Fail-Fast 抛 `IllegalStateException`；
     - 常规纯远程业务微服务仍优先推荐仅引入 `ateng-job-worker-spring-boot-starter` 以保持最小零 DB 依赖面，双 Starter 共存定位为企业脚手架/单镜像按配置切换的进阶形态；
   - `POST /internal/worker/claim` 支持非阻塞长轮询（默认 `longPollWaitMs = 20s`，上限 `30s`），Server 侧基于 Spring WebMVC `DeferredResult` 异步挂起并订阅 `ScheduleWakeupNotifier`，实现跨节点亚 10ms 打断唤醒与超时返回空列表 `200 []`；
   - `complete` / `retry` / `appendLogs` 携带 `Idempotency-Key` 并支持网络抖动短指数退避重试（≤3 次）：Server 对 `complete` 在热表已删但冷表已由同一 `(leaseOwner, attempt)` 进入相同终态时按幂等成功返回，`appendLogs` 复用既有 `(attempt, seq)` 去重；日志统一由 Worker 批量上报至 `/internal/worker/logs` 并由 Server 写入 `JobLogStore`，Worker 节点零外部日志存储凭据暴露；
   - **独立机器鉴权与时钟主权**：`/internal/worker/*` 鉴权与控制台人机鉴权（`/ateng-job/api/v1/*`）彻底解耦，支持 `NONE`（仅开发体验，启动强告警）、`STATIC_TOKEN` 与生产推荐的 `HMAC_SHA256`（支持全局或按 `WorkerGroup` 维度配置密钥、时间窗防重放并强绑定校验 `workerGroup` 防止跨组越权）；全链路时间基准强制由 `ateng-job-server` 侧 `DatabaseSyncedClock` 裁决，忽略 Worker 墙上时钟。
2. **Enforcer 分层依赖封锁与 `ateng-job-server` 相对路径外挂治理**：
   - 保持 `ateng-job-core`、`ateng-job-storage-jdbc`、`ateng-job-engine`、`ateng-job-admin-api`、`ateng-job-spring-boot-starter` 与 `ateng-job-worker-spring-boot-starter` 对 `io.netty:*` 及所有中间件插件传递依赖的零容忍硬拦截；仅在经 ADR 批准的特定独立插件模块（如 `ateng-job-plugin-wakeup-redis` 引入 MIT 协议 `Lettuce` 所需 Netty）内定点放行；
   - 作为独立部署发行壳（不作为库被业务宿主依赖）的 `ateng-job-server` 默认内置全部 M2 官方插件且默认处于关闭态，运维通过环境变量按需激活；外置扩展目录统一采用**相对路径 `loader.path=./drivers,./plugins`**（物理机与容器 `WORKDIR /app` 保持一致），支持按需挂载 JDBC 驱动、自定义 `SqlDialectProvider` 及三方扩展 JAR；嵌入式用户则按需显式声明插件 Maven 坐标。
3. **接缝二（`ateng-job-plugin-wakeup-redis`）**：
   - 基于 MIT 协议 `Lettuce` 仅承担无状态 Pub/Sub（含 Redis 7+ 集群分片广播选项）唤醒信号，复用宿主既有 `RedisConnectionFactory`（如存在）；Redis 不可用或消息丢失时零丢任务、自动静默回退数据库轮询。
4. **接缝三（`ateng-job-plugin-log-loki` 与 `ateng-job-plugin-log-s3`）纯 JDK 零 SDK 双主力架构**：
   - **`ateng-job-plugin-log-loki`**：基于纯 JDK `HttpClient` + `WebSocket` 零 SDK、零 AGPL 传染直连 Loki 3.0+；Stream Labels 严格锁定低基数（`service="ateng-job"`、`tenant_id`、`worker_group`），高基数的 `execution_id` / `attempt` / `seq` / `level` 写入 Structured Metadata；写入走 `/loki/api/v1/push`（支持 gzip 与 `X-Scope-OrgID`），历史分页走 `/loki/api/v1/query_range`，实时 `tail` 优先走 WebSocket `/loki/api/v1/tail` 并在代理受限时自动降级为短轮询 `query_range`（严格按 `(attempt, seq)` 去重并保障终态排空）；
   - **`ateng-job-plugin-log-s3`**：采用纯 JDK `HttpClient` + 自研轻量 AWS SigV4 签名（零 AWS SDK v2 依赖），同时支持 Path-Style（MinIO / 自建对象存储）与 Virtual-Hosted-Style（AWS S3 / 阿里云 OSS 等）寻址；运行期复用 `ateng_job_execution_log` 表作为**跨副本一致的短命热缓冲**（保障多副本 `ateng-job-server` 下跨节点实时 SSE 尾看与 50,000 行截断护栏），终态后（或单次热行超分段阈值）打包为 `tenants/{tenantId}/{yyyy}/{MM}/{dd}/{executionId}/attempt-{n}.jsonl.gz` 幂等上传 S3，确认 `200 OK` 后再删除 JDBC 热行；调度节点在周期 Retention 节拍中兜底扫描“冷表已终态但热表仍有残余日志”的 `execution_id` 执行幂等补归，防单节点崩溃漏归且零新增归档状态表；冷日志长期过期交由对象存储原生 Bucket Lifecycle 管控。
5. **接缝四（全量 4 类只读旁路事件插件）统一异步背压基座**：
   - M2 同期交付 `ateng-job-plugin-event-webhook`（纯 JDK 零依赖，内置防 SSRF 与可选 `X-Ateng-Job-Signature` HMAC-SHA256 签名）、`ateng-job-plugin-event-kafka`、`ateng-job-plugin-event-rabbitmq` 与 `ateng-job-plugin-event-rocketmq`；
   - **`ateng-job-plugin-event-rocketmq` 选定 Apache RocketMQ 5.x 官方 Shaded 客户端（`org.apache.rocketmq:rocketmq-client-java`，Apache-2.0）**，其内部已将 Guava / gRPC / Netty / Protobuf 重定位至 `org.apache.rocketmq.shaded.*`，保持全仓零黑名单传递暴露，面向 RocketMQ 5.x Proxy；
   - 全部 4 类旁路事件插件共享有界内存队列 + 独立后台异步线程 + 有限次退避重试，队列满或下游故障时安全降级丢弃并上报 Micrometer 指标与限频告警日志，严禁阻塞主调度与终态结算路径。
6. **跨库集群示例与可复现公开压测**：
   - 新增 `samples/sample-distributed-cluster`（一键 `docker compose` 编排 2 副本 `ateng-job-server` + Nginx L7 + PostgreSQL + Redis + Loki + MinIO + 2 个跨库微服务 Worker）；
   - 建设 `benchmarks/` 可复现压测套件，输出包含纯 DB 基线、Redis 唤醒前后 P99 延迟与空轮询 DB 负载降幅、跨库 HTTP 长轮询多 Worker 扩展性及 JDBC/Loki/S3 日志写耗时与库表体积对比的公开基准报告。

## Considered Options

- **将 `ateng-job-plugin-log-s3` 热缓冲置于单机 JVM 内存或引入官方 AWS SDK v2**：已被否决。多副本 `ateng-job-server` 下 Worker 日志写入与控制台 SSE 订阅常命中不同节点，单机内存热缓会导致跨节点实时日志断流；AWS SDK v2 则会引入约 15~20 MB 传递依赖与 HTTP 客户端冲突，纯 JDK SigV4 + JDBC 短命热缓 + 扫表兜底归档更轻且多副本强一致。
- **使用传统 RocketMQ 4.x Remoting 客户端（`org.apache.rocketmq:rocketmq-client`）**：已被否决。该包传递引入 `io.netty:*`、`commons-lang3`、`commons-validator`、`commons-collections` 等大量黑名单依赖，冲击全仓依赖洁癖；采用官方 5.x Shaded 客户端 `rocketmq-client-java` 既符合云原生 Proxy 演进方向，又实现零黑名单暴露。
- **将 M2 官方插件全部移出 `ateng-job-server` 镜像要求运维手工下载 JAR 放入外挂目录**：已被否决。Lettuce、Kafka、RabbitMQ、RocketMQ 存在多层传递依赖，手工拼装极易缺包报错；`ateng-job-server` 作为终端运行壳内置官方插件（默认关闭、配置激活）同时保留相对路径 `./drivers,./plugins` 外挂能力，兼顾零冲突与开箱即用。
- **跨库 `/internal/worker/*` 复用控制台人机令牌或信任 Worker 本机时间戳**：已被否决。人机操作与机器拉取权限边界不同，混用密钥会扩大凭据泄露半径；微服务节点间时钟漂移若直接参与租约与超时结算，会诱发误回收与双跑。

## Consequences

- **根 POM 门禁精确分层**：根 `pom.xml` 需将 `io.netty:*` 拦截下沉为面向核心层、适配层与默认/Worker Starter 的硬规则，并在 `ateng-job-plugins/pom.xml` 中为各插件设定最小白名单与许可证校验，严禁黑名单回流至任何业务宿主 Starter。
- **`ateng-job-server` 启动参数统一**：Dockerfile、Helm Chart、K8s YAML 与官方文档同步将默认外挂路径更新为相对路径 `LOADER_PATH=./drivers,./plugins`（保留对旧自定义环境变量的兼容覆盖）。
- **核心 `JobEngine`、`ExecutionTransport` 与双 Starter 自动装配契约演进**：`ExecutionTransport` 需向后兼容地扩展 `registerHandlers` 与可选长轮询参数，`JobEngine` 构造器允许在纯远程 Worker 模式下省略数据库 Store 依赖，并暴露 `pendingRemoteRegistrationGroups()` 只读快照与 `flushPendingRemoteRegistrationsOnce()` 供启动诊断摘要观测与单测确定性校验；`WorkerHttpClient` 对 `IOException` 沿 `cause` 链提取非空描述并附加异常简单类名，杜绝 JDK `HttpClient` `ConnectException` 消息为空时输出 `网络失败: null`；全仓 21 个自动装配类（嵌入式 7 类 + Worker 4 类 + 10 个官方插件）与模式守卫条件严格遵循 Spring Boot 3.0 ~ 3.5.x 字节码兼容（零 `@ConditionalOnProperties` / `@ConditionalOnBooleanProperty`），并由 `DualStarterModeSwitchingTest` 与 `SpringBoot33CompatBytecodeGuardTest` 联合防回归。
- **RocketMQ 版本兼容提示**：文档须明确说明 `ateng-job-plugin-event-rocketmq` 面向 RocketMQ 5.x Proxy 协议，不直连 RocketMQ 4.x NameServer。
