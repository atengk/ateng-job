---
status: accepted
date: 2026-12-28
---

# ADR-0009：二维隔离边界（拒绝 `Namespace`）、三层数据库方言扩展、内核动态编排与独立控制台解锁约束

在完成 M1 首版嵌入式闭环与控制面交付后，针对企业生产落地中集中暴露的四类架构边界问题——是否引入第三层 `Namespace` 概念、8 种内置数据库之外的异构/协议兼容库如何接入、业务代码动态管理定时任务如何与控制面共享语义，以及独立部署控制台遇 `401` 时的前端认证解锁边界——我们做出以下四项不可逆核心裁决：

1. **坚持 `TenantScope × WorkerGroup` 二维逻辑隔离模型，永久拒绝引入第三层 `Namespace`**：
   - 环境隔离（`dev` / `staging` / `prod`）必须通过物理数据库实例或独立数据库 Schema 实现硬隔离，而非在同一套表内叠加逻辑 `namespace_id` 列；
   - 业务多租户与平台级全局任务由 `TenantScope`（单租户缺省 `default`、租户专属域 `<tenantId>`、平台全局域 `global`）承担；应用代码集与部门数据域权限隔离由 `WorkerGroup` 承担；
   - 不在 6 张 `ateng_job_*` 表中新增 `namespace_id` 列，不在 HTTP 控制面新增额外命名空间请求头，也不在控制台引入第三维筛选器，避免与 `TenantScope` 产生语义重叠与权限组合爆炸。
2. **三层数据库方言扩展体系 + 未知库快速失败 + 开发者完整扩展口子**：
   - 保持内置 8 套经实测验证的官方方言（PostgreSQL / MySQL 8+ / MariaDB 走 `FOR UPDATE SKIP LOCKED` 快路径；达梦 DM8 / 人大金仓 KingbaseES / Oracle / H2 / SQLite 走 ANSI 乐观锁 CAS 降级）；
   - 通过 `ateng.job.storage.dialect`（默认 `auto`，独立服务端对应 `ATENG_JOB_STORAGE_DIALECT`）建立三层接入路径：① 自动识别或显式指定内置 8 库及协议兼容方言（如 OceanBase MySQL / TiDB / PolarDB-X 指定 `mysql`，GaussDB / openGauss / CockroachDB 指定 `postgresql`，OceanBase Oracle 模式指定 `oracle`）；② 显式指定内置 `ansi` 通用标准 SQL 方言（`AnsiSqlDialect` + `ansi/V001` 骨架 DDL）；③ 面向完全异构数据库开放开发者扩展口子：继承 `AbstractAnsiSqlDialect`（支持覆写 `applyLimit` / `applyPage` / `bindPageParams` / `loadDdlScript` 等钩子），通过 Spring `@Bean SqlDialect` 或标准 `ServiceLoader` SPI（`SqlDialectProvider` 打包为独立 JAR 放入类路径或 `ateng-job-server` 的 `./drivers` 目录）注册并按优先级参与探测、迁移与 `SchemaDdlExporter` 导出；
   - `auto` 探测遇到未知数据库时**严禁静默降级**，必须快速失败并输出实测 JDBC 产品名、版本号与上述三种可操作接入方案，防止将方言不兼容隐患带入运行期。
3. **内核下沉 `JobDefinition` 动态管控、`DefinitionSource.API` 与全链路策略/列宽收敛**：
   - 将 `JobDefinition` 的新建、触发配置归一化、`nextFireAt` 重算、乐观锁更新、幂等 `saveOrUpdate`、启停、无活跃执行保护删除、手动触发、不可变重跑与 6 位 Cron 预演下沉至纯 Java 内核 `JobDefinitionLifecycleCoordinator` 与 `JobClient`（配套流式 Builder 请求模型与缺省租户重载），并新增 `DefinitionSource.API` 区分代码建档（`CODE`）、控制台操作（`CONSOLE`）与业务代码动态注册（`API`）；HTTP 控制面 `AdminControlPlaneService` 统一委托 `JobClient`，确保编程 API 与 REST API 共用单一事实逻辑；
   - 全链路（`JobHandler`、`@AtengJob`、编程式 `JobClient` 与控制面新建定义）缺省策略统一收敛为 `OverlappingPolicy.SKIP` 与 `retryBackoffMs = 5_000L`；`@AtengJob#workerGroup` 默认值改为 `""`，未显式声明时自动继承全局 `ateng.job.worker-group`（进而兜底 `default`），修复单库多应用组配置下注解与工作组脱节的隐患；
   - 在全部写入口（纯 Java `JobHandler` 建档、`@AtengJob` 注册、`JobClient` 编程调用与控制面 REST 接口）通过 `JobInputValidator` 统一执行与物理表列宽一致的前置校验及 JSON 合法性校验，非法输入在写库前即返回 `JobValidationException`（`IllegalArgumentException` 子类）并由控制面映射为 RFC 9457 `400 INVALID_ARGUMENT` / `INVALID_PARAMS_JSON`。
