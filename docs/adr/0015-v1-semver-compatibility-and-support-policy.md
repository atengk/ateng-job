---
status: accepted
date: 2027-01-01
---

# ADR-0015：`1.x` 语义化版本、白名单式兼容性契约与运行基线支持策略

`ateng-job` 已完成 M1（嵌入式核心闭环）、M2（跨库分布式中心与云原生插件）与 M3（动态切片、轻量工作流 DAG 与企业级日志/表达式插件）全部既定里程碑及生产安全加固，正式从 `0.x` 孵化演进阶段迈入首个生产主版本 **`v1.0.0` GA**。为在给予生产用户清晰的 `1.x` 稳定升级保障的同时，避免把尚未拆分 `internal` 子包的底层实现细节焊死而丧失架构演进能力，我们正式确立以下五项不可逆契约：

1. **白名单式三层兼容性分级（严守 SemVer `1.x` 稳定面，免锁内部实现类）**：
   - **严格 SemVer `1.x` 稳定公开契约（整个 `1.x` 主周期保持源码、二进制与协议向后兼容）**：
     - `ateng-job-core` 全部公开模型、枚举、注解与核心编程/扩展 SPI（含 `@AtengJob`、`JobHandler`、`ShardingJobHandler`、`JobContext`、`JobResult`、`JobClient`、`WorkflowClient`、`AtengJobMode` 及四大插件接缝 `ExecutionTransport`、`ScheduleWakeupNotifier`、`JobLogStore`、`ExecutionEventSink` 与 `SearchableJobLogStore`）；
     - `ateng-job-storage-jdbc` 公开扩展入口（`SqlDialect`、`AbstractAnsiSqlDialect`、`SqlDialectProvider`、`ConnectionProvider`、`ThreadBoundConnectionProvider`、`SchemaMigrator`、`SchemaDdlExporter`）；
     - `ateng-job-engine` 公开嵌入式装配入口（`JobEngine`、`JobEngineConfig`）；
     - `ateng-job-admin-api` 公开安全与多租户扩展 SPI（`AtengJobAuthProvider`、`TenantScopeResolver`、`JobPermission`、`AdminPrincipal`）及控制面 REST/SSE `/api/v1/*` 契约与 RFC 9457 错误码语义；
     - `ateng-job-transport-http` 与 `ateng-job-server` 之间的 `/internal/worker/*` 跨库传输协议与签名鉴权规范；
     - Spring Boot Starter 与独立服务端公开配置键（`ateng.job.*`、`ATENG_JOB_*` 环境变量及 Helm `values.yaml` 既有配置路径）；
     - 前端免登嵌入包 `@atengk/job-embed` 的 ESM/CJS/IIFE 公开导出与 `postMessage` 握手协议；
     - 数据库 Schema 契约（`V001`–`V003` 核心 12 表与独立服务端可选 `SERVER_AUTH_V001` 单表在 `1.x` 内仅允许向前增量平滑迁移，绝不删除或收缩既有列与语义约束）。
   - **内部实现面（可演进，不提供源码或二进制强兼容承诺）**：
     - 尽管当前包结构为保持 `0.3.x → 1.0.0` 零破坏升级未强制迁移至 `internal` 子包，各具体 `Jdbc*Store`/`Jdbc*Repository` 实现类、引擎内部调度循环/协调器/状态机实现类、Spring `*AutoConfiguration` 内部装配类、控制面 Web Controller/Service 具体实现类以及插件内部客户端包装类均视为框架内部实现，业务工程不得直接继承或耦合其内部构造方法与内部方法签名。
   - **废弃与移除周期**：
     - 稳定公开契约如因架构演进需要调整，在 `1.x` 周期内必须先通过 `@Deprecated(since = "1.x.y", forRemoval = true)` 标注并在发布说明中给出替代路径，且**至少保留至下一个主版本（`2.0.0`）方可移除**；绝不在 `1.x` 小版本或补丁版本静默删除或破坏性变更稳定公开 API。

