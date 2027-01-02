<p align="center">
  <img src="./website/docs/public/logo.svg" alt="AtengJob Logo" width="84" height="84" />
</p>

<h1 align="center">AtengJob</h1>

<p align="center">
  <strong>现代 Java 任务调度与轻量编排平台 —— 仅需关系数据库即可嵌入运行，自带可视化控制台、动态切片与工作流 DAG，按需升维跨库云原生集群</strong>
</p>

<p align="center">
  <a href="https://atengk.github.io/ateng-job/">
    <img src="https://img.shields.io/badge/Docs-VitePress-0284c7?style=flat-square" alt="Docs" />
  </a>
  <a href="http://103.236.89.156:38180/ateng-job/">
    <img src="https://img.shields.io/badge/Live%20Demo-Online-10b981?style=flat-square" alt="Live Demo" />
  </a>
  <a href="https://github.com/atengk/ateng-job/actions/workflows/ci.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/atengk/ateng-job/ci.yml?branch=main&label=CI&style=flat-square" alt="CI Status" />
  </a>
  <a href="https://github.com/atengk/ateng-job/releases">
    <img src="https://img.shields.io/github/v/release/atengk/ateng-job?style=flat-square&label=Release" alt="Release" />
  </a>
  <a href="https://central.sonatype.com/namespace/io.github.atengk">
    <img src="https://img.shields.io/maven-central/v/io.github.atengk/ateng-job-spring-boot-starter?style=flat-square&label=Maven%20Central" alt="Maven Central" />
  </a>
  <a href="https://www.npmjs.com/package/@atengk/job-embed">
    <img src="https://img.shields.io/npm/v/%40atengk%2Fjob-embed?style=flat-square&label=npm%20%40atengk%2Fjob-embed" alt="npm @atengk/job-embed" />
  </a>
  <a href="https://github.com/atengk/ateng-job/milestones">
    <img src="https://img.shields.io/badge/Roadmap-M1%20%7C%20M2%20%7C%20M3-blueviolet?style=flat-square" alt="Roadmap" />
  </a>
  <a href="./LICENSE">
    <img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg?style=flat-square" alt="License" />
  </a>
  <a href="./CONTRIBUTING.md">
    <img src="https://img.shields.io/badge/PRs-welcome-brightgreen.svg?style=flat-square" alt="PRs Welcome" />
  </a>
</p>

<p align="center">
  <img src="./website/docs/public/images/screenshots/overview-light.png" alt="AtengJob 运行大盘控制台预览" width="960" />
</p>

---

## 📖 项目简介

AtengJob 致力于填补 Java 生态中“无 UI 轻量嵌入库”与“重型独立调度中心”之间的断层——**小可零额外进程细胞级嵌入三方业务系统，大可通过一等插件接缝平滑升维为云原生分布式调度中心**：

- **零重中间件极简起步（M1 已交付）**：仅需单个关系数据库（内置 8 套方言：PostgreSQL / MySQL 8+ / MariaDB 走 `FOR UPDATE SKIP LOCKED` 快路径，达梦 DM8 / 人大金仓 / Oracle 走 ANSI CAS 降级，H2 / SQLite 供开发单测；并支持 `ansi` 兜底与 `SqlDialectProvider` SPI 扩展第 9+ 种库）即可组成 Active-Active 多活集群；
- **纯 Java 17/JDBC 零污染内核**：核心三模块仅依赖 JDK 17 标准库 + `slf4j-api`，全链路 `ReentrantLock` + `Semaphore` 背压，原生兼容 JDK 21 / JDK 25 虚拟线程；
- **动态管控、同事务延迟与高阶治理（M1 + M2）**：`JobClient` 原生提供代码侧动态增删改启停定时任务、排除日历与审计回滚能力，`TransactionalEnqueue` 让业务写库与 `ONE_SHOT` 延迟任务原子同提交/同回滚，单列可空 `active_biz_key_hash` 跨库唯一约束免疫历史表膨胀；
- **现代控制台双模交付**：基于 React 19 + TypeScript + Tailwind CSS v4 + `shadcn/ui` 构建，一套产物同时服务**单 Jar 内置静态 SPA**（含按需懒加载 `@xyflow/react` 工作流画布、条件「日志检索」与独立态「访问令牌」管理，支持独立部署免 401 噪音内存令牌解锁、五态轻鉴权、全局工作组切换、`Cmd/Ctrl+K` 命令面板与顶栏只读/工作组徽标）与**免登通信 `iframe` 桥接 SDK**，全平台永不自建用户/RBAC 表（嵌入式严格 12 张核心表零新增、6 项权限原子直接委派宿主；独立态 `ACCESS_TOKEN` / 复合模式按需附加 1 张无用户 `ateng_job_access_token`）；
- **跨库分布式、动态切片与工作流编排（M2 + M3 全量交付）**：围绕四大一等插件接缝，M2 零内核重构交付跨库 HTTP 长轮询中心、`ateng-job-worker-spring-boot-starter`、`Lettuce` Redis 无状态唤醒、零 SDK `Loki 3.0+` / `S3` 日志、4 类旁路事件插件与广播/日历/审计回滚/零代码 `HttpJob`；M3 零破坏交付 `DynamicSharding` 三阶段动态切片与失败分片续跑、轻量 JSON `WorkflowDag` 编排与断点续跑、纯 JDK `Elasticsearch/OpenSearch` 与 `ClickHouse` 跨执行全文日志检索及 `cel-java` 沙箱条件引擎。

