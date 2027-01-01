---
status: accepted
date: 2026-12-27
---

# ADR-0007：工程坐标、Monorepo 分层结构、服务端发行物与开源全链路交付标准

在 [ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md) ~ [ADR-0006](./0006-frameworks-middleware-plugins-and-virtual-threads.md) 锁定产品定位、纯 Java/JDBC 零污染内核、Pull 统一双模拓扑、M1/M2/M3 能力裁剪、React 19 控制台与四大插件接缝后，为确保 `ateng-job` 具备一线开源基础设施的开箱即用体验、长期可维护性与自动化红线门禁，我们正式确立以下工程坐标、物理分层结构、服务端多形态生产发行物及全链路质量交付标准。

### 1. 工程坐标与 Monorepo 物理分层结构

- **制品与包坐标**：Maven `groupId` 统一采用 **`io.github.atengk`**（直接满足 Sonatype Maven Central Portal 基于 GitHub 命名空间的零域名认证），Java 根包名为 **`io.github.atengk.job`**；免登 `iframe` 桥接轻量前端 SDK 默认随静态资源导出 `/ateng-job/embed-sdk.js` 零安装使用，按需可选发布 NPM `@atengk/job-embed`。
- **物理分层隔离**：通过目录与 Maven 多模块结构硬隔离“零依赖内核层 / 宿主框架适配层 / 独立可选插件层 / 前端工程 / 部署与示例”：

```text
ateng-job/
├── ateng-job-bom/                            # 统一依赖版本管控 BOM
├── ateng-job-core/                           # [内核层: 仅 JDK17 + slf4j] 领域模型、6位Cron、SPI、执行状态机
├── ateng-job-storage-jdbc/                   # [内核层: 仅 JDK17 + slf4j] 多库方言、SKIP LOCKED/CAS、幂等迁移器、JDBC 日志
├── ateng-job-engine/                         # [内核层: 仅 JDK17 + slf4j] 调度循环、Pull Worker、租约自愈、Retention、三阶防风暴
├── ateng-job-admin-api/                      # [适配层] REST API + SSE 日志流 + 鉴权/租户 SPI + victools Schema
├── ateng-job-ui/                             # [静态壳] 封装 META-INF/resources/ateng-job/（默认跳过前端编译，-Pbuild-ui 联编）
├── ateng-job-spring-boot-starter/            # [适配层] M1 Spring Boot 3.5 WebMVC 嵌入式全能 Starter（预留 SB4 适配位）
├── ateng-job-server/                         # [发行壳] 现成可执行服务端（M1 共享库多副本壳 → M2 原位升维跨库中心）
├── ateng-job-plugins/                        # [独立插件层 M2+] 物理隔离，绝不经默认 Starter 隐式传递
│   ├── ateng-job-transport-http/             #   接缝一 (M2): JDK HttpClient Pull 传输插件
│   ├── ateng-job-worker-spring-boot-starter/ #   接缝一 (M2): 跨库微服务零 DB 依赖轻量 Worker Starter
│   ├── ateng-job-plugin-wakeup-redis/        #   接缝二 (M2): Lettuce 无状态 Pub/Sub 唤醒插件
│   ├── ateng-job-plugin-log-loki/            #   接缝三 (M2): 纯 JDK HttpClient/WS 零 SDK Loki 3.0+ 日志插件
│   ├── ateng-job-plugin-log-s3/              #   接缝三 (M2): S3/MinIO 热缓冷归日志插件
│   ├── ateng-job-plugin-log-es/              #   接缝三 (M2+/M3): ES/OpenSearch 全文检索日志插件
│   └── ateng-job-plugin-event-*/             #   接缝四 (M2/M3): Kafka/RocketMQ/RabbitMQ/Webhook 只读旁路事件插件
├── ateng-job-console/                        # [前端工程] pnpm + React 19 + TS + Vite + Tailwind v4 + shadcn/ui
├── ateng-job-embed-sdk/                      # [前端 SDK] 零依赖免登 iframe 桥接包（@atengk/job-embed，ESM/CJS/d.ts/IIFE 单一真源）
├── samples/                                  # [分级示例] quickstart / embedded-cluster / host-integration / distributed-cluster
├── deploy/                                   # [生产部署] docker/ (Dockerfile & compose) + helm/ateng-job-server/ + k8s/
├── benchmarks/                               # [公开压测] 吞吐、触发延迟与唤醒降压可复现基准套件
├── website/                                  # [官网文档] VitePress 文档站（自动发布至 GitHub Pages）
└── scripts/                                  # [提效脚本] 本地联调、DDL 导出、信创验证、commit/release
```

### 2. 现成服务端多形态生产发行物与分级示例工程

- **全形态服务端发行物（M1 即首发，M2 原位平滑升维且镜像名/Chart/环境变量零破坏兼容）**：
  1. **Executable Fat Jar**：随 GitHub Release 发布 `ateng-job-server-<version>.jar` 与 SHA-256 `checksums.txt`；
  2. **多架构 Docker 镜像**：推送至 GHCR `ghcr.io/atengk/ateng-job-server:<tag>`（`linux/amd64` + `linux/arm64`），配套 `deploy/docker/` 提供单机快速体验与多副本集群 `docker-compose` 编排；
  3. **Kubernetes 生产部署包**：提供 `deploy/helm/ateng-job-server/` Helm Chart 与原生 YAML 清单，内置 Active-Active 多副本（`replicas: 2+`）、`liveness`/`readiness` 探针、优雅停机排空、`ConfigMap`/`Secret` 凭据注入与可选 Prometheus `ServiceMonitor`。