2. **Java 与 Spring Boot 运行基线支持边界**：
   - **JDK 基线**：整个 `1.x` 周期坚持 **JDK 17 LTS** 最低编译与运行兼容，并持续以 CI 矩阵保障 **JDK 21 / JDK 25 虚拟线程**一等兼容（遵守 [ADR-0006](./0006-frameworks-middleware-plugins-and-virtual-threads.md) 无 Pinning 约束）。
   - **Spring Boot 基线**：现有 `ateng-job-spring-boot-starter` 与 `ateng-job-worker-spring-boot-starter` 在整个 `1.x` 周期保持 **Spring Boot 3.3–3.5.x**（Spring Framework 6 / Jackson 2）兼容。
   - **Spring Boot 4.0（Jackson 3）演进策略**：依托 [ADR-0002](./0002-backend-tech-stack-and-dependency-governance.md) 零污染纯 Java 内核红线，未来适配 Spring Boot 4.0 时通过新增独立薄 Starter 模块（如 `ateng-job-spring-boot4-starter` / `ateng-job-worker-spring-boot4-starter`）或在 `2.0.0` 主版本承接，绝不在 `1.x` 中强行拉升现有 Starter 的主框架依赖破坏 Spring Boot 3.x 用户。

3. **安全与缺陷维护窗口**：
   - 遵循单主干精简维护原则（对齐 [SECURITY.md](../../SECURITY.md)）：仅对 `main` 分支与最新发布的 `1.x` 小版本提供缺陷修复与安全补丁，不长期分叉维护多条历史小版本 LTS 分支；高危安全修复通过最新补丁版本（Patch Release）快速交付。

4. **全渠道版本强对齐与多级镜像 Tag 约定**：
   - 每次正式发版统一对齐 Maven Central（21 模块）、npm `@atengk/job-embed`、GitHub Release Fat Jar、GHCR / 阿里云 ACR 容器镜像与 GHCR Helm OCI Chart 版本号；
   - 正式版容器镜像同步推送四级 SemVer Tag（`:<major>.<minor>.<patch>`、`:<major>.<minor>`、`:<major>` 与 `:latest`），预发版（`-rc.x` 等）仅推送完整预发版本 Tag，绝不覆写任何浮动稳定标签。

5. **`0.3.x → 1.0.0` 安全收紧的显式收官声明**：
   - 迈入 `v1.0.0` 是从 `0.x` 进入 `1.x` 稳定周期的最后一次默认行为收紧窗口；除已合入并记录于 [ADR-0011](./0011-m2-broadcast-calendar-revision-and-http-job-contracts.md) 的 `HttpJob` 环境变量前缀白名单（默认仅放行 `ATENG_JOB_HTTP_SECRET_`）及低权限禁覆写参数护栏外，不再引入其他破坏性变更，确保 `0.3.x` 用户零 DDL 改动平滑升级至 `1.0.0`。

## Considered Options

- **为 `v1.0.0` 执行大规模包重构，将所有内部类迁入 `*.internal.*` 子包**：已被否决。虽然能在包名层面直观区分公开与内部类，但会在 `0.3.x → 1.0.0` 引入广泛源码破坏且增加不必要的回归风险；采用白名单契约文档化分级，既零破坏完成 `v1.0.0` 升级，又为后续演进留出安全空间。
- **笼统承诺所有 `public` 类与方法在 `1.x` 绝对二进制兼容**：已被否决。Java 模块在未启用 JPMS 强封装时大量内部协作类需跨包可见而声明为 `public`，将其全部焊死会严重阻碍 `1.x` 内部性能优化与新方言/编排迭代。
- **同时长期维护多条 `1.0.x` / `1.1.x` / `1.2.x` 历史补丁分支**：已被否决。对开源核心维护团队而言多分支回移成本极高且易引入回归；坚持严格 `1.x` 向后兼容后，用户直接平滑升级至最新 `1.x` 小版本即可零痛感获得修复与安全补丁。

## Consequences

- **发版门禁前移**：为确保正式发版全渠道一次通过，`maven-javadoc-plugin`（`failOnError=true`）校验前移至发版前置门禁 `gate-test`，避免创建 Git Tag 后才在 Maven Central 阶段因文档注释问题中断发布。
- **官网与升级指南配套义务**：官方文档站同步新增「版本兼容性与支持策略」与「从 `0.3.x` 升级至 `1.0.0`」指南，将白名单稳定面、废弃周期、JDK/Spring Boot 支持矩阵与 `HttpJob` 升级注意事项公开透明化。
- **后续 PR 评审硬准则**：所有合入 `1.x` 的 PR 若触及白名单稳定面，须通过向后兼容性核对；新增内部协作类优先控制包可见性或显式置于内部子包中。
