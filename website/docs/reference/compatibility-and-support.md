# 版本兼容性与支持策略

> **场景痛点**：团队在生产核心链路引入任务调度平台时，最担心小版本升级破坏既有任务签名、数据库表结构或监控集成，或者不清楚 JDK、Spring Boot 升级窗口与长期维护口径。本页明确 AtengJob 自 **`v1.0.0` GA** 起确立的 `1.x` 语义化版本兼容边界、废弃周期、运行基线矩阵与安全补丁策略（架构决策依据见 [ADR-0015](https://github.com/atengk/ateng-job/blob/main/docs/adr/0015-v1-semver-compatibility-and-support-policy.md)）。

---

## 一、`1.x` 白名单式兼容性契约（SemVer 2.0）

AtengJob 遵循 [Semantic Versioning 2.0.0](https://semver.org/)（`MAJOR.MINOR.PATCH`）。为同时兼顾生产用户升级零破坏与框架内部持续优化，对外公开契约与框架内部实现按三层边界划分：

### 1. 严格向后兼容的稳定公开面（整个 `1.x` 周期）

以下模块入口、协议与契约在 `1.0.0 → 1.x.y` 升级中保持源码、二进制与线协议向后兼容：

| 契约维度 | 稳定公开范围 | 兼容保障 |
| :--- | :--- | :--- |
| **Java 核心契约（`ateng-job-core`）** | `@AtengJob`、`JobHandler`、`ShardingJobHandler`、`JobContext`、`JobResult`、`JobClient`、`WorkflowClient`、`AtengJobMode`，以及四大插件接缝 `ExecutionTransport`、`ScheduleWakeupNotifier`、`JobLogStore`、`SearchableJobLogStore`、`ExecutionEventSink` | 不删除或破坏性变更既有方法签名与枚举语义 |
| **JDBC 扩展契约（`ateng-job-storage-jdbc`）** | `SqlDialect`、`AbstractAnsiSqlDialect`、`SqlDialectProvider`、`ConnectionProvider`、`ThreadBoundConnectionProvider`、`SchemaMigrator`、`SchemaDdlExporter` | 自定义方言与连接桥接在 `1.x` 内零改造升级 |
| **纯 Java 引擎入口（`ateng-job-engine`）** | `JobEngine`、`JobEngineConfig` 及其公开 Builder | 嵌入式纯 Java 装配入口保持向后兼容 |
| **宿主安全与租户 SPI（`ateng-job-admin-api`）** | `AtengJobAuthProvider`、`TenantScopeResolver`、`JobPermission`（固定 6 项原子）、`AdminPrincipal` | 宿主 Spring Security / Sa-Token 桥接零破坏 |
| **控制面与跨库协议** | `/ateng-job/api/v1/*` REST/SSE 契约（OpenAPI 3.1.0）、RFC 9457 错误码语义、`/internal/worker/*` 跨库长轮询与 HMAC 签名协议 | 仅增量追加可选字段与端点，不移除或重命名既有字段 |
| **配置键与环境变量** | `ateng.job.*`、`ATENG_JOB_*` 环境变量及 Helm `values.yaml` 既有配置路径 | 不删除或变更既有配置键语义 |
| **前端嵌入 SDK（`@atengk/job-embed`）** | ESM/CJS/IIFE 公开导出（`mount` 等）与 `postMessage` 握手消息契约 | 宿主门户免登嵌入零破坏升级 |
| **数据库 Schema 账本** | `V001`–`V004` 核心 12 表与独立服务端可选 `SERVER_AUTH_V001` 单表 | `1.x` 内仅允许向前纯增量平滑迁移，绝不删除或收缩既有列与唯一约束 |

### 2. 内部实现面（可演进，不承诺源码/二进制兼容）

为保障从 `0.3.x` 到 `1.0.0` 平滑升级，部分跨包协作的内部类仍声明为 `public` 而未强制迁入 `internal` 子包。以下具体实现类属于框架内部实现，业务工程**不应直接继承或依赖其内部构造与内部方法**：

- `ateng-job-storage-jdbc` 下具体 `Jdbc*Store` / `Jdbc*Repository` 存储实现类；
- `ateng-job-engine` 内部调度循环、协调器与状态机执行器实现类；
- `ateng-job-spring-boot-starter`、`ateng-job-worker-spring-boot-starter` 及各插件的 `*AutoConfiguration` 内部装配类；
- `ateng-job-admin-api` 与 `ateng-job-server` 的具体 Web Controller、Service 实现类及内部 OpenAPI 构建器；
- 各独立插件内部的 HTTP / Redis / MQ 客户端包装实现类。

### 3. 废弃（Deprecation）与移除周期

- 若稳定公开面确需演进替代方案，在 `1.x` 周期内必须先通过 `@Deprecated(since = "1.x.y", forRemoval = true)` 标注并在 Release Notes 给出清晰替代路径；
- 凡标注废弃的稳定公开 API，**至少保留至下一个主版本（`2.0.0`）才移除**，绝不在 `1.x` 小版本或补丁版本静默删除。

---

## 二、JDK、Spring Boot 与数据库运行基线矩阵

| 运行维度 | `1.x` 支持范围 | 验证与演进说明 |
| :--- | :--- | :--- |
| **Java / JDK** | **JDK 17 LTS+**（最低编译基线）；**JDK 21 / JDK 25 虚拟线程**一等兼容 | CI 每 PR 强制回归 JDK 17 / 21 / 25（含 `ateng.job.virtual-threads=true`）四组合矩阵 |
| **Spring Boot 3.x** | **Spring Boot 3.3.x – 3.5.x**（Spring Framework 6 / Jackson 2） | `ateng-job-spring-boot-starter` 与 `ateng-job-worker-spring-boot-starter` 在整个 `1.x` 周期保持 3.3–3.5.x 兼容，含 ASM 字节码兼容门禁 |
| **Spring Boot 4.0（Jackson 3）** | 规划通过独立薄 Starter 或 `2.0.0` 承接 | 依托纯 Java 17 零污染内核，未来新增独立 Starter（如 `ateng-job-spring-boot4-starter`），绝不在 `1.x` 破坏 Spring Boot 3.x 用户 |
| **内置关系数据库方言** | PostgreSQL 14+ / MySQL 8.0+ / MariaDB 10.6+ / 达梦 DM8 / 人大金仓 KingbaseES / Oracle / H2 / SQLite + `ansi` 兜底 | 支持通过 `SqlDialectProvider` SPI 外挂扩展第 9+ 种数据库 |
| **前端 SDK 运行时** | 现代浏览器（ES2020+） / Node.js 18+（构建期） | `@atengk/job-embed` 严格保持零运行时第三方依赖 |

### 推荐的 `1.x` 依赖锁定配置

生产工程统一通过导入 `ateng-job-bom` 锁定全部核心库与独立插件版本，升级小版本时仅需调整一处版本号：

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.atengk</groupId>
      <artifactId>ateng-job-bom</artifactId>
      <version>1.1.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

预期验证效果：项目内引入的所有 `io.github.atengk:ateng-job-*` 核心模块与可选插件版本自动对齐，零版本漂移；应用启动后访问 `GET /ateng-job/api/v1/bootstrap` 响应体中 `"version"` 字段返回当前实际运行版本号（如 `"1.1.0"`）。

---

## 三、容器镜像 Tag 订阅策略

自 `v1.0.0` 起，正式稳定版容器镜像（GHCR 与阿里云 ACR 双仓库一致）同步推送四级 SemVer Tag，团队可按稳定性偏好自由选择订阅粒度：

| 镜像 Tag 示例 | 语义与更新范围 | 适用场景 |
| :--- | :--- | :--- |
| `:1.1.0` | 精确锁定单个发布版本（不可变） | **生产 Kubernetes / Compose 默认强烈推荐**，确保滚动发布与回滚完全确定 |
| `:1.1` | 指向 `1.1.x` 最新补丁版本 | 希望自动获取当前次版本缺陷与安全热修复的预发/测试环境 |
| `:1` | 指向 `1.x` 最新兼容正式版本 | 希望自动跟随全部 `1.x` 向后兼容功能更新的评估环境 |
| `:latest` | 指向最新正式稳定版（绝不被 `-rc.x` 预发版覆写） | 本地快速尝鲜与演示环境 |

---

## 四、版本维护窗口与安全补丁政策

与仓库 [SECURITY.md](https://github.com/atengk/ateng-job/blob/main/SECURITY.md) 保持一致，采用精简高效的单主干维护模型：

| 版本线 | 缺陷修复与安全补丁 | 说明 |
| :--- | :---: | :--- |
| **`main` 与最新 `1.x` 正式版** | ✅ 支持 | 优先响应安全报告（48 小时内确认）并发布 Patch Release |
| **历史 `1.x` 旧小版本与 `0.x` 孵化版** | ❌ 不再回移补丁 | 由于 `1.x` 严格保证向后兼容，直接平滑升级至最新 `1.x` 版本即可获得全部修复 |

发现疑似安全漏洞请勿在公开 Issue 披露，请通过 [GitHub Security Advisories](https://github.com/atengk/ateng-job/security/advisories/new) 私密报告。

---

## 下一步

- 正在从 `1.0.0` 升级至 `1.1.0`（`V004`）？→ [从 `1.0.0` 平滑升级至 `1.1.0` 指南](../migration/v1.0-to-v1.1.md)
- 正在从 `0.3.x` 升级至 `1.0.0`？→ [从 `0.3.x` 升级至 `1.0.0` 指南](../migration/v0.3-to-v1.0.md)
- 查看全部 5 大官方分发制品坐标与校验命令 → [下载、安装与官方制品仓库](./packages-and-releases.md)