4. **独立控制台零表内存优先认证解锁边界与嵌入态存储红线**：
   - 坚守 [ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md) 与 [ADR-0008](./0008-storage-schema-clock-and-auth-invariants.md) 零自建用户/RBAC 表原则，不为独立 `ateng-job-server` 引入账号体系或数据库密码表（独立服务端按需启用专属单表无用户 `AccessToken` 托管与管理菜单的边界修订见 [ADR-0014](./0014-server-managed-access-tokens-and-zero-user-boundary.md)）；
   - 非嵌入独立访问态下，当 `/bootstrap` 返回 `401` 时渲染「访问令牌解锁页」供运维输入 `Bearer Token` 实时校验进入：默认仅驻留前端内存闭包（`localStorage` 与 `sessionStorage` 均为空）；仅提供默认**不勾选**的“仅在当前标签页记住”选项将令牌写入当前标签页 `sessionStorage`，顶栏提供「退出/切换令牌」一键彻底清空并退回解锁页；
   - 严禁在任何模式下将令牌写入 `localStorage` 或 Cookie；处于 `?embed=1` 免登嵌入态时，严禁渲染独立解锁页且严禁读写 `sessionStorage` / `localStorage`。

## Considered Options

- **新增第三层 `Namespace` 概念（仿 PowerJob / SnailJob）**：已被否决。引入 `namespace_id` 会与 `TenantScope` 和 `WorkerGroup` 在租户、部门、环境维度上产生严重概念重叠，增加每张表的联合唯一键复杂度与控制台筛选负担；环境隔离本应由物理库或独立 Schema 承担，而非混表逻辑字段。
- **遇到未知数据库时在 `auto` 模式下自动静默降级为 `ansi` 方言**：已被否决。不同异构数据库在分页语法、唯一键 SQLState 与大文本绑定上存在细微差异，静默降级会让问题延迟到高并发认领或生产扩容阶段才暴露；改为显式快速失败 + 清晰指引 + 可显式选择 `ansi`/兼容方言/SPI 扩展，把不确定性收敛在启动期。
- **仅在 HTTP 控制面实现动态任务管理，业务代码通过 HTTP 回环调用自身**：已被否决。在嵌入式架构下，业务代码与引擎同进程且共享事务上下文，绕行 HTTP 既带来额外网络与鉴权开销，又无法复用纯 Java 零 Spring 内核能力；将编排下沉内核并由 `JobClient` 与控制面共用单一真源更简洁可靠。
- **在独立态控制台将访问令牌持久化至 `localStorage` 或为 `ateng-job-server` 增加内置账号登录表**：已被否决。`localStorage` 跨标签页长期落盘会显著放大 XSS 令牌窃取半径；内建账号表违背零表权限委派基线，且在企业环境中远不如前置 Nginx / OAuth2 Proxy `TRUSTED_HEADER` 与统一 SSO 安全易运维。

## Consequences

- **物理表结构保持 `V001` 兼容**：`ateng_job_definition.source` 已为 `VARCHAR(32)`，新增 `DefinitionSource.API` 与上述全部加固无需变更表结构或新增迁移版本脚本。
- **全链路默认策略收敛**：未显式声明 `overlappingPolicy` 的 `@AtengJob` 与 `JobHandler` 首次建档默认为 `SKIP`（已持久化定义遵循 DB-Wins 不受影响）；未显式写 `workerGroup` 的 `@AtengJob` 自动跟随 `ateng.job.worker-group`，显著降低多应用共享库部署误配率。
- **多库接入与运维可预测性增强**：协议兼容库可通过单一配置项零代码接入，标准 SQL 库可显式启用 `ansi` 并导出骨架 DDL，完全异构库具备完整编译期与运行期 SPI 扩展通道；同时独立部署可通过 `STATIC_TOKEN` + 解锁页或 `TRUSTED_HEADER` 网关零表投产。
