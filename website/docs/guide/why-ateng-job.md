# 为什么选择 AtengJob

> **场景痛点**：在 Java 生态中，团队想落地可靠的可视化定时与延迟任务，往往被迫在“无 UI、无历史日志的轻量嵌入库”与“强绑独立进程、自带 RBAC 表或核心能力受限的重型调度中心”之间二选一。

AtengJob 的核心定位是：**嵌入式极简起步、插件化云原生升维**。它默认仅需单个关系数据库即可在业务进程内完整投产，并在不推倒重写的前提下，通过四大一等插件接缝演进为跨库微服务分布式调度中心。

## 主流任务调度框架全景对比

> 以下事实整理自仓库内的一手源码与架构调研 [市面主流任务调度框架全景剖析](https://github.com/atengk/ateng-job/blob/main/docs/research/scheduler-frameworks-landscape.md)（调研基准日期：2026-12-27）。

### 核心架构、存储与协议对比

| 框架（基准版本） | 定位阵营 | 协议 / 版本分层 | 核心存储与表数 | 并发抢占 / 锁机制 |
| :--- | :--- | :--- | :--- | :--- |
| **AtengJob** `1.0.0` GA（M1 + M2 + M3） | 嵌入式起步 + 跨库零 DB 分布式编排中心 | Apache-2.0（全功能单版） | 仅 RDBMS，**12 张核心表**（纯嵌入式零新增；独立态按需可选 `SERVER_AUTH_V001` 无用户令牌单表；可选 Redis/Loki/S3/ES/ClickHouse/MQ/CEL 插件） | `FOR UPDATE SKIP LOCKED` / ANSI CAS |
| **Quartz** `v2.5.2` | Java 嵌入式 | Apache-2.0 | RDBMS，11 张 `QRTZ_*` | `QRTZ_LOCKS` 全局悲观行锁 |
| **db-scheduler** `v17.3.0` | Java 嵌入式 | Apache-2.0 | RDBMS，1 张表 | `SKIP LOCKED` / 乐观锁 |
| **JobRunr** `v9.1.1` | Java 嵌入式 | LGPL-3.0 / 付费 Pro | RDBMS / Mongo / Redis，4~5 张表 | 乐观锁 `version` CAS |
| **XXL-JOB** `3.5.0` | Java 独立中心 | GPL-3.0 | MySQL，8 张表 | `xxl_job_lock` 单行悲观锁 |
| **PowerJob** `v5.1.7` | Java 独立中心 | Apache-2.0 | RDBMS + **Worker 内置 H2**，14 张表 | `oms_lock` 唯一键超时锁 |
| **SnailJob** `vsj2.0.2` | Java 独立中心 | Apache-2.0 / 付费 PRO | RDBMS（PRO 换 Redis），23 张表 | 分桶 + 分布式锁表 |
| **ElasticJob** `3.0.5` | Java 去中心化 | Apache-2.0 | **强制 ZooKeeper**，0 张（追踪 2 张） | ZK 选主 + 底层 Quartz |

### 多库信创与嵌入三方后台体验

| 框架 | 多库与信创支持 | 控制台与日志形态 | 嵌入三方后台体验 |
| :--- | :--- | :--- | :--- |
| **AtengJob** | 8 套内置方言（含达梦 DM8、人大金仓）+ `ansi` / SPI 扩展 | 单 Jar 内置 React 19 SPA（含 `@xyflow/react` 懒加载画布）+ JDBC/Loki/S3/ES/ClickHouse 日志与全局检索 | `@atengk/job-embed` 免登 `iframe` + 零表权限委派 |
| **Quartz** | 多方言需配 Delegate | 无官方 UI，无执行历史与实时日志 | 无内置控制台，需完全自研 |
| **db-scheduler** | 主流库（信创需自定义） | 无官方 UI，不留执行历史与日志 | 无内置控制台，适合纯后台队列 |
| **JobRunr** | 主流库（无官方信创） | OSS 绑定独立 `8000` 端口看板 | SSO 与嵌入能力仅付费 Pro 版提供 |
| **XXL-JOB** | **官方仅 MySQL** | 独立 FreeMarker 管理台 + 执行器本地磁盘日志 | 独立进程 + `xxl-sso` 与自建账号表 |
| **PowerJob** | JPA 适配主流库 | 独立 Server 控制台 + 内置存储 | 独立 Server + 自建 RBAC / Namespace |
| **SnailJob** | 内置 6 库（含 DM8 / 人大金仓） | 独立管控平台 | 独立平台较重，部分高并发能力归付费 PRO |
| **ElasticJob** | 强绑 ZooKeeper | 独立 UI 直连 ZK，无延迟任务 | 独立运维面板，非业务内嵌形态 |

## 四大核心工程优势

1. **零额外进程、零重中间件起步**：无需单独运维调度中心、Redis 或 ZooKeeper，直接复用宿主业务关系数据库和 Spring `@Transactional` 事务即可完成 `CRON` / `FIXED_RATE` / `FIXED_DELAY` / `MANUAL` 与同事务延迟任务 `ONE_SHOT` 闭环，并可通过 `JobClient` 在业务代码中动态增删改启停定时任务。
2. **彻底告别“双写不一致”与本地磁盘日志**：`TransactionalEnqueue` 让业务落库与延迟任务入队原子同提交/同回滚；执行日志通过 `JobLogStore` 脱离执行器本地磁盘并内置 50,000 行截断护栏，Pod 重建零丢日志。
3. **企业级嵌入与独立部署双模零摩擦**：全平台永不自建用户表与角色 RBAC 表。嵌入式严格维持 12 张核心表零新增，通过 6 项固定语义权限原子与 `allowedWorkerGroups` 委派宿主 Spring Security / Sa-Token / Shiro 裁决；独立 `ateng-job-server` 提供五态轻鉴权——`NONE`（本地评估）、`STATIC_TOKEN`（纯无表）、`ACCESS_TOKEN`（按需附加专属单表 `ateng_job_access_token`，支持免重启签发 `ajk_` 令牌、只读/工作组裁剪与多副本 0 秒吊销）、`TRUSTED_HEADER` 企业 SSO 网关信任头与 `TRUSTED_HEADER_OR_ACCESS_TOKEN` 双通道复合模式；一套静态前端产物同时服务单 Jar 内置 SPA 与免登 `iframe` 安全嵌入。
4. **纯 Java 17 零污染内核 + 插件化云原生升维**：内核层（`core` / `storage-jdbc` / `engine`）仅依赖 JDK 17 标准库与 `slf4j-api`，全仓通过 Maven Enforcer 拦截零散工具包与重型 ORM；所有阻塞 I/O 临界区均使用 `ReentrantLock` 与 `Semaphore` 背压，原生兼容 JDK 21 / JDK 25 虚拟线程；业务规模扩大后可零代码改动挂载跨库零 DB Worker、Redis 无状态唤醒、Loki/S3/ES/ClickHouse 日志、4 类旁路事件及 `cel-java` 沙箱插件，并原生提供 `DynamicSharding` 动态切片与轻量 `WorkflowDag` 断点续跑。

<DocShot
  src="/images/charts/ateng-job-evolution-card.png"
  alt="AtengJob 从嵌入式极简起步到云原生分布式编排中心演进全景"
  caption="图：AtengJob 演进全景——小可单库嵌入 30 秒投产，大可沿四大一等接缝零重构升维至跨库云原生分布式编排中心"
/>

## 什么场景不适合 AtengJob？

保持工程诚实同样重要：

- 如果你只需要单服务内的极简后台排队，且**完全不需要可视化控制台、执行历史、实时日志与在线启停**，直接采用 [`db-scheduler`](https://github.com/kagkarlsson/db-scheduler) 会更轻量；
- 如果你需要**人工审批流、会签加签、BPMN 2.0 业务流程引擎或在线动态热编译脚本（GLUE）**，这属于 AtengJob 永久不做的高危/非目标边界；
- 如果你需要**超大规模分布式流批计算引擎（如 Spark / Flink 级 Shuffle）**，应使用专业大数据计算框架；而面向企业日常百万级批处理的 [动态切片 `DynamicSharding`](./dynamic-sharding.md) 与任务级 [轻量工作流 `WorkflowDag`](./workflow-dag.md) 均已自 **M3 (`0.3.0`)** 起全量交付（**`1.0.0` GA** 稳定可用），详见 [核心概念与架构原理](./concepts.md)。