---

## 🌐 在线演示环境（零安装即刻体验）

无需克隆代码或准备数据库，直接打开官方云端 `ateng-job-server`（`v1.1.0`，PostgreSQL + S3 实时日志 + `ACCESS_TOKEN` 分级托管鉴权模式）即可体验真实运行中的控制台：

- **演示控制台地址**：[`http://103.236.89.156:38180/ateng-job/`](http://103.236.89.156:38180/ateng-job/)
- **纯只读体验令牌**（打开页面后粘贴到登录框即可解锁）：

```text
ajk_p5XJdJlA-1QzFuzJNPH-rpN3zSWmmSNgLuG11JGlDfk
```

| 维度 | 当前公网演示权限与数据边界 |
| :--- | :--- |
| **开放权限** | 仅授予 `ateng-job:read` 与 `ateng-job:log:read`（控制台顶栏显示「只读」徽标） |
| **数据域隔离** | 严格限定 `allowedWorkerGroups = ["demo"]`，仅可见 `demo` 工作组演示数据 |
| **可体验能力** | 运行大盘 24h 实时趋势图、任务定义（零代码 `HttpJob` 表单、6 位 Cron 预演、变更历史字段级红/绿 Diff）、排除日历、`@xyflow/react` 工作流编排画布与 7 态运行追踪、执行历史、50k 原生 SSE 日志终端（含 `.log` 导出）与集群节点 |
| **禁止操作（硬拦截 `403`）** | 禁止一切新增/编辑/删除/启停/回滚定义与工作流、禁止手动触发/重跑/取消执行、禁止访问「访问令牌」管理页（`canManageTokens = false`）及非 `demo` 工作组 |

> 后台已预置定时巡检任务（每 15/30 分钟自动执行）与 3 节点定时演示工作流 DAG，持续产生真实执行记录与 S3 日志。该凭据仅面向公开观摩，管理员随时可一键吊销轮换；如需完整读写、触发与「访问令牌」管理体验，请按下方任一方式本地 30 秒启动。

---

## ⚡ 30 秒快速体验

### 方式一：Spring Boot 3.5 + H2 嵌入式（推荐）

```bash
# 打包内置 React 19 控制台静态资源并启动（默认 Maven 构建零 Node 依赖）
./mvnw -B -Pbuild-ui -pl ateng-job-ui,samples/sample-embedded-quickstart -am package -DskipTests
java -jar samples/sample-embedded-quickstart/target/sample-embedded-quickstart-1.2.0-SNAPSHOT.jar
```

启动后浏览器访问 `http://localhost:8080/ateng-job/`，或执行：

```bash
curl -X POST "http://localhost:8080/demo/orders/ORD-1001?delaySeconds=2"
```

### 方式二：Docker Compose 独立服务端

```bash
cp deploy/docker/.env.example deploy/docker/.env
# 编辑 .env 替换占位凭据后启动（支持 GHCR 与阿里云 ACR registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server）
docker compose --env-file deploy/docker/.env -f deploy/docker/docker-compose.yml up -d
```

### 常用开发与校验命令

```bash
./mvnw -B -V verify                                      # 默认零 Node 全模块验证（Enforcer + 许可证 + 测试）
./mvnw -B -V verify -Dateng.job.virtual-threads=true     # JDK 21/25 虚拟线程回归模式
bash scripts/export-ddl.sh --dialect all --out ./ddl     # 一键导出全套数据库方言 DDL（支持 --dialect ansi）
pnpm --dir website run dev                               # 本地预览 VitePress 官方文档站
```

---

## 📦 官方制品与安装坐标

AtengJob 对外提供 5 类官方分发制品（所有渠道版本号统一对齐；当前正式生产稳定线为 **`1.1.0`**，遵循严格 SemVer `1.x` 向后兼容契约，预发通道见 Releases / `next` 标签）：

| 制品类型 | 坐标 / 拉取命令 | 官方仓库 |
| :--- | :--- | :--- |
| **Java 后端（21 制品）** | `io.github.atengk:ateng-job-bom` + 核心库与 12 个独立跨库/云原生/表达式插件模块 | [Maven Central](https://central.sonatype.com/namespace/io.github.atengk) |
| **前端嵌入 SDK** | `pnpm add @atengk/job-embed`（预发版 `pnpm add @atengk/job-embed@next`） | [npm](https://www.npmjs.com/package/@atengk/job-embed) |
| **独立服务端 Fat Jar** | `ateng-job-server-<version>.jar` + `checksums.txt`（内置全量 10 个 M2/M3 插件，默认关闭） | [GitHub Releases](https://github.com/atengk/ateng-job/releases) |
| **多架构容器镜像** | `ghcr.io/atengk/ateng-job-server:<version>` / `registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server:<version>` | [GHCR](https://github.com/atengk/ateng-job/pkgs/container/ateng-job-server) / 阿里云 ACR |
| **Helm OCI Chart** | `helm upgrade --install ateng-job-server oci://ghcr.io/atengk/charts/ateng-job-server --version <version>` | [GHCR Helm OCI](https://github.com/atengk/ateng-job/pkgs/container/charts%2Fateng-job-server) |

> 完整 Maven / Gradle 引入、全 21 制品定位、三端 SHA-256 校验、镜像 Tag 规则与 Helm 离线部署详见 [**下载、安装与官方制品仓库**](https://atengk.github.io/ateng-job/reference/packages-and-releases.html)。

---

## 📚 官方文档站导航

完整教程、真机截图、Draw.io 架构图、Mermaid 时序图与自动同步的 OpenAPI 3.1.0 契约均已上线 [**AtengJob 官方文档站**](https://atengk.github.io/ateng-job/)：

| 文档栏目 | 核心内容 |
| :--- | :--- |
| [**为什么选择 AtengJob**](https://atengk.github.io/ateng-job/guide/why-ateng-job.html) | 对比 XXL-JOB / PowerJob / SnailJob / Quartz / db-scheduler / JobRunr |
| [**5 分钟快速上手**](https://atengk.github.io/ateng-job/guide/quickstart.html) | BOM/Starter 坐标、最小配置、第一个 `@AtengJob` 与控制台亮/暗预览 |
| [**典型业务场景与选型矩阵**](https://atengk.github.io/ateng-job/guide/scenarios.html) | 14 大典型业务场景（同事务延迟、SaaS 动态定时、跨库微服务、动态切片、轻量工作流 DAG、全局检索、信创等）速配 |
| [**核心概念与架构原理**](https://atengk.github.io/ateng-job/guide/concepts.html) | 19 项领域术语（含 `AccessToken`）、二维隔离模型与竞品 `Namespace` 对照、DB-Wins 与 12 核心表热冷分表 |
| [**`@AtengJob` 注解与任务模型**](https://atengk.github.io/ateng-job/guide/job-annotations.html) | 23 项注解属性、4 种触发模式、`BROADCAST` 模式、DTO 动态表单、`JobContext` / `JobResult` |
| [**动态管控与同事务延迟**](https://atengk.github.io/ateng-job/guide/handlers-and-enqueue.html) | `JobClient` 全量编程接口（含日历/审计/广播）、`TransactionalEnqueue` 与活跃态 `bizKey` |
| [**并发控制、重试超时与自愈**](https://atengk.github.io/ateng-job/guide/resilience-and-concurrency.html) | `OverlappingPolicy`、`MisfirePolicy`、退避重试、租约 Failover 与时钟校准 |
| [**广播、排除日历、审计与 `HttpJob`**](https://atengk.github.io/ateng-job/guide/m2-governance-features.html) | `BROADCAST` 父子广播、`ExclusionCalendar`、`DefinitionRevision` 回滚与防 SSRF 零代码 `HttpJob` |
| [**动态切片批处理（`DynamicSharding`）**](https://atengk.github.io/ateng-job/guide/dynamic-sharding.html) | `ShardingJobHandler` 三阶段 Pull、公平配额、流式 `ShardReduceContext` 与不可变续跑失败分片 |
| [**轻量工作流 DAG 与断点续跑**](https://atengk.github.io/ateng-job/guide/workflow-dag.html) | `WorkflowClient`、`TASK`/`CONDITION`/`DELAY`、`RULE_TREE` + `CEL` 沙箱、菱形汇聚与零重算断点续跑 |
| [**可视化控制台使用指南**](https://atengk.github.io/ateng-job/guide/console-guide.html) | 7+1 视图（含按需懒加载 `@xyflow/react` 工作流画布、条件日志检索与独立态「访问令牌」管理）、50k SSE 终端、侧栏三态与独立令牌解锁 |
| [**宿主权限、独立鉴权与多租户**](https://atengk.github.io/ateng-job/guide/host-integration.html) | 独立 vs 嵌入式认证全景、6 项权限原子、Spring Security / Sa-Token 与 `TenantScopeResolver` |
| [**免登 `iframe` 与 `@atengk/job-embed` SDK**](https://atengk.github.io/ateng-job/guide/embed-sdk.html) | 单 Jar IIFE 与 npm `@atengk/job-embed` 双形态、16 项挂载参数、7 项句柄方法与 React/Vue 范例 |
| [**可观测性、双通道日志与告警 SPI**](https://atengk.github.io/ateng-job/guide/observability-and-alerts.html) | 双通道日志与 Logback MDC 桥接、Loki/S3/ES/ClickHouse 外置日志、Micrometer 指标、W3C `traceparent` 与三阶告警 |
| [**纯 Java 零 Spring 嵌入**](https://atengk.github.io/ateng-job/guide/pure-java.html) | `JobEngine.builder()`、`JobEngineConfig`、`ThreadBoundConnectionProvider` 与 JDK 21/25 虚拟线程 |
| [**多库方言、扩展与 DBA 运维**](https://atengk.github.io/ateng-job/guide/databases-and-dba.html) | 8 库矩阵、协议兼容映射、自定义方言 SPI、独立 Schema（12 表）、信创六阶段验证与 Retention |
| [**核心 SPI 扩展与工程工具箱**](https://atengk.github.io/ateng-job/guide/spi-and-tooling.html) | 全部开放 SPI 清单、5 个官方示例工程、`benchmarks/` 压测与 `scripts/` 全套提效脚本 |
| [**零 DB 跨库执行器与 `HttpJobClient`**](https://atengk.github.io/ateng-job/guide/remote-worker.html) | `ateng-job-worker-spring-boot-starter` 单向长轮询、HMAC 按组鉴权与远程 `HttpJobClient`/`HttpWorkflowClient` |
| [**官方云原生中间件插件指南**](https://atengk.github.io/ateng-job/guide/cloud-native-plugins.html) | 10 大官方可选插件（Redis / Loki / S3 / ES / ClickHouse / 4 类旁路事件 / `cel-java` 沙箱）选型与互斥边界 |
| [**下载、安装与官方制品仓库**](https://atengk.github.io/ateng-job/reference/packages-and-releases.html) | Maven Central 21 制品（Maven/Gradle）、npm `@atengk/job-embed`、Fat Jar、GHCR/ACR 镜像与 Helm OCI 全表 |
| [**版本兼容性与支持策略**](https://atengk.github.io/ateng-job/reference/compatibility-and-support.html) | `1.x` 白名单式 SemVer 兼容边界、JDK 17/21/25 与 Spring Boot 3.3–3.5.x 支持矩阵及安全维护窗口 |
| [**全量配置参考与场景模板**](https://atengk.github.io/ateng-job/reference/configuration.html) | **7 套场景完整配置模板**、全部 `ateng.job.*` / 服务端环境变量与 10 大插件配置全表 |
| [**公开性能基准报告**](https://atengk.github.io/ateng-job/reference/benchmarks.html) | 纯 RDBMS 基线、Redis 唤醒降载、跨库长轮询横向扩展与 JDBC/Loki/S3 高频日志实测对比 |
| [**生产部署分类手册**](https://atengk.github.io/ateng-job/deploy/) | 拓扑选型、Fat Jar 与鉴权安全、Docker Compose、Kubernetes（Helm/YAML）、跨库集群与 M3 编排集群实战 |
| [**平滑升级与 15 分钟迁移指南**](https://atengk.github.io/ateng-job/migration/) | **`1.0.0 → 1.1.0`（`V004`）、`0.3.x → 1.0.0`、`V001 → V004` 零停机升级**，以及从 XXL-JOB / Quartz / `@Scheduled` 平滑迁入 |
| [**OpenAPI 3.1.0 参考**](https://atengk.github.io/ateng-job/api/) | 58 个通用控制面 REST/SSE 端点（48 条路径）自动同步文档 + 独立服务端 5 个 `ACCESS_TOKEN` 专属端点速查与原始 JSON 下载 |
| [**RFC 9457 错误码与 FAQ**](https://atengk.github.io/ateng-job/reference/error-codes-and-faq.html) | 全量错误码速查（含独立态 `AccessToken`、跨库 HMAC、动态切片、工作流与日志检索）与生产高频排错解答 |

---

## 🏗️ 仓库结构与架构档案

| 目录 / 文档 | 职责说明 |
| :--- | :--- |
| `ateng-job-core` / `storage-jdbc` / `engine` | 纯 Java 17 零污染内核层（仅 JDK 17 + `slf4j-api`） |
| `ateng-job-admin-api` / `ui` / `spring-boot-starter` | Spring Boot 3.5 适配层、REST/SSE、静态资源壳与 `victools` Schema |
| `ateng-job-server` | 现成可执行独立云原生分布式中心（内置全量 10 个 M2/M3 官方插件默认关闭、环境变量按需激活 + 相对路径 `loader.path` 外挂） |
| `ateng-job-console` | React 19 + TS + Vite + Tailwind v4 + `shadcn/ui` 管理控制台（按需懒加载 `@xyflow/react`） |
| `ateng-job-embed-sdk` | 零依赖免登 `iframe` 桥接 SDK（npm `@atengk/job-embed` 与单 Jar `/ateng-job/embed-sdk.js` 单一真源） |
| `website` | 独立 `VitePress` 官方文档站（自动同步 OpenAPI 3.1.0 并发布 GitHub Pages） |
| `ateng-job-plugins/` | 物理隔离的跨库传输、零 DB Worker Starter、9 大云原生中间件插件与 `cel-java` 沙箱表达式插件 |
| `benchmarks/` | 公开可复现性能基准套件（一键 Docker Compose + 纯 Java 压测 Runner + [RESULTS.md](./benchmarks/RESULTS.md)） |
| `samples/` | `sample-embedded-quickstart` / `sample-embedded-cluster` / `sample-host-integration` / `sample-distributed-cluster` / `sample-m3-orchestration` |
| `deploy/` | Docker 多架构镜像、单机/集群 Compose、Helm Chart 与原生 K8s YAML |
| [**docs/ROADMAP.md**](./docs/ROADMAP.md) | M1 / M2 / M3 演进路线总览与零返工契约 |
| [**CONTEXT.md**](./CONTEXT.md) | 领域术语表（单一真源） |
| [**docs/adr/**](./docs/adr/) | 架构决策记录（`ADR-0001` ~ `ADR-0015`） |
| [**docs/research/**](./docs/research/) | 4 份一手技术调研报告 |

---

## 🤝 参与贡献与开源协议

- 提交 Issue / PR 前请阅读 [CONTRIBUTING.md](./CONTRIBUTING.md)、[CODE_OF_CONDUCT.md](./CODE_OF_CONDUCT.md) 与 [SECURITY.md](./SECURITY.md)。
- 本项目基于 [Apache License 2.0](./LICENSE) 开源发布。
