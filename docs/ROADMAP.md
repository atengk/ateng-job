# ateng-job 架构演进路线图 (Roadmap)

本文档汇总 `ateng-job` 的产品演进里程碑（**M1 → M2 → M3**）、架构插件接缝、零返工演进不变量与开源交付标准，作为全仓库单一总览入口。所有里程碑同步映射至 [GitHub Milestones](https://github.com/atengk/ateng-job/milestones)，详细决策依据与权衡见 [架构决策记录 (ADR)](./adr/) 与 [一手技术调研](./research/)。

---

## 1. 产品定位与演进哲学

`ateng-job` 定位为**嵌入式极简起步、插件化云原生升维**的现代任务调度平台：

- **默认开箱形态（嵌入式极简起步）**：零重中间件强制依赖、零独立调度进程、零自建用户权限系统，仅需单个关系数据库即可在业务宿主内获得现代可视化控制台、编程式动态任务管控、完整执行历史、同事务延迟入队与实时日志，原生预留轻量多租户（`TenantScope`）。
- **旗舰升维形态（插件化云原生分布式中心）**：核心调度内核永远保持零重中间件依赖（仅 JDK 17 标准库 + `slf4j-api`），通过四大一等插件接缝按需装配官方独立插件与 `ateng-job-server` 集群，覆盖跨库微服务集中调度、高并发即时唤醒、云原生海量日志与高阶任务编排。

```mermaid
flowchart LR
  Core["ateng-job 纯 Java 调度内核"]
  Core --> S1["ExecutionTransport (执行传输)"]
  Core --> S2["ScheduleWakeupNotifier (触发唤醒)"]
  Core --> S3["JobLogStore (云原生日志)"]
  Core --> S4["ExecutionEventSink (旁路事件)"]

  S1 -->|"M1 默认"| T1["DirectJdbcTransport (同库嵌入式)"]
  S1 -->|"M2 插件"| T2["HttpPullTransport + ateng-job-server"]

  S2 -->|"M1 默认"| W1["DB 自适应轮询 / PG LISTEN"]
  S2 -->|"M2 插件"| W2["Redis Pub/Sub (Lettuce 无状态唤醒)"]

  S3 -->|"M1 默认"| L1["JDBC 裁剪日志表 + Retention"]
  S3 -->|"M2/M3 插件"| L2["Loki 3.0+ / S3 / ES / ClickHouse (纯 JDK 零 SDK)"]

  S4 -->|"M1 默认"| E1["进程内领域事件 SPI"]
  S4 -->|"M2/M3 插件"| E2["Kafka / RocketMQ / RabbitMQ / Webhook"]
```

---

## 2. 里程碑全景总览

| 里程碑 | 状态 | GitHub Milestone | 核心目标 | 交付定位 |
| :--- | :---: | :--- | :--- | :--- |
| **M1** | **已交付 (`v0.1.0`)** | [M1: 嵌入式核心闭环与控制台首发](https://github.com/atengk/ateng-job/milestone/1) | 零重中间件、零独立进程嵌入三方系统，同时提供共享库多副本控制台壳 | 首版可直接投产，填补无 UI 嵌入库与重型调度中心断层 |
| **M2** | **已交付 (`v0.2.0`)** | [M2: 旗舰分布式中心与云原生中间件插件](https://github.com/atengk/ateng-job/milestone/2) | 沿 M1 预留接缝零重构升维跨库分布式中心，交付 7 大云原生开源插件与四大高阶治理能力 | 补齐跨库集群、无状态唤醒、外置日志与广播/日历/审计/`HttpJob` |
| **M3** | **已交付 (`v0.3.0`)** | [M3: 高阶编排与计算跃迁](https://github.com/atengk/ateng-job/milestone/3) | 数据库集中式状态机驱动动态切片与轻量 JSON DAG（零 Worker 内嵌 H2 / 零 Worker 间 RPC） | 释放复杂批处理与多任务编排上限，同时保持架构洁净可控 |
| **GA** | **生产稳定线 (`v1.0.0` → `v1.1.0`)** | [GitHub Releases](https://github.com/atengk/ateng-job/releases) | 冻结 M1–M3 全能力与生产加固基线，确立 `1.x` 白名单语义化兼容契约，并持续交付 `V004` 节点生命周期观测与全站交互升级 | 长期生产 GA 稳定线，保障 `1.x` 周期向后兼容平滑演进 |

---

## 3. 分阶段交付清单

### M1：嵌入式核心闭环与控制台首发（已交付）

> 目标：仅凭单个关系数据库即达成生产级高可靠调度、可视化运维与三方宿主无感嵌入，并为 M2/M3 严格守住零返工预留契约。

- **核心调度引擎（纯 Java 17 + 标准 JDBC，原生兼容 JDK 21 / JDK 25 虚拟线程）**：
  - 三层领域解耦：`JobHandler`（代码唯一真源）→ `JobDefinition`（首次自动发现，入库后 DB-Wins 运行态真源）→ `JobExecution`（6 态不可变执行实例，`attempt` 分段留痕）；
  - 全形态触发与编程动态管控：自研纯 Java 6 位 Cron（显式时区 + 未来 N 次预演）、`FIXED_RATE` / `FIXED_DELAY` / `MANUAL`、**一次性/延迟任务 `ONE_SHOT`**（支持 `TransactionalEnqueue` 业务同事务原子入队及活跃态 `bizKey` 幂等/改期/取消/重跑），并在 `JobClient` 内核下沉动态定义管理（`create` / `update` / `saveOrUpdate` / 启停 / 无活跃删除 / 触发 / 不可变重跑 / Cron 预演、`DefinitionSource.API`）与物理列宽前置校验；
  - 三层多库方言扩展：内置 PostgreSQL 14+ / MySQL 8.0+ / MariaDB 10.6+ 原生 `FOR UPDATE SKIP LOCKED` 快路径与达梦 DM8 / 人大金仓 KingbaseES / Oracle / H2 / SQLite ANSI CAS 降级，支持协议兼容库显式配置映射、内置 `ansi` 兜底方言及 `AbstractAnsiSqlDialect` / `SqlDialectProvider` SPI 扩展口子；内核自研轻量幂等 JDBC 迁移器（支持 `auto-migrate=false` 导出全量 DDL）；
  - 并发、自愈与韧性：`OverlappingPolicy`（`SKIP` / `QUEUE` / `CONCURRENT` / `CANCEL_PREVIOUS`）、`MisfirePolicy`（`IGNORE` / `FIRE_ONCE`）、`ExecutionLease` 租约续期与宕机 Failover、退避重试（含致命异常短路）、硬超时与协作式取消（`context.isCancelled()`）、三阶防风暴告警 SPI；
  - 观测与防膨胀：Code-First 元数据自发现 + `victools` 适配层 DTO 自动推导参数表单 Schema、JDBC 裁剪日志表 + SSE 实时流、`WorkerNode` 存活心跳登记（`CLUSTER` 模式）、`Micrometer` 软依赖指标，以及内置小批量低冲击 Retention 自动清理；
  - 节点部署形态：三正交角色开关（`scheduler.enabled` / `worker.enabled` / `console.enabled`）+ Active-Active 无选主多活，支持嵌入式 P2P 集群与共享库独立调度/控制台壳。
- **前端控制台与三方宿主嵌入**：
  - React 19 + TypeScript + Vite + pnpm + Tailwind CSS v4 + `shadcn/ui (@base-ui/react)` + TanStack（Table / Virtual / Query）+ React Router + 按需 ECharts 6；
  - 原生 `fetch() + ReadableStream` 零依赖 SSE 鉴权日志流 + 自研轻薄 JSON Schema 动态参数表单 + 精确到秒的 `DateTimeRangePicker`；
  - 一套静态产物两用：**单 Jar 内置静态 SPA**（`-Pbuild-ui` 条件联编，默认 Maven 构建零 Node 依赖；独立态遇 `401` 提供内存优先访问令牌解锁页、批量启停与 `.log` 日志导出）+ **免登通信 `iframe` 桥接 SDK**（`postMessage` 内存态 Token 续期 + `CSP frame-ancestors` + `?theme=` 显式暗黑/主色同步 + URL 深链同步，严格零 Web Storage）。
- **服务端发行物、示例工程与全链路门禁**：
  - 首发 `ateng-job-server` 多形态发行物（GitHub Release Fat Jar + `checksums.txt`、GHCR `amd64`/`arm64` 多架构 Docker 镜像、`docker-compose` 编排、Kubernetes Helm Chart 与原生 YAML 清单）；
  - 3 个 M1 示例工程：`sample-embedded-quickstart`（H2 30 秒体验）、`sample-embedded-cluster`（3 副本同库嵌入式分布式集群 + 杀节点 Failover）、`sample-host-integration`（Spring Security / Sa-Token + 多租户 + 免登 `iframe`）；
  - `VitePress` 官方文档站（GitHub Pages 自动发布，含 OpenAPI 同步与 15 分钟迁移指南）；
  - 四层测试与 CI 红线门禁：单测（Spring `CronExpression` 对拍）+ Testcontainers 多库并发/混沌测试 + Playwright E2E（含非根 `context-path`、免登握手与 50,000 行 SSE 虚拟滚动压测）+ 信创库本地验证剧本 `scripts/verify-xinchuang.sh` + Maven Enforcer 黑名单依赖硬拦截 + 许可证扫描 + **JDK 17 / 21 / 25（虚拟线程模式）**三代测试矩阵。

---

### M2：旗舰分布式中心与云原生中间件插件（已交付）

> 目标：在零内核重构、零业务 `JobHandler` 改造的前提下，通过独立可选插件模块全面补齐跨库微服务集群、无状态高并发唤醒、云原生海量日志与运维治理能力。

- **跨库同源双模传输与独立中心（接缝一）**：
  - `ateng-job-transport-http`：基于 JDK 17 原生 `java.net.http.HttpClient` 实现单向出站长轮询 `HttpPullTransport`（Token/HMAC 鉴权 + 幂等键，Worker 零入站端口穿透防火墙）；
  - `ateng-job-worker-spring-boot-starter`：零数据库连接依赖的轻量微服务执行器接入包；
  - `ateng-job-server` 原位升级挂载 `/internal/worker/*` 端点，原有 Docker 镜像名、Helm Chart 与环境变量平滑兼容。
- **经评估批准的官方开源中间件插件（物理独立模块，绝不污染默认 Starter）**：
  - **触发唤醒（接缝二）**：`ateng-job-plugin-wakeup-redis`，基于 MIT 协议 **`Lettuce`** 仅承担无状态 Pub/Sub 唤醒广播（实现亚 10ms 响应并削减 90%+ 空轮询 DB 压力；Redis 宕机零丢任务自动退回 DB 轮询）；
  - **云原生海量日志（接缝三）**：第一梯队 **`ateng-job-plugin-log-loki`**（Loki 3.0+ Structured Metadata + 纯 JDK `HttpClient`/WS 零第三方 SDK、零 AGPL 传染）与 **`ateng-job-plugin-log-s3`**（纯 JDK `HttpClient` + 轻量 AWS SigV4 零 SDK，多副本 JDBC 短命热缓 + 终态 `.jsonl.gz` 冷归档与周期兜底补归）；
  - **只读旁路事件总线（接缝四）**：M2 同期交付 **`ateng-job-plugin-event-webhook`**（纯 JDK 零依赖 + 防 SSRF/HMAC）、**`ateng-job-plugin-event-kafka`**、**`ateng-job-plugin-event-rabbitmq`** 与 **`ateng-job-plugin-event-rocketmq`**（RocketMQ 5.x 官方 Shaded `rocketmq-client-java`，零黑名单暴露），统一有界异步队列仅单向广播终态与告警，绝不介入调度派发主链路。
- **高频运维与治理能力（同步交付 9 方言 `V002` 增量迁移与控制台增量视图）**：
  - `BROADCAST` 广播执行模式（父子轻聚合模型：父汇总实例零改造驻留热表防重叠与聚合告警，按 `WorkerNode` 在线列表以 `target_node_id` 扇出子执行，节点离线自动收口不跨节点漂移）；
  - 业务排除日历（`ExclusionCalendar`：支持 4 类结构化 JSON 规则、`TenantScope` 含 `global` 复用、Cron 预演联动与引用删除保护）；
  - 零代码 HTTP 任务（`HttpJob`：内置 `ateng.http` 受管处理器，默认拒内网/云元数据/防重定向与 DNS Rebinding + 显式白名单、自研零依赖确定性 JSONPath 断言与 `${ENV_VAR}` 密钥占位符脱敏）；
  - `JobDefinition` 配置变更审计与历史版本一键回滚（Append-Only `DefinitionRevision` 快照 Diff 与追加式回滚，复用既有 6 项权限原子）。
- **集群示例与公开压测**：
  - 新增 `sample-distributed-cluster`（2+ 副本 `ateng-job-server` + 多 `WorkerGroup` 微服务 + Redis 唤醒 + Loki/MinIO 日志插件一键集群编排）；
  - 完善 `benchmarks/` 公开可复现性能压测报告（纯 RDBMS 吞吐/延迟基线与开启 Redis 唤醒前后 DB 负载对比）。

---

### M3：高阶编排与计算跃迁（已交付）

> 目标：在稳固内核与观测底座之上，以集中式数据库状态机可控释放高阶批处理与编排能力，并全量交付 M3 企业级日志与表达式扩展插件。

- **动态切片计算（`DynamicSharding`）**：采用固定两级深度的三阶段 Worker Pull 数据库状态机（`SHARD_MAP` → N × `SHARD_TASK` → 可选 `SHARD_REDUCE`）+ `ShardingJobHandler<P, S>` + `ExecutionMode.SHARDING`，兼容同库嵌入式与零业务代码 `ateng-job-server` 远程 Worker；支持受控 64 KB `output_json`、分批幂等拆片、`shardMaxConcurrency` 并发配额、游标流式 Reduce、实时百分比进度条与不可变派生式「续跑失败分片」（彻底摒弃 Worker 内嵌 H2 与 Worker 间 RPC）。
- **轻量 JSON DAG 编排（`WorkflowDag`）**：独立一等领域聚合 `WorkflowDefinition` + `WorkflowRevision` + `WorkflowRun`（任务节点强制引用同租户 `JobDefinition`，生成标准 `JobExecution` 复跑 Pull 管线）；收口 `TASK` / `CONDITION` / `DELAY` 三类节点、`ALL_SUCCESS` / `ALL_ACTIVE_SUCCESS` / `ALL_DONE` 汇聚防死锁传播、声明式 `${...}` 入参模板、内置零反射 `RULE_TREE` 条件树、不可变派生「断点续跑」与工作流级统一告警聚合；前端按需懒加载 **`@xyflow/react`** 可视化画布（自研零 `lodash` 分层自动布局、首屏主包零增长）。
- **企业级日志、表达式扩展插件与 `V003` 平滑迁移**：
  - 全量交付纯 JDK 17 零 SDK 日志插件 **`ateng-job-plugin-log-es`**（原生双兼容 Elasticsearch 8.x/9.x 与 OpenSearch 2.x/3.x）与 **`ateng-job-plugin-log-clickhouse`**（HTTP `JSONEachRow` + gzip + 参数化防注入 + `MergeTree` `TTL`），同步扩展 `SearchableJobLogStore` 支撑控制台跨执行全文日志检索；
  - 交付沙箱高级表达式插件 **`ateng-job-plugin-expr-cel`**（Apache-2.0 `dev.cel:cel`，开启求值成本上限并经 Enforcer 物理隔离零污染业务宿主）；
  - 交付 9 方言同步 **`V003`** 平滑增量迁移、`ateng-job-server` 全量内置按需环境变量激活、`samples/sample-m3-orchestration` 综合编排示例与四层测试/三代 JDK 门禁。

---

### `v1.0.0` GA 生产收官与 `1.x` 持续演进方向

> 目标：以 M1–M3 全量交付与生产级安全/集成加固作为稳定基线，确立严格 SemVer `1.x` 兼容承诺（详见 [ADR-0015](./adr/0015-v1-semver-compatibility-and-support-policy.md)），让生产团队可长期信赖并在 `1.x` 周期内零破坏平滑升级。

- **`v1.0.0` GA 生产加固收口（在 `v0.3.0` 基线上零 DDL 变更）**：
  - 独立服务端升级五态轻鉴权（新增 `ACCESS_TOKEN` 托管令牌与 `TRUSTED_HEADER_OR_ACCESS_TOKEN` 复合双通道），补齐宿主集成自定义鉴权/租户头与隔离边界；
  - 双 Starter 同类路径下支持通过 `ateng.job.mode`（`auto`/`embedded`/`remote`）原生平滑切换，兼容 Spring Boot 3.3–3.5.x 与纯远程 Worker 冷启动容错补报；
  - `HttpJob` 增加环境变量前缀白名单（默认仅放行 `ATENG_JOB_HTTP_SECRET_`）与低权限禁覆写参数纵深防护；
  - 正式确立 `1.x` 白名单兼容性契约、全渠道版本对齐（含正式版 Docker 多级 SemVer Tag）与版本化发布说明机制。
- **`v1.1.0` 节点生命周期观测与交互体验升级（纯增量 `V004`，已交付）**：
  - 默认 `node-id` 按端口防撞派生、离线 `WorkerNode` 区分优雅停机与心跳超时并上报只读进程元数据（`V004` 保持 12 核心表不变），离线保留期收敛至 `1h` 并开放控制台与 API 一键清理（详见 [ADR-0016](./adr/0016-console-ux-worker-node-lifecycle-and-v004-observability.md)）；
  - 控制台升级全局 `WorkerGroup` 视角、`Cmd/Ctrl+K` 命令面板、任务三 Tab 详情抽屉、节点详情抽屉及按 `leaseOwner` 检索执行历史。
- **`1.x` 后续开放演进方向（保持 `1.x` 严格向后兼容）**：
  - **Spring Boot 4.0（Jackson 3）适配**：依托纯 Java 17 零污染内核，规划以独立薄 Starter 模块承接 Spring Boot 4.0 生态，不破坏现有 Spring Boot 3.x Starter；
  - **方言与可观测生态扩展**：持续吸纳社区 `SqlDialectProvider` 国产/专有数据库方言、更多 OpenTelemetry 观测实践与只读旁路插件；
  - **调度吞吐与运维体验打磨**：在保持 RDBMS 唯一事实源前提下持续优化大集群心跳、日志检索、DAG 画布与控制台交互体验。

---

## 4. M1 必须严格守住的零返工演进不变量

为确保 M1 落地完成后，M2 与 M3 演进**零内核重构、零表结构推倒、零业务代码修改**，M1 阶段必须强制满足以下 6 条契约：

1. **严格隔离四大插件接缝**：Worker 与引擎代码只能经由 `ExecutionTransport`、`ScheduleWakeupNotifier`、`JobLogStore`、`ExecutionEventSink` 四个接口协作，禁止绕过接缝直写底层存储。
2. **数据表原生预埋演进列**：
   - `JobDefinition` 预留 `tenant_id`、`worker_group` 与可空 `calendar_key`；
   - `JobExecution` 预留 `tenant_id`、`worker_group`、`biz_key`、`attempt`、`lease_owner`、`lease_until`、`cancel_requested`，以及可空 `target_node_id`、`parent_execution_id`、`root_execution_id`；
   - `WorkerNode` 心跳表在 M1 即落地。
3. **三正交节点角色解耦**：内核严禁假设调度器、执行器与控制台在同一 JVM 进程内运行。
4. **分层依赖与零杂牌红线**：内核层仅允许 JDK 17 标准库 + `slf4j-api`；Spring 适配层经 `ConnectionProvider` / `JobJsonCodec` SPI 隔离事务与 Jackson 2/3（预留 Spring Boot 4 薄 Starter 扩展）；Maven Enforcer 在 CI 硬阻断黑名单依赖与非 OSI/传染性许可证。
5. **全链路 JDK 21 / 25 虚拟线程友好**：阻塞 I/O 临界区一律使用 `ReentrantLock`、并发槽位采用 `Semaphore` 背压、禁止 `ThreadLocal` 缓存大对象。
6. **核心红线绝不越界（明确不做）**：不支持在线动态脚本执行（GLUE）、不自建用户与 RBAC 权限表（独立 `ateng-job-server` 可按需启用专属单表无用户 `AccessToken` 托管，详见 [ADR-0014](./adr/0014-server-managed-access-tokens-and-zero-user-boundary.md)）、不交付跨框架 Shadow DOM Web Component、严禁将 MQ 或 Redis ZSet 引入调度派发主链路或状态真源。

---

## 5. 架构决策与一手调研索引

- **领域术语表**：[CONTEXT.md](../CONTEXT.md)
- **架构决策记录（ADR）**：
  - [ADR-0001：产品核心定位、融合演进路线与三层领域解耦](./adr/0001-product-positioning-and-embedded-first-baseline.md)
  - [ADR-0002：后端核心技术栈、纯自研 JDBC 内核与分层依赖治理](./adr/0002-backend-tech-stack-and-dependency-governance.md)
  - [ADR-0003：Pull 拉取驱动统一拓扑、插件接缝与 M1/M2/M3 演进路线](./adr/0003-pull-based-unified-topology-and-dual-mode-roadmap.md)
  - [ADR-0004：核心能力里程碑裁剪、不可变执行状态机与零返工预留契约](./adr/0004-capability-boundaries-and-execution-lifecycle.md)
  - [ADR-0005：前端核心技术栈、单 Jar 静态 SPA 与免登 `iframe` 交付形态](./adr/0005-frontend-tech-stack-and-embedded-console-delivery.md)
  - [ADR-0006：成熟后端框架借力白名单、M2/M3 中间件合理性裁决与 JDK 21/25 虚拟线程规范](./adr/0006-frameworks-middleware-plugins-and-virtual-threads.md)
  - [ADR-0007：工程坐标、Monorepo 分层结构、服务端发行物与开源全链路交付标准](./adr/0007-project-coordinates-server-distribution-and-dx-standards.md)
  - [ADR-0008：热冷物理分表、跨库活跃唯一键、时钟并发配额与零表权限委派不变量](./adr/0008-storage-schema-clock-and-auth-invariants.md)
  - [ADR-0009：二维隔离边界（拒绝 `Namespace`）、三层数据库方言扩展、内核动态编排与独立控制台解锁约束](./adr/0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md)
  - [ADR-0010：M2 跨库 HTTP 长轮询传输、插件分层依赖治理与云原生中间件插件架构](./adr/0010-m2-distributed-transport-plugin-governance-and-middleware-architecture.md)
  - [ADR-0011：M2 父子广播执行状态机、`ExclusionCalendar`、变更审计回滚与零代码 `HttpJob` 安全契约](./adr/0011-m2-broadcast-calendar-revision-and-http-job-contracts.md)
  - [ADR-0012：M3 动态切片三阶段 Pull 状态机、`WorkflowDag` 一等聚合建模、不可变续跑与 `V003` 存储契约](./adr/0012-m3-dynamic-sharding-workflow-dag-and-v003-storage-contracts.md)
  - [ADR-0013：M3 企业级日志（ES / ClickHouse）、`cel-java` 表达式沙箱插件与前端 `@xyflow/react` 懒加载治理](./adr/0013-m3-es-clickhouse-cel-plugins-and-xyflow-governance.md)
  - [ADR-0014：独立服务端托管 `AccessToken`、专属迁移隔离与永不自建用户/RBAC 边界](./adr/0014-server-managed-access-tokens-and-zero-user-boundary.md)
  - [ADR-0015：`1.x` 语义化版本、白名单式兼容性契约与运行基线支持策略](./adr/0015-v1-semver-compatibility-and-support-policy.md)
  - [ADR-0016：`WorkerNode` 默认标识防撞派生、离线生命周期治理、`V004` 观测迁移与控制台交互基线](./adr/0016-console-ux-worker-node-lifecycle-and-v004-observability.md)
- **一手技术调研档案**：
  - [市面主流任务调度框架全景剖析](./research/scheduler-frameworks-landscape.md)
  - [嵌入式管理控制台前端技术栈与跨框架集成方案调研](./research/embedded-console-frontend.md)
  - [成熟后端框架借力与 M2/M3 可选中间件架构合理性深度调研](./research/frameworks-and-middleware-eval.md)
  - [旗舰调度控制台前端框架对决：Vue 3 vs React 19 深度评估](./research/frontend-vue-vs-react.md)
