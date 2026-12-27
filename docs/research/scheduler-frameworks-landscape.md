# 市面主流任务调度框架全景剖析：真实短板与标杆设计调研

> **调研基准日期**：2026-12-27  
> **关联工单**：[`atengk/ateng-job#2`](https://github.com/atengk/ateng-job/issues/2)  
> **核查方式**：全部核心事实基于官方 GitHub 仓库源码、建表 SQL、许可证原文、Release Notes 与官方文档一手核实。

---

## 1. 核心结论摘要

横向核查 11 个主流任务调度与后台作业框架（涵盖 Java 嵌入式派、Java 分布式调度中心派与 Go/云原生现代标杆）后，当前业界存在显著的结构性空白——**Java 生态呈现出明显的“哑铃型断层”**：

1. **Java 嵌入式轻量派缺少“开箱可治理、无商业墙、可平滑演进”的现代方案**：
   - `Quartz`（`v2.5.2`）受限于 11 张 `QRTZ_*` 历史包袱表、全局悲观行锁与零控制台体验，已退化为纯底层触发库；
   - `db-scheduler`（`v17.3.0`）在并发抢占（`FOR UPDATE SKIP LOCKED`）与零臃肿依赖上堪称 Java 典范，但单表活体队列模型天然不保留执行历史与日志、无内建控制台、不支持跨服务派发，强行在其外围堆叠任务管理与编排会陷入双状态同步泥潭；
   - `JobRunr`（`v9.1.1`）受 **LGPL-3.0-only + Commercial** 双许可约束，且将超过 ~100 个周期任务、Batches/任务链、优先级队列、限流互斥、暂停恢复、控制台 SSO 与嵌入能力锁在 **€850/月/生产集群** 的 Pro 商业墙内，开源版控制台更是绑定独立 `8000` 端口的 JDK `HttpServer`，难以融入宿主管理后台。
2. **Java 分布式调度中心派普遍重平台化，嵌入式接入阻力与工程负债高企**：
   - `XXL-JOB`（`3.5.0`）虽已跟进至 Spring Boot 4.x 并补齐部分 OpenAPI 与 Token 隔离，但 **GPL-3.0 强传染协议**、**全局单行锁 `xxl_job_lock FOR UPDATE`**、**官方仅支持 MySQL 单库**、**独立 FreeMarker + `xxl-sso` 后台**以及**执行器本地磁盘日志（反 K8s）**五大底层基因未变；
   - `PowerJob`（`v5.1.7`）为支撑分布式 MapReduce 在每个 **Worker 节点内嵌 H2 数据库**并要求 Worker 间直连 RPC，容器/多 VPC 运维成本与单机资源开销偏重，且 14 张实体表绑定独立账号体系与 React 控制台；
   - `SnailJob`（`vsj2.0.2`）以原生支持 6 种数据库（含达梦 DM8 与人大金仓）和服务端存储 MapReduce 状态见长，但将重试、死信、任务、工作流与独立 RBAC 耦合为 **23 张表** 的重型独立平台，开源版依赖 DB 锁与 DB 日志表，高并发存储与缓存加速划归商业 PRO 版，且 1.6+ 全面转向 gRPC 提高了企业反代接入成本；
   - `ElasticJob`（`3.0.5`）去中心化但强依赖 **Apache ZooKeeper** 且底层仍绑定 **Quartz**，存在 ZK 运维负担与会话抖动重分片风险，演进节奏明显放缓。
3. **跨生态现代标杆已经验证“零重中间件 + 数据库原生并发抢占 + 无状态可挂载控制台”的工程最优解**：
   - `River`、`Hatchet`（v1）、`Asynq` 与 `Temporal` 共同指向新一代调度基础设施的核心范式：**以 RDBMS 为单一事实源、`FOR UPDATE SKIP LOCKED` 消除锁争抢、同事务入队消除双写不一致、热队列与冷历史分离、调度定义与执行实例彻底解耦、控制台制品既可挂载至宿主路由又可独立运行**。
4. **对 `ateng-job` 的决策含义**：
   - 若定位为“纯单服务同库极简后台任务”，直接复用 `db-scheduler` 最具性价比；
   - 若定位为“**可无缝嵌入三方管理后台、同时具备可视化治理、执行历史/实时日志、同事务延迟任务与可选分布式扩展的现代 Java 调度平台**”，现有开源框架均无法通过简单二次封装达到“超越竞品且无商业/协议硬伤”的目标。采用 **标准 JDBC + `SKIP LOCKED`/乐观锁降级双策略 + 精简 ANSI 核心表 + 无状态可嵌入前后端** 的克制自研内核，在单人 + AI Agent 长期维护视角下反而具备最低的隐性耦合成本与最高的产品天花板。

---

## 2. 十一大主流框架全景横向对比

> 表中版本、Star 数、协议与建表数均为 **2026-12-27** 对官方仓库一手核验结果。

| 框架 | 阵营 | 调研基准版本（发布日期） | 许可证 / 商业墙红线 | 核心存储与强制中间件 | 核心表规模 | 并发抢占 / 锁机制 | 多库与信创支持 | 控制台与嵌入三方后台能力 | 高阶能力（DAG / 切片 / 延迟） |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Quartz** | Java 嵌入式 | `v2.5.2` (2025-12) | Apache-2.0（无商业墙） | RDBMS（零额外中间件） | 11 张 `QRTZ_*` | `QRTZ_LOCKS` 悲观行锁 `FOR UPDATE` | 官方 20+ 方言含 GaussDB/Oracle23，需配 Delegate | 无原生 UI；纯内嵌库，无历史/日志体系 | 无 DAG、无分片、支持一次性延迟触发 |
| **db-scheduler** | Java 嵌入式 | `v17.3.0` (2026-11) | Apache-2.0（无商业墙） | RDBMS（零额外中间件） | **1 张** `scheduled_tasks` | `FOR UPDATE SKIP LOCKED` / `READPAST` + 乐观锁兜底 | PG / MySQL8 / MariaDB / Oracle / MSSQL / SQLite；信创需扩展 `JdbcCustomization` | 无官方 UI（社区 `db-scheduler-ui` 功能较基础）；纯嵌入式零侵入 | 无 DAG、无分片、原生一次性延迟与心跳自愈 |
| **JobRunr** | Java 嵌入式 | `v9.1.1` (2026-12) | **LGPL-3.0-only** + Commercial（强商业墙） | RDBMS / MongoDB / Redis | 4~5 张核心表 + 统计视图 | 乐观锁 `version` CAS（冲突抛异常重试） | PG / MySQL / MariaDB / Oracle / MSSQL / DB2 / SQLite / H2；无官方信创脚本 | OSS 内建独立 `8000` 端口 `HttpServer`（仅 BasicAuth）；嵌入与 SSO 锁在 Pro | 延迟/周期免费（~100 周期上限）；Batches/工作流/优先级/限流/暂停锁在 Pro |
| **XXL-JOB** | Java 调度中心 | `3.5.0` (2026-10) | **GPL-3.0**（强传染） | MySQL（零额外中间件） | 8 张 `xxl_job_*` | 全局单行悲观锁 `xxl_job_lock FOR UPDATE` | **官方仅提供 MySQL 脚本**；PG/信创依赖社区魔改 | 独立 Spring Boot + FreeMarker + `xxl-sso`；嵌入宿主通常只能 `iframe` | 仅静态分片广播与弱 `childJobId` 串联；无真 DAG、无原生延迟队列 |
| **PowerJob** | Java 调度中心 | `v5.1.7` (2026-10) | Apache-2.0（无商业墙） | RDBMS + **Worker 内置 H2**（可选 Mongo/OSS/S3） | 14 张 JPA 实体表 | `oms_lock` 唯一键超时锁 + Server 内存路由 | MySQL / PG / Oracle / MSSQL（JPA）；信创依赖社区方言 | 独立 Server + React Console + 自建 RBAC/Namespace；嵌入阻力大 | 支持可视化 DAG 与分布式 MapReduce（重依赖 Worker H2 与 Worker 间直连） |
| **SnailJob** | Java 调度中心 | `vsj2.0.2` (2026-07) | Apache-2.0 + **商业 PRO 版** | RDBMS（PRO 可选 Redis/Mongo/ES） | **23 张** `sj_*` | 分区分桶 + `sj_distributed_lock` 表（PRO 换 Redis） | **官方内置 6 库脚本**：MySQL / PG / Oracle / MSSQL / **达梦 DM8 / 人大金仓** | 独立 Server + Vue3 SoybeanAdmin + 独立用户权限；平台过重难轻嵌入 | 分布式重试 + 可视化 DAG + 服务端存状态的 Map/MapReduce |
| **ElasticJob** | Java 去中心化 | `3.0.5` (2026-02) | Apache-2.0（无商业墙） | **强制 Apache ZooKeeper**（日志可选 RDB） | 0 张调度表（事件追踪 2 张） | ZK 选主 + 临时节点分片 + 底层 **Quartz** 触发 | 仅事件追踪可选 RDB，调度强绑 ZK | 独立 `elasticjob-lite-ui` 直连 ZK，界面陈旧 | 强静态弹性分片；无 DAG、无动态延迟任务、无实时日志流 |
| **River** | Go 现代标杆 | `v0.51.3` (2026-12) | **MPL-2.0** + River Pro | PostgreSQL（及 SQLite） | 极简核心表（`river_job` 等） | `CTE + FOR UPDATE SKIP LOCKED` + 防抖 `LISTEN/NOTIFY` | 专注 PostgreSQL（含 SQLite 驱动） | **`riverui` 为标准 `http.Handler`**，可挂载宿主路由或独立部署 | 免费含同事务入队/去重/延迟/周期；Workflows/Batches/Sequences 锁在 Pro |
| **Asynq** | Go 现代标杆 | `v0.26.0` (2026-02) | MIT（无商业墙） | **强制 Redis** | 无 SQL 表（Redis 数据结构） | Redis 原子 Lua 脚本 | 绑定 Redis（官方提示部分 Lua 需注意 Redis Cluster 兼容） | **`asynqmon` 支持 `http.Handler` 挂载或独立运行** + Prometheus | 优先级队列、延迟任务、任务聚合；无 DAG、无法与业务 RDBMS 同事务 |
| **Hatchet** | 云原生现代标杆 | `v0.123.4` (2026-12) | MIT（另有 Cloud/企业版） | PostgreSQL（高吞吐可选 RabbitMQ） | PG 分区表（热队列与可观测表物理分离） | PostgreSQL `FOR UPDATE SKIP LOCKED` + 分区队列 | 深度绑定 PostgreSQL 高级特性 | 独立现代 Web Console（实时 DAG 图与日志流）+ `Hatchet Lite` 单镜像 | 一等 DAG 条件分支、Durable Checkpointing、按 Key 公平并发与限流 |
| **Temporal** | 分布式耐久执行 | `v1.33.0` (2026-12) | MIT（另有 Temporal Cloud） | PG / MySQL / Cassandra / SQLite + Visibility | 多服务独立 Schema（History/MutableState/Tasks） | Event Sourcing + Matching Service 任务队列 | 支持主流 DB 与 Cassandra，多服务集群重部署 | 独立 Temporal Web UI（事件时间线审计标杆） | 确定性重放耐久执行、独立 `Schedules` 实体、Activity 心跳与精细超时 |

---

## 3. 第一阵营：Java 嵌入式与轻量调度派深度剖析

### 3.1 Quartz（`v2.5.2`）

- **官方仓库与协议**：[`quartz-scheduler/quartz`](https://github.com/quartz-scheduler/quartz)（Apache-2.0），最新稳定版 [`v2.5.2`](https://github.com/quartz-scheduler/quartz/releases/tag/v2.5.2)（2025-12-01），`2.5.x` 面向 Java 11+ 与 `jakarta.*` 命名空间，`2.4.x` 保留 Java 8 与 `javax.*` 兼容。
- **核心架构与锁机制**：
  - 持久化需创建 **11 张强关联表**（[`tables_postgres.sql`](https://github.com/quartz-scheduler/quartz/blob/main/quartz/src/main/resources/org/quartz/impl/jdbcjobstore/tables_postgres.sql)：`QRTZ_JOB_DETAILS`、`QRTZ_TRIGGERS`、`QRTZ_SIMPLE_TRIGGERS`、`QRTZ_CRON_TRIGGERS`、`QRTZ_SIMPROP_TRIGGERS`、`QRTZ_BLOB_TRIGGERS`、`QRTZ_CALENDARS`、`QRTZ_PAUSED_TRIGGER_GRPS`、`QRTZ_FIRED_TRIGGERS`、`QRTZ_SCHEDULER_STATE`、`QRTZ_LOCKS`）。
  - 集群模式下默认依赖 [`StdRowLockSemaphore.java`](https://github.com/quartz-scheduler/quartz/blob/main/quartz/src/main/java/org/quartz/impl/jdbcjobstore/StdRowLockSemaphore.java) 对 `QRTZ_LOCKS` 执行 `SELECT * FROM QRTZ_LOCKS WHERE SCHED_NAME = ... AND LOCK_NAME = ? FOR UPDATE` 实现悲观行锁。所有集群节点在获取触发器（`TRIGGER_ACCESS`）时强制串行等待，高并发触发下数据库锁争用明显。
- **多数据库与信创现状**：
  - 官方 [`jdbcjobstore` 目录](https://github.com/quartz-scheduler/quartz/tree/main/quartz/src/main/resources/org/quartz/impl/jdbcjobstore) 提供了 20 余份历史及现代 SQL 脚本（含 `tables_gauss_default_compatibility.sql`、`tables_oracle23.sql`），但必须为不同数据库手动配置对应的 `DriverDelegate`；因历史依赖 `BLOB` 存储 `JobDataMap`，在达梦、人大金仓及 PostgreSQL（需 `PostgreSQLDelegate` 规避 `bytea` 读取问题）上仍需额外调优。
- **真实短板**：
  - **零治理与零可观测能力**：无原生 Web UI、无执行历史归档、无实时日志捕获、无告警机制；
  - **序列化脆弱**：`JobDataMap` 序列化与 `Job` 类全限定名强绑定，代码重构易导致既有持久化任务启动报错；
  - **概念陈旧**：无原生动态分片、DAG 编排、远端执行器路由与在线参数表单契约，研发团队往往不得不在 Quartz 之上再自写一整套业务元数据表与控制台。

---

### 3.2 db-scheduler（`v17.3.0`）

- **官方仓库与协议**：[`kagkarlsson/db-scheduler`](https://github.com/kagkarlsson/db-scheduler)（Apache-2.0），最新稳定版 [`v17.3.0`](https://github.com/kagkarlsson/db-scheduler/releases/tag/v17.3.0)（2026-11-29），要求 Java 17+，核心维护者为 Gustav Karlsson。
- **核心架构与并发设计（Java 嵌入式标杆）**：
  - **极致单表设计**：仅需 1 张 [`scheduled_tasks`](https://github.com/kagkarlsson/db-scheduler/blob/master/db-scheduler/src/test/resources/postgresql_tables.sql) 表（主键 `(task_name, task_instance)`，含 `task_data`、`execution_time`、`picked`、`picked_by`、`last_heartbeat`、`version`、`priority` 等列）。
  - **依赖极度干净**：源码 [`db-scheduler/pom.xml`](https://github.com/kagkarlsson/db-scheduler/blob/master/db-scheduler/pom.xml) 核实核心编译强依赖仅有 `slf4j-api`、`jspecify` 与 `cron-utils`，其余 `micrometer-core`、`jackson-*`、`gson` 全部标记为 `<optional>true</optional>`，零工具包污染。
  - **双并发抢占策略**：默认 `fetch-and-lock` 通过 `version` 乐观锁兼容一切支持标准 SQL 的关系库；现代数据库支持 `lock-and-fetch` 策略——源码核实 [`PostgreSqlJdbcCustomization.java`](https://github.com/kagkarlsson/db-scheduler/blob/master/db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/jdbc/PostgreSqlJdbcCustomization.java)、[`MySQL8JdbcCustomization.java`](https://github.com/kagkarlsson/db-scheduler/blob/master/db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/jdbc/MySQL8JdbcCustomization.java)、[`MariaDBJdbcCustomization.java`](https://github.com/kagkarlsson/db-scheduler/blob/master/db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/jdbc/MariaDBJdbcCustomization.java) 与 [`OracleJdbcCustomization.java`](https://github.com/kagkarlsson/db-scheduler/blob/master/db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/jdbc/OracleJdbcCustomization.java) 均已使用 `FOR UPDATE SKIP LOCKED`，[`MssqlJdbcCustomization.java`](https://github.com/kagkarlsson/db-scheduler/blob/master/db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/jdbc/MssqlJdbcCustomization.java) 使用 `WITH (READPAST, ROWLOCK)`。
  - **同事务入队与自愈**：官方文档 [`README.md`](https://github.com/kagkarlsson/db-scheduler/blob/master/README.md) 提供 Spring `TransactionAwareDataSourceProxy` 同事务暂存作业示例（`TransactionallyStagedJob`），并内置 `last_heartbeat` 心跳刷新与 `DeadExecutionHandler` 死任务自动接管。
- **真实短板与架构边界**：
  - **无官方控制台**：仅依赖社区第三方 [`bekk/db-scheduler-ui`](https://github.com/bekk/db-scheduler-ui)（`v5.0.0`，88 Stars），功能停留在基础任务列表、立即重跑、改期与删除，缺乏参数表单推导、动态创建任务、实时日志流与告警；
  - **无内建执行历史与日志存储**：`scheduled_tasks` 是“待执行/执行中活体队列”，一次性任务成功后行直接删除，周期任务成功后原地覆盖 `execution_time` 与 `last_success`，不留存历史运行明细与日志；
  - **仅限同库同进程执行**：假设所有任务处理逻辑在启动时通过 `TaskResolver` 静态注册于本地 JVM，原生不支持在线动态定义/启停新任务、跨服务 HTTP/RPC 派发、分片切片与 DAG 编排；
  - **触发语义与轮询限制**：官方 [`Things to note / gotchas`](https://github.com/kagkarlsson/db-scheduler/blob/master/README.md#things-to-note--gotchas) 明确说明：`RecurringTask` 仅在上次执行完毕后按当前时刻计算下一次触发时间，**不保证补齐错过的历史触发点（无完整 Misfire 策略）**；默认 `pollingInterval` 为 `10s`（需依赖 `enableImmediateExecution()` 或主动调用 `triggerCheckForDueExecutions()` 降低延迟）；
  - **信创库方言**：官方测试矩阵未涵盖达梦、人大金仓，接入需自行实现 `JdbcCustomization`（好在其扩展点设计非常干净）。

---

### 3.3 JobRunr（`v9.1.1`）

- **官方仓库与协议**：[`jobrunr/jobrunr`](https://github.com/jobrunr/jobrunr)，最新稳定版 [`v9.1.1`](https://github.com/jobrunr/jobrunr/releases/tag/v9.1.1)（2026-12-18）。
- **许可证与商业墙红线（关键风险）**：
  - **LGPL-3.0-only 传染风险**：源码 [`License.md`](https://github.com/jobrunr/jobrunr/blob/master/License.md) 明确声明采用 **LGPL v3 / Commercial 双许可**——常规闭源业务应用仅作为未修改依赖动态调用尚可合规，但**任何基于其源码修改或私有分叉的开源/商业分发都必须履行 LGPL 开源义务或购买商业授权**（“Commercial license allows you to distribute private forks and modifications”）。对追求 Apache-2.0/MIT 友好分发的嵌入式调度产品而言，直接嵌入改造 `JobRunr` 存在本质法务冲突。
  - **极高的 OSS vs Pro 商业壁垒**：据官方定价页 [`jobrunr.io/en/pricing/`](https://www.jobrunr.io/en/pricing/) 与 Pro 文档 [`jobrunr.io/en/documentation/pro/`](https://www.jobrunr.io/en/documentation/pro/)，**JobRunr Pro Business 标价 €850/月/生产集群**（初创折扣 €1,200/年），以下中大型生产高频刚需全部锁在商业版内：
    - **周期任务数量天花板**：OSS 实践上限约 **100 个周期任务**（Pro Business 提升至 5,000，Enterprise 无上限）；
    - **编排与流控全部付费**：**Batches（原子批次与任务链/工作流）**、**Priority Queues（最多 5 级优先级队列）**、**Dynamic Queues（多租户公平调度）**、**Rate Limiters & Mutexes（并发限流与互斥锁）**、**批次/队列暂停与恢复（Pause/Resume）**、**Real-time Scheduling**、**Transaction Plugin** 均为 Pro 专属；
    - **控制台企业能力付费**：**Dashboard SSO / 单用户鉴权、GDPR/HIPAA 脱敏、增强型内嵌控制台与多集群看板** 仅限 Pro/Enterprise。
- **架构与工程短板**：
  - **乐观锁高并发冲突**：源码 [`JobTable.java`](https://github.com/jobrunr/jobrunr/blob/master/core/src/main/java/org/jobrunr/storage/sql/common/JobTable.java) 核实其 SQL 存储核心更新语句为 `UPDATE jobrunr_jobs SET version = :version ... WHERE id = :id and version = :previousVersion`，未采用 `SKIP LOCKED`，多实例并发拉取易触发 `ConcurrentJobModificationException` 重试；
  - **控制台无法无缝融入宿主后台**：源码 [`JobRunrDashboardWebServer.java`](https://github.com/jobrunr/jobrunr/blob/master/core/src/main/java/org/jobrunr/dashboard/JobRunrDashboardWebServer.java) 与 [`JobRunrDashboardWebServerConfiguration.java`](https://github.com/jobrunr/jobrunr/blob/master/core/src/main/java/org/jobrunr/dashboard/JobRunrDashboardWebServerConfiguration.java) 核实 OSS 控制台基于 JDK `com.sun.net.httpserver` **独立监听 `8000` 端口**，仅提供简单 `BasicAuthenticator`，无法共享宿主 Spring MVC/WebFlux 路由、Token 鉴权与前端菜单体系；
  - **Lambda ASM 字节码分析脆弱性**：直接持久化 Java Lambda 的类名与方法签名，业务代码重构方法名或参数签名时会导致库中待执行/周期任务反序列化失败；
  - **信创数据库缺口**：[`storage/sql`](https://github.com/jobrunr/jobrunr/tree/master/core/src/main/java/org/jobrunr/storage/sql) 内置 Postgres、MySQL、MariaDB、Oracle、SQL Server、DB2、SQLite、H2，无官方达梦/人大金仓支持。

---

## 4. 第二阵营：Java 分布式调度中心派深度剖析

### 4.1 XXL-JOB（`3.5.0`）

- **官方仓库与最新状态**：[`xuxueli/xxl-job`](https://github.com/xuxueli/xxl-job)（**GPL-3.0**，30.7k Stars），最新稳定版 [`3.5.0`](https://github.com/xuxueli/xxl-job/releases/tag/3.5.0)（2026-10-09）。
  - 3.x 系列已跟进升级至 Spring Boot `4.1.1`（[`pom.xml`](https://github.com/xuxueli/xxl-job/blob/master/pom.xml)），3.5.0 新增任务管理 OpenAPI、执行器维度 `access_token` 隔离与在线管理、以及执行器 GLUE 模式开关（`xxl.job.executor.glueenabled`），修复了历史全局弱 Token 与 XSS 问题。
- **五大结构性硬伤（3.5.0 仍未根除）**：
  1. **GPL-3.0 强传染许可证**：[`LICENSE`](https://github.com/xuxueli/xxl-job/blob/master/LICENSE) 为 GNU GPL v3.0，任何将其服务端代码内嵌到闭源商业后台或基于 Apache-2.0/MIT 协议二次演进分发的行为都会触发 GPL 强传染风险；
  2. **嵌入三方管理后台阻力极大**：[`xxl-job-admin/pom.xml`](https://github.com/xuxueli/xxl-job/blob/master/xxl-job-admin/pom.xml) 核实调度中心是一个强耦合的独立 Web 应用，绑定 `spring-boot-starter-freemarker` 服务端模板与 `xxl-sso-core` / `xxl_job_user` 独立登录体系，并非可插拔 Starter。企业接入自身管理系统时，通常只能独立部署后用 `iframe` 粗暴嵌套或魔改登录拦截器；
  3. **全局单行悲观锁瓶颈**：源码 [`XxlJobLockMapper.xml`](https://github.com/xuxueli/xxl-job/blob/master/xxl-job-admin/src/main/resources/mapper/business/XxlJobLockMapper.xml) 证实 3.5.0 仍通过 `SELECT * FROM xxl_job_lock WHERE lock_name = 'schedule_lock' FOR UPDATE` 实现集群互斥。所有调度中心节点竞争同一把全局数据库行锁，多实例仅提供高可用容灾，无法线性扩展调度吞吐；
  4. **官方强绑 MySQL 单库**：官方 [`doc/db/`](https://github.com/xuxueli/xxl-job/tree/master/doc/db) 至今仅包含 1 份 MySQL 建表脚本 [`tables_xxl_job.sql`](https://github.com/xuxueli/xxl-job/blob/master/doc/db/tables_xxl_job.sql)（8 张表：`xxl_job_group`、`xxl_job_registry`、`xxl_job_info`、`xxl_job_logglue`、`xxl_job_log`、`xxl_job_log_report`、`xxl_job_lock`、`xxl_job_user`），且 `pom.xml` 直接引入 `mysql-connector-j`。适配 PostgreSQL、达梦、人大金仓等信创库只能依赖民间 Fork 或手动改造全部 MyBatis Mapper XML；
  5. **执行器本地磁盘日志（反云原生）与弱编排**：源码 [`XxlJobFileAppender.java`](https://github.com/xuxueli/xxl-job/blob/master/xxl-job-core/src/main/java/com/xxl/job/core/log/XxlJobFileAppender.java) 证实执行日志仍写入执行器本地磁盘文件，由 Admin 反向 RPC 按行拉取——在 Kubernetes Pod 重建/缩容时未持久化卷上的日志直接丢失，高频调度极易撑爆磁盘；编排侧仅有脆弱的 `childJobId` 串行触发（无上下文传参、无汇聚节点），分片仅有静态广播（无动态切片进度与单片重试）。

---

### 4.2 PowerJob（`v5.1.7`）

- **官方仓库与最新状态**：[`PowerJob/PowerJob`](https://github.com/PowerJob/PowerJob)（Apache-2.0，7.8k Stars），最新稳定版 [`v5.1.7`](https://github.com/PowerJob/PowerJob/releases/tag/v5.1.7)（2026-10-01），仍保持 Java 8 兼容基线。
- **架构演进核查**：
  - **通讯层多协议并存的过渡包袱**：因 Lightbend 变更 Akka 商业许可，源码 [`powerjob-remote/`](https://github.com/PowerJob/PowerJob/tree/master/powerjob-remote) 同时维护 `powerjob-remote-impl-akka`、`powerjob-remote-impl-http` 与基于 Netty 的 `powerjob-remote-impl-mu` 三套传输模块，[`powerjob-worker/pom.xml`](https://github.com/PowerJob/PowerJob/blob/master/powerjob-worker/pom.xml) 源码注释直言“由于 AKKA 后续收费，最终会废弃该模块，扶正 HTTP”。
  - **锁机制与持久化**：源码 [`DatabaseLockService.java`](https://github.com/PowerJob/PowerJob/blob/master/powerjob-server/powerjob-server-core/src/main/java/tech/powerjob/server/core/lock/DatabaseLockService.java) 通过向 `oms_lock` 表插入唯一锁记录并判断 `maxLockTime` 超时释放实现分布式锁，规避了长事务 `FOR UPDATE`；服务端基于 Spring Data JPA / Hibernate 映射 **14 个持久化实体**（[`remote/model`](https://github.com/PowerJob/PowerJob/tree/master/powerjob-server/powerjob-server-persistence/src/main/java/tech/powerjob/server/persistence/remote/model)，含 `AppInfoDO`、`NamespaceDO`、`PwjbUserInfoDO`、`UserRoleDO`、`Workflow*DO` 等），日志与大对象可选落盘 MongoDB GridFS、阿里云 OSS 或 AWS S3（[`powerjob-server-persistence/pom.xml`](https://github.com/PowerJob/PowerJob/blob/master/powerjob-server/powerjob-server-persistence/pom.xml)）。
- **核心短板与线上痛点**：
  - **Worker 节点内嵌 H2 数据库（极重设计）**：源码 [`powerjob-worker/pom.xml`](https://github.com/PowerJob/PowerJob/blob/master/powerjob-worker/pom.xml) 与 [`DbTaskPersistenceService.java`](https://github.com/PowerJob/PowerJob/blob/master/powerjob-worker/src/main/java/tech/powerjob/worker/persistence/DbTaskPersistenceService.java) 证实，为了支撑分布式 Map/MapReduce 拆分的子任务持久化，**每个 Worker 进程均内嵌了 `com.h2database:h2` 与 `HikariCP`**。MapReduce 执行时由某台 Worker 充当 `TaskTracker` 持久化子任务并向其他 `ProcessorTracker` 节点直连派发——这不仅带来显著的 Worker 内存/磁盘消耗与 TaskTracker 单点故障重建抖动，更在 Kubernetes、NAT 网关、跨 VPC 安全组环境下造成繁琐的 **Worker 间双向直连网络运维难题**；
  - **独立平台化与嵌入阻力**：Server + 独立 React Console + 自建应用/命名空间/用户角色体系，并非为嵌入三方业务后台设计；
  - **DAG 与 MapReduce 复杂度沉重**：工作流与分布式计算状态机横跨 Server/Worker/H2 多端，在不需要大数据离线计算的常规业务后台场景下性价比偏低，且国产信创库缺乏一等官方 DDL 校验。

---

### 4.3 SnailJob（`vsj2.0.2`）

- **官方仓库与最新状态**：[`aizuda/snail-job`](https://github.com/aizuda/snail-job)（Apache-2.0，前身为 Easy-Retry），最新稳定版 [`vsj2.0.2`](https://github.com/aizuda/snail-job/releases/tag/vsj2.0.2)（2026-07-24），官方文档 [`snailjob.opensnail.com`](https://snailjob.opensnail.com/)。
- **突出优势（值得正视的本土化标杆）**：
  - **国产信创与多库支持最为完善**：官方 [`doc/sql/`](https://github.com/aizuda/snail-job/tree/master/doc/sql) 开箱即用提供 **6 套官方建表脚本**：MySQL（`snail_job_mysql.sql`）、PostgreSQL（`snail_job_postgre.sql`）、Oracle（`snail_job_oracle.sql`）、SQL Server（`snail_job_sqlserver.sql`）、**达梦 V8（`snail_job_dm8.sql`）**与**人大金仓（`snail_job_kingbase.sql`）**；
  - **架构取舍优于 PowerJob**：采用分区分桶架构，MapReduce 子任务存储在服务端 `sj_job_task` 表，避免了 Worker 内置 H2 数据库的沉重负担；提供 Java、Go、Python 多语言原生客户端，前端基于 Vue3 SoybeanAdmin 视觉较现代。
- **真实短板与嵌入阻力**：
  - **表结构与模块高度膨胀**：实测 [`snail_job_mysql.sql`](https://github.com/aizuda/snail-job/blob/master/doc/sql/snail_job_mysql.sql) 包含高达 **23 张核心表**（将分布式重试 `sj_retry*`、死信、通知配置、命名空间、自建用户权限 `sj_system_user*`、定时任务 `sj_job*`、日志、工作流 `sj_workflow*` 全部绑定），[`snail-job-server-starter/pom.xml`](https://github.com/aizuda/snail-job/blob/master/snail-job-server-starter/pom.xml) 直接集成整套 WebMVC、UI 与重试/任务引擎，本质是重型独立中间件平台，**几乎无法轻量化嵌入业务后台**；
  - **开源版 vs PRO 版存在性能与运维分水岭**：据官方文档，开源版分布式锁依赖关系库表 `sj_distributed_lock`、日志写入关系库大表 `sj_job_log_message` 且仅支持全局日志保留天数；而高并发场景亟需的**废弃 DB 锁改用 Redis 加速、日志独立存储至 MongoDB/ES、按任务维度精细清理日志、多平台 SSO 单点登录**均划归商业 PRO 版；
  - **全面转向 gRPC 的企业接入成本**：自 `1.6.0` 下线 Netty 全面默认 gRPC 后，企业内网经过传统四/七层网关、Nginx 代理部署时需额外配置 HTTP/2 与 gRPC 透传并处理客户端 Protobuf 依赖冲突。

---

### 4.4 ElasticJob（`3.0.5`）

- **官方仓库与最新状态**：[`apache/shardingsphere-elasticjob`](https://github.com/apache/shardingsphere-elasticjob)（Apache-2.0，8.1k Stars），最新稳定版 [`3.0.5`](https://github.com/apache/shardingsphere-elasticjob/releases/tag/3.0.5)（2026-02-07；前一版本 `3.0.4` 为 2023-10，两年多间仅以 JDK 17~24 与依赖维护为主）。
- **核心架构与硬伤**：
  - **强依赖 ZooKeeper + 底层绑定 Quartz**：源码 [`pom.xml`](https://github.com/apache/shardingsphere-elasticjob/blob/master/pom.xml) 锁定 `zookeeper 3.9.5`、`curator 5.9.0` 与 `quartz 2.4.0`。虽然免去了独立调度中心进程，但迫使团队引入并维护有状态的 ZooKeeper 集群；线上遇到 JVM Full GC 或短暂网络抖动导致 ZK 临时节点会话超时时，极易引发全集群重分片（Sharding Reshuffle）风暴；
  - **功能模型单一**：长于静态分片均摊，但受底层 Quartz 制约，缺少动态一次性延迟任务、DAG 编排、在线动态参数表单与实时执行日志流；
  - **运维控制台陈旧**：独立仓库 [`apache/shardingsphere-elasticjob-ui`](https://github.com/apache/shardingsphere-elasticjob-ui) 直连 ZK 管理节点，事件追踪需额外配置 RDB 写入 `JOB_EXECUTION_LOG` 与 `JOB_STATUS_TRACE_LOG` 两张表，UI 体验与现代可观测标准相去甚远。

---

## 5. 第三阵营：跨生态现代标杆核心设计提炼

跳出传统 Java 调度生态的思维定式，Go 与云原生领域的现代标杆已将“简洁性、一致性、可嵌入性与可观测性”推向了新的工程水准：

### 5.1 River & RiverUI（Go + PostgreSQL，`v0.51.3` / `v0.23.1`）

- **官方来源**：[`riverqueue/river`](https://github.com/riverqueue/river)（MPL-2.0）、[`riverqueue/riverui`](https://github.com/riverqueue/riverui)（MPL-2.0）、官方文档 [`riverqueue.com/docs`](https://riverqueue.com/docs)。
- **最值得吸收的 4 项标杆设计**：
  1. **同事务原子入队（Transactional Enqueuing，`InsertTx`）**：作业与业务数据共享同一关系数据库，在业务事务提交时通过 `InsertTx` 原子写入作业记录——事务成功则任务必被调度，事务回滚则任务不留幽灵记录，无需额外 Outbox 守护进程即可根治“业务落库与发任务双写不一致”；
  2. **单语句 `FOR UPDATE SKIP LOCKED` + 防抖 `LISTEN/NOTIFY`**：源码 [`river_job.sql`](https://github.com/riverqueue/river/blob/master/riverdriver/riverpgxv5/internal/dbsqlc/river_job.sql) 以 `WITH locked_jobs AS (SELECT * FROM river_job ... LIMIT @max FOR UPDATE SKIP LOCKED) UPDATE river_job SET state = 'running' ...` 单 SQL 完成无阻塞并发抢占；并针对高并发下 Postgres `NOTIFY` 触发提交锁瓶颈的问题，设计了应用层防抖通知机制替代盲目高频轮询；
  3. **强类型参数契约 + 唯一键防重（Unique Jobs）+ 主动延后（Snooze）**：用强类型结构体定义作业参数，内建基于业务维度的入队去重与僵尸任务自动营救（Elector 选主巡检）；
  4. **双模可挂载控制台（`riverui`）**：源码 [`handler.go`](https://github.com/riverqueue/riverui/blob/master/handler.go) 将完整前端静态资源与管理 API 封装为标准 `http.Handler`——既能打包成独立二进制/Docker 运行，也能一行代码挂载进宿主 Web 服务子路由并直接复用宿主鉴权中间件。
- **警惕边界**：River 开源协议为弱传染 MPL-2.0，且将 Workflows（DAG）、Batches、Sequences 与持久化周期任务（Durable Periodic Jobs）划入商业 River Pro。

### 5.2 Asynq & Asynqmon（Go + Redis，`v0.26.0`）

- **官方来源**：[`hibiken/asynq`](https://github.com/hibiken/asynq)（MIT）、[`hibiken/asynqmon`](https://github.com/hibiken/asynqmon)（MIT）。
- **值得吸收的设计**：以清晰有限状态机（`Pending` / `Active` / `Scheduled` / `Retry` / `Archived` / `Completed`）配合原子操作管理任务全生命周期；提供严格/加权优先级队列与微批聚合（`GroupAggregator`）；[`asynqmon`](https://github.com/hibiken/asynqmon/blob/master/README.md) 同样坚持“既是可嵌入宿主路由的库，也是可独立部署的二进制”的双模交付理念，并原生对接 Prometheus 指标。
- **局限警示**：强依赖 Redis 无法提供业务数据库 ACID 同事务入队，且官方明确提示部分多键 Lua 脚本在 Redis Cluster 场景下受限于槽位兼容性。

### 5.3 Hatchet（Go/多语言 SDK + PostgreSQL，`v0.123.4`）

- **官方来源**：[`hatchet-dev/hatchet`](https://github.com/hatchet-dev/hatchet)（MIT）、官方文档 [`docs.hatchet.run`](https://docs.hatchet.run)。
- **值得吸收的设计**：
  1. **PostgreSQL-Centric 极简部署与冷热表物理分离**：v1 引擎重构后默认模式直接以 PostgreSQL（`SKIP LOCKED` + 时间范围/哈希分区）承担核心排队与持久化，移除对 RabbitMQ 的强制依赖（仅超高吞吐可选启用），提供单镜像 `Hatchet Lite` 零门槛自托管；并将**活跃执行热队列**与**监控/日志可观测冷表**在表结构上彻底隔离，防止海量历史查询拖垮调度抢占性能；
  2. **一等并发流控与公平队列**：支持按租户/业务 Key 定义并发上限、公平排队与去重防抖，直击传统定时框架缺乏业务级并发治理的盲区；
  3. **轻量化断点续跑（Durable Checkpointing）**：在数据库持久化步骤中间结果，故障恢复时跳过已完成步骤而非重复触发外部副作用。

### 5.4 Temporal（Go + 多存储，`v1.33.0`）

- **官方来源**：[`temporalio/temporal`](https://github.com/temporalio/temporal)（MIT）、官方文档 [`docs.temporal.io`](https://docs.temporal.io)。
- **值得吸收的概念模型**：
  1. **Schedule 与 Execution 彻底解耦**：在 Temporal 中，[`Schedule`](https://docs.temporal.io/evaluate/development-production-features/schedules) 是独立一等对象（负责触发规则、日历排除、并发策略与暂停恢复），每次触发生成独立的执行实例并沉淀完整审计记录——从根源上优于 `db-scheduler` 单表覆盖式状态；
  2. **Activity 心跳租约与精细超时**：将超时拆分为排队超时、执行超时与心跳超时（`Heartbeat Timeout`），结合主动心跳实现长耗时任务的精准存活判定与快速故障转移；
  3. **事件时间线级可观测性**：Web UI 以时间线清晰还原每次调度的入队、领锁、心跳、重试、失败堆栈与输入输出快照。
- **不可照搬之处**：Temporal 多服务架构（Frontend / History / Matching / Worker + DB + Visibility）部署极其厚重，且确定性事件重放对业务代码施加严苛编码约束，绝不适合作为可嵌入轻量组件。

---

## 6. 面向 `ateng-job` 的决策裁决参考：“纯自研 vs 复用成熟内核底座”

结合 `ateng-job` 的核心目标与红线约束——**不基于 `ateng-boot-job-local`、拒绝零散工具包污染依赖、追求在嵌入体验/可靠性/DX 上真正超越市面竞品、且满足单人 + AI Agent 长期可持续维护的高 ROI**——以下给出 4 条候选路线的客观对比：

### 6.1 路线可行性对比矩阵

| 技术路线 | 协议与商业风险 | 依赖树洁净度 | 嵌入三方后台体验 | 覆盖核心愿景能力（控制台 / 历史日志 / 同事务延迟 / 信创多库 / 可选分布式） | 单人 + AI 长期维护成本与掌控力 | 综合判定 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **基于 `Quartz` 二次封装** | Apache-2.0（安全） | 中（11 表 + 历史包袱） | 差（无 UI 需全自研，且受 `QRTZ_LOCKS` 锁瓶颈制约） | 差（表模型陈旧，扩展延迟/日志/动态参数需绕开大量旧概念） | **低性价比**：大量精力消耗在对抗历史设计与方言怪癖上 | **明确否决** |
| **基于 `JobRunr` / `XXL-JOB` / `SnailJob` / `PowerJob` 魔改** | **高危**：`JobRunr`（LGPL-3.0 + Pro 商业墙）、`XXL-JOB`（GPL-3.0）；`SnailJob`（PRO 性能墙） | 差（`PowerJob` 带 Worker H2、`SnailJob` 23 表、`XXL-JOB` 绑 FreeMarker） | 极差（均以独立平台/独立端口/自建用户权限为核心预设） | 被上游商业墙或独立平台形态锁死，无法做到轻薄嵌入 | **高负债**：追随上游大版本合并冲突极重，架构基因与目标相悖 | **明确否决** |
| **复用 `db-scheduler` 作底层内核底座（薄封装）** | Apache-2.0（安全） | **极佳**（核心仅 3 个基础依赖，零臃肿） | 良（需自建完整 REST API、管理表与前端 UI） | **局部极优、外延受阻**：极度契合同库进程内执行；但若需任务定义管理、暂停恢复、执行历史/日志、Misfire 策略或跨服务 HTTP 派发，必须在单表外维护第二套完整元数据与状态机 | **前期省力、中后期双状态同步摩擦大**：每次暂停/改期/删除/动态注册都需保证业务定义表与 `scheduled_tasks` 强一致，且受上游单维护者 API 演进牵制 | **条件可行（仅当产品明确收敛为“纯单库嵌入式后台作业”时推荐）** |
| **基于标准 JDBC 精简自研现代调度内核**（吸收 `River` + `db-scheduler` + `Hatchet` + `Temporal` 精髓） | **100% 自主 Apache-2.0/MIT** | **极佳**（仅 Spring/JDBC 底座，零杂牌工具包） | **极佳**（从第一行代码即为“宿主可嵌入 + 独立可运行”同源设计） | **全面契合**：原生解耦 Schedule/Execution/Log、原生 `SKIP LOCKED` + 乐观锁降级双策略适配含信创在内的多库、原生同事务入队与可插拔 SPI | **中期起总拥有成本最低**：现代关系型调度内核核心仅数千行高内聚代码，配合 AI Agent 编写方言测试与并发压测（Testcontainers），无上游黑盒与双状态同步债 | **强烈推荐（若定位为新一代可嵌入/可演进可视化调度平台）** |

### 6.2 对“是否复用 `db-scheduler`”的精准分界线

调研源码后需要格外清醒：**`db-scheduler` 非常优秀，但它解决的问题域比“可视化任务调度平台”窄得多**。是否复用它，直接取决于下一步产品定位裁决的结果：

- **选择复用 `db-scheduler` 的充要条件**：`ateng-job` 放弃独立的在线任务定义管理与跨服务远程执行器调度，定位收敛为“代码即定义（Code-First）的同库嵌入式作业增强套件”，仅为其补齐达梦/金仓 `JdbcCustomization`、执行历史拦截器与现代可嵌入前端看板。
- **选择精简自研内核的充要条件**：`ateng-job` 需要支持**在线启停/暂停/改期任务、Schedule 与 Execution 解耦审计、完整 Misfire 策略、按 `bizKey` 改期/取消的一次性延迟任务、执行日志追踪，以及未来不重写内核即可平滑演进至跨服务 HTTP 派发**。在这种定位下，调度核心本身（一张热抢占队列/触发器表 + 方言适配器 + 心跳租约扫描器）并不复杂，真正复杂的是状态机一致性与并发测试——把核心掌控在自己手中，反而彻底消除了与 `db-scheduler` 单表活体模型之间的阻抗失配。

### 6.3 面向后续架构拍板的五大标杆吸收清单

无论最终后端技术栈与部署拓扑如何收敛，以下 5 项经多生态验证的标杆设计应作为 `ateng-job` 架构基线：

1. **零重中间件 + 双策略并发抢占（吸收 `db-scheduler` + `River` + `Hatchet`）**：
   - 坚决不强依赖 ZooKeeper、Redis、RabbitMQ 或 Worker 内置 H2，以关系型数据库为唯一必需依赖；
   - 通过极薄的 `JdbcDialect` 抽象，在 PostgreSQL / MySQL 8+ / MariaDB / Oracle / 达梦 DM8 / 人大金仓等支持行锁跳过的库上采用 **`FOR UPDATE SKIP LOCKED`**（SQL Server 用 `UPDLOCK, READPAST`）实现零阻塞高并发抢占，其余方言自动降级为 `version` CAS 乐观锁；
   - 坚持 **热调度表与冷历史/日志表物理分离**，避免百万级历史记录拖慢调度扫描索引。
2. **领域模型解耦 + 同事务入队（吸收 `Temporal` + `River`）**：
   - 严格区分 **调度定义（Schedule/Job Definition）** 与 **执行实例（Execution/Run）**，天然支撑暂停/恢复、业务日历、单次手动触发、历史回溯与失败重跑；
   - 提供与宿主事务绑定的**同事务一次性延迟任务入队（`InsertTx` 语义）**及基于 `bizKey` 的幂等去重、改期与取消能力——这是直击传统 Java 调度框架（XXL-JOB/Quartz）最痛的业务级差异化亮点。
3. **双模无状态可嵌入交付（吸收 `RiverUI` + `Asynqmon`，反鉴 `XXL-JOB` + `JobRunr`）**：
   - 拒绝独立端口 `HttpServer`（`JobRunr`）与独立登录体系（`XXL-JOB` / `PowerJob` / `SnailJob`），所有管理 API 与前端静态资源应能直接挂载进宿主业务系统的 HTTP 路由与权限拦截链路，鉴权通过极薄 SPI 委派宿主，**绝不自建用户与 RBAC 表**。
4. **云原生可插拔日志与结构化可观测（吸收 `Hatchet` + `Temporal`，反鉴 `XXL-JOB` + `SnailJob`）**：
   - 严禁依赖执行器本地磁盘文件存储日志（规避 K8s 销毁丢日志与磁盘打满风险）；
   - 通过极薄的 **Log Storage SPI** 解耦日志落盘（默认轻量 DB/裁剪策略，高吞吐可外接对象存储/ES），控制台通过 SSE 推送实时日志流，并原生输出 Micrometer / OpenTelemetry 指标。
5. **严守复杂度红线（反鉴 `PowerJob` + `SnailJob`）**：
   - 避免 V1 阶段引入 Worker 间直连 RPC、嵌入式 H2 或大而全的分布式重试/多租户商业平台包袱；切片与轻量 DAG（如纳入规划）应坚持**控制面无状态 + 服务端集中状态表驱动**，确保单人 + AI Agent 可长期以高测试覆盖率稳健迭代。

---

## 7. 一手权威参考来源索引

1. **Quartz**：GitHub 官方仓库 [`quartz-scheduler/quartz`](https://github.com/quartz-scheduler/quartz)、[`v2.5.2` Release](https://github.com/quartz-scheduler/quartz/releases/tag/v2.5.2)、[`StdRowLockSemaphore.java`](https://github.com/quartz-scheduler/quartz/blob/main/quartz/src/main/java/org/quartz/impl/jdbcjobstore/StdRowLockSemaphore.java)、[`jdbcjobstore` 建表脚本目录](https://github.com/quartz-scheduler/quartz/tree/main/quartz/src/main/resources/org/quartz/impl/jdbcjobstore)。
2. **db-scheduler**：GitHub 官方仓库 [`kagkarlsson/db-scheduler`](https://github.com/kagkarlsson/db-scheduler)、[`v17.3.0` Release](https://github.com/kagkarlsson/db-scheduler/releases/tag/v17.3.0)、[`README.md`](https://github.com/kagkarlsson/db-scheduler/blob/master/README.md)、[`jdbc` 方言源码目录](https://github.com/kagkarlsson/db-scheduler/tree/master/db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/jdbc)、[`db-scheduler/pom.xml`](https://github.com/kagkarlsson/db-scheduler/blob/master/db-scheduler/pom.xml)；社区 UI [`bekk/db-scheduler-ui`](https://github.com/bekk/db-scheduler-ui)。
3. **JobRunr**：GitHub 官方仓库 [`jobrunr/jobrunr`](https://github.com/jobrunr/jobrunr)、[`v9.1.1` Release](https://github.com/jobrunr/jobrunr/releases/tag/v9.1.1)、[`License.md`](https://github.com/jobrunr/jobrunr/blob/master/License.md)、[`JobTable.java`](https://github.com/jobrunr/jobrunr/blob/master/core/src/main/java/org/jobrunr/storage/sql/common/JobTable.java)、[`JobRunrDashboardWebServer.java`](https://github.com/jobrunr/jobrunr/blob/master/core/src/main/java/org/jobrunr/dashboard/JobRunrDashboardWebServer.java)、官方定价与商业对比 [`jobrunr.io/en/pricing/`](https://www.jobrunr.io/en/pricing/)、Pro 文档 [`jobrunr.io/en/documentation/pro/`](https://www.jobrunr.io/en/documentation/pro/)。
4. **XXL-JOB**：GitHub 官方仓库 [`xuxueli/xxl-job`](https://github.com/xuxueli/xxl-job)、[`3.5.0` Release](https://github.com/xuxueli/xxl-job/releases/tag/3.5.0)、[`LICENSE` (GPL-3.0)](https://github.com/xuxueli/xxl-job/blob/master/LICENSE)、[`tables_xxl_job.sql`](https://github.com/xuxueli/xxl-job/blob/master/doc/db/tables_xxl_job.sql)、[`XxlJobLockMapper.xml`](https://github.com/xuxueli/xxl-job/blob/master/xxl-job-admin/src/main/resources/mapper/business/XxlJobLockMapper.xml)、[`XxlJobFileAppender.java`](https://github.com/xuxueli/xxl-job/blob/master/xxl-job-core/src/main/java/com/xxl/job/core/log/XxlJobFileAppender.java)、官方文档 [`xuxueli.com/xxl-job/`](https://www.xuxueli.com/xxl-job/)。
5. **PowerJob**：GitHub 官方仓库 [`PowerJob/PowerJob`](https://github.com/PowerJob/PowerJob)、[`v5.1.7` Release](https://github.com/PowerJob/PowerJob/releases/tag/v5.1.7)、[`powerjob-worker/pom.xml`](https://github.com/PowerJob/PowerJob/blob/master/powerjob-worker/pom.xml)、[`DbTaskPersistenceService.java`](https://github.com/PowerJob/PowerJob/blob/master/powerjob-worker/src/main/java/tech/powerjob/worker/persistence/DbTaskPersistenceService.java)、[`DatabaseLockService.java`](https://github.com/PowerJob/PowerJob/blob/master/powerjob-server/powerjob-server-core/src/main/java/tech/powerjob/server/core/lock/DatabaseLockService.java)、[`powerjob-server-persistence/pom.xml`](https://github.com/PowerJob/PowerJob/blob/master/powerjob-server/powerjob-server-persistence/pom.xml)。
6. **SnailJob**：GitHub 官方仓库 [`aizuda/snail-job`](https://github.com/aizuda/snail-job)、[`vsj2.0.2` Release](https://github.com/aizuda/snail-job/releases/tag/vsj2.0.2)、[`doc/sql/` 多库建表脚本](https://github.com/aizuda/snail-job/tree/master/doc/sql)、[`snail-job-server-starter/pom.xml`](https://github.com/aizuda/snail-job/blob/master/snail-job-server-starter/pom.xml)、官方文档 [`snailjob.opensnail.com`](https://snailjob.opensnail.com/)。
7. **ElasticJob**：GitHub 官方仓库 [`apache/shardingsphere-elasticjob`](https://github.com/apache/shardingsphere-elasticjob)、[`3.0.5` Release](https://github.com/apache/shardingsphere-elasticjob/releases/tag/3.0.5)、[`pom.xml`](https://github.com/apache/shardingsphere-elasticjob/blob/master/pom.xml)、控制台仓库 [`apache/shardingsphere-elasticjob-ui`](https://github.com/apache/shardingsphere-elasticjob-ui)、官方文档 [`shardingsphere.apache.org/elasticjob/`](https://shardingsphere.apache.org/elasticjob/)。
8. **River & RiverUI**：GitHub 官方仓库 [`riverqueue/river`](https://github.com/riverqueue/river)、[`river_job.sql`](https://github.com/riverqueue/river/blob/master/riverdriver/riverpgxv5/internal/dbsqlc/river_job.sql)、[`riverqueue/riverui`](https://github.com/riverqueue/riverui)、[`handler.go`](https://github.com/riverqueue/riverui/blob/master/handler.go)、官方文档 [`riverqueue.com/docs`](https://riverqueue.com/docs)。
9. **Asynq & Asynqmon**：GitHub 官方仓库 [`hibiken/asynq`](https://github.com/hibiken/asynq)、[`hibiken/asynqmon`](https://github.com/hibiken/asynqmon)。
10. **Hatchet**：GitHub 官方仓库 [`hatchet-dev/hatchet`](https://github.com/hatchet-dev/hatchet)、官方文档 [`docs.hatchet.run`](https://docs.hatchet.run)。
11. **Temporal**：GitHub 官方仓库 [`temporalio/temporal`](https://github.com/temporalio/temporal)、官方文档 [`docs.temporal.io`](https://docs.temporal.io)、Schedules 文档 [`docs.temporal.io/evaluate/development-production-features/schedules`](https://docs.temporal.io/evaluate/development-production-features/schedules)。