- **4 类分级示例工程（覆盖单机、嵌入式集群、三方宿主与跨库微服务集群）**：
  - **M1**：`sample-embedded-quickstart`（H2 零依赖 30 秒上手）、`sample-embedded-cluster`（3 副本同库嵌入式分布式集群 + 杀节点租约 Failover 实战）、`sample-host-integration`（Spring Security / Sa-Token + 多租户 + 免登 `iframe` 宿主集成样板）；
  - **M2**：`sample-distributed-cluster`（2 副本 `ateng-job-server` + 多 `WorkerGroup` 微服务集群 + Redis 唤醒 + Loki/MinIO 日志插件一键编排）。

### 3. 文档站、四层测试金字塔、CI 红线门禁与统合发版

- **官方文档站（GitHub Pages）**：选用 **`VitePress`** 构建 `website/`，与控制台 React 工程零耦合、构建极快、内置中文全文检索；随 `main` 自动部署，自动同步后端 OpenAPI 契约页，并内置《15 分钟从 XXL-JOB / Quartz / `@Scheduled` 迁移指南》与三方宿主 SPI 复制即用样板。
- **把架构红线变为机器强制门禁（CI）**：
  1. **Maven Enforcer 硬阻断**：内核模块严禁出现 Spring/ORM 依赖，全仓自动阻断黑名单依赖（`Hutool`、`Guava`、`Lombok`、`Apache Commons-*`、`Flyway`、`Liquibase 5`、`Aviator`、`LiteFlow`、`Redisson`、`Resilience4j`）；
  2. **许可证与供应链扫描**：自动拦截 GPL/LGPL/FSL 传染性或非 OSI 协议依赖混入；
  3. **三代 JDK + 虚拟线程矩阵**：CI 覆盖 **JDK 17 + JDK 21 + JDK 25**（JDK 21/25 开启虚拟线程模式回归并发抢占与心跳测试）；
  4. **前后端契约零漂移**：CI 自动校验 OpenAPI 契约与前端 TypeScript 类型定义同步。
- **四层测试金字塔与公开基准**：
  1. 确定性单元测试（含 Spring `CronExpression` 对拍校验自研 6 位 Cron）；
  2. **Testcontainers 真多库并发/混沌集成测试**（PostgreSQL / MySQL 8 / MariaDB 并发抢占、宕机 Failover 与同事务回滚验证）；
  3. **Playwright E2E 全链路浏览器测试**（覆盖非根 `context-path`、免登 `iframe` 握手与暗黑主题同步、50,000 行 SSE 虚拟日志压测）；
  4. **国产信创库本地验证剧本**（`scripts/verify-xinchuang.sh` 供本地 Docker 验证达梦 DM8 / 人大金仓 / Oracle），辅以 `benchmarks/` 可复现性能压测套件。
- **统合自动发版与提效脚本**：打 Tag 或经 `workflow_dispatch` 触发后单次构建测试并行发布 **GitHub Release（Fat Jar + Checksums，支持 `docs/releases/<tag>.md` 发布前言自动前置拼装）+ Maven Central（Sonatype Central Portal + GPG，前置 `gate-test` 即校验 `javadoc:jar`）+ npm（`@atengk/job-embed`，预发版走 `--tag next`）+ GHCR/阿里云 ACR 多架构 Docker 镜像（正式版同步推送 `:<major>.<minor>.<patch>` / `:<major>.<minor>` / `:<major>` / `:latest`）+ Helm Chart OCI**；`scripts/` 除 `commit.sh` / `release.sh` 外，配套 `dev-stack.sh`（前后端并行热更新）、`export-ddl.sh`（导出全方言 DDL 供 DBA 审阅）与 `verify-xinchuang.sh`。

## Considered Options

- **仅交付嵌入式 Starter 而不提供现成 `ateng-job-server` 发行包与 K8s Helm Chart**：已被否决。大量评估用户与集群用户希望直接一行 `docker compose up` 或 `helm install` 跑起高可用多副本服务端，提供现成多形态发行物可大幅降低尝鲜与生产落地门槛，且 M1→M2 原位演进零额外部署范式切换成本。
- **使用公网长期托管可写演示环境**：已被否决。长期维护公网可写演示环境存在持续安全滥用与脏数据失控风险；经 [ADR-0014](./0014-server-managed-access-tokens-and-zero-user-boundary.md) 落地独立服务端托管 `AccessToken` 与 `WorkerGroup` 数据域隔离后，允许额外托管受控的**公网只读在线演示环境**（严格限定仅授予 `ateng-job:read` + `ateng-job:log:read`、锁定单一 `demo` 工作组、`canManageTokens = false` 并经受限 SSH 网关自动滚动更新），同时完整读写体验继续统一引导使用 `docker compose up` 或可执行 Fat Jar 30 秒本地一键启动。
- **文档站选用 `Fumadocs` 或 `Docusaurus`**：暂未采用。相比之下 `VitePress` 纯静态零 SSR 复杂度、构建速度与中文检索开箱体验对单人 + AI 维护最为友好。

## Consequences

- **M1 工程脚手架即激活红线守门**：在创建 Maven 根 `pom.xml` 的第一时间即配置好 Maven Enforcer 黑名单规则、三代 JDK 矩阵与模块依赖边界，从源头杜绝架构漂移。
- **发版凭据前置准备**：在首次正式推送至 Maven Central 前，需在 GitHub Repository Secrets 配置 Sonatype Central Portal 凭据与 GPG 签名密钥；GHCR Docker 镜像与 Helm OCI 默认复用短期受控 `GITHUB_TOKEN`，零额外静态密钥。
- **架构探索地图正式收官**：至此 [ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md) ~ ADR-0007 与 [CONTEXT.md](../../CONTEXT.md) 已形成完整自洽的顶层架构契约，项目可正式转入 M1 详细规格设计（`/to-spec`）与迭代开发阶段。
