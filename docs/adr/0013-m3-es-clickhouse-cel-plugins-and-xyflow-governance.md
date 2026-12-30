---
status: accepted
date: 2026-12-30
---

# ADR-0013：M3 企业级日志（ES / ClickHouse）、`cel-java` 表达式沙箱插件与前端 `@xyflow/react` 懒加载治理

在 [ADR-0002](./0002-backend-tech-stack-and-dependency-governance.md)（三层物理依赖隔离与零污染内核）、[ADR-0005](./0005-frontend-tech-stack-and-embedded-console-delivery.md)（前端依赖白名单与 M3 `@xyflow/react` 按需懒加载）、[ADR-0006](./0006-frameworks-middleware-plugins-and-virtual-threads.md)（四大插件接缝与中间件裁决）及 [ADR-0010](./0010-m2-distributed-transport-plugin-governance-and-middleware-architecture.md)（Enforcer 分层放行与 `ateng-job-server` 内置插件按需激活）的基础上，面向 M3 全量交付三大高阶扩展插件与前端可视化编排画布，我们确立以下五项不可逆的依赖治理与实现契约：

1. **纯 JDK 17 零 SDK 双日志插件（`ateng-job-plugin-log-es` 与 `ateng-job-plugin-log-clickhouse`）**：
   - **`ateng-job-plugin-log-es`**：延续 `plugin-log-loki` / `plugin-log-s3` 的纯 JDK 17 `java.net.http.HttpClient` 零重型 SDK 哲学，直连标准 REST JSON API（`_bulk`、`_search`、支持 Basic Auth / API Key / 自定义 TLS `SSLContext` 与可选索引模板），一套极简代码原生双兼容 **Elasticsearch 8.x/9.x 与 OpenSearch 2.x/3.x**，彻底避免 `co.elastic.clients:elasticsearch-java` 的重依赖与与 OpenSearch 协议互斥问题；
   - **`ateng-job-plugin-log-clickhouse`**：同样采用纯 JDK 17 `HttpClient` 直连 ClickHouse HTTP 接口（`INSERT INTO ... FORMAT JSONEachRow` + `Content-Encoding: gzip`、`SELECT ... FORMAT JSONEachRow` + `param_*` 参数化查询防 SQL 注入、支持 Basic Auth / `X-ClickHouse-Key`、自动幂等建 `MergeTree` 表与表级 `TTL`），零 `clickhouse-java` / `apache-httpclient` / `lz4` 传递依赖；
   - **有界异步批刷 + 原生短轮询 `tail`（不双写 JDBC 热表）**：两款插件均内置有界异步批量刷新缓冲与终态排空 flush，实时 `tail` 直接基于 `(attempt, seq)` 游标向引擎发起短轮询检索（ES 走 `_search` + `search_after`，ClickHouse 走主键有序游标查询），免去 S3 场景所需的 JDBC 短命热表双写与兜底清理开销。
2. **跨执行全文日志检索扩展（`SearchableJobLogStore`）与控制台能力动态发现**：
   - 在 `ateng-job-core` 定义可选子接口 `SearchableJobLogStore extends JobLogStore`，支持按关键字、租户、`definitionKey`、`workerGroup`、日志级别与时间窗分页检索跨执行历史日志，严格受 `JobPrincipal.allowedWorkerGroups` 与租户边界约束；
   - 由 `ateng-job-plugin-log-es` 与 `ateng-job-plugin-log-clickhouse` 实现该接口，控制面 `/bootstrap` 下发 `capabilities.logSearch` 布尔标志，控制台据此动态展示或隐藏「日志检索」一级菜单，保持 JDBC / Loki / S3 用户的界面纯净。
3. **`ateng-job-plugin-expr-cel` 沙箱表达式插件与分层 Enforcer 严格隔离**：
   - 作为独立可选插件模块引入 Apache-2.0 协议的 `dev.cel:cel`，实现 `WorkflowConditionEvaluator` SPI 的 `CEL` 表达式模式，供 `WorkflowDag` `CONDITION` 节点在内置零反射 `RULE_TREE` 之外处理复杂业务表达式；
   - 强制开启 CEL 求值步数/成本上限与禁用任何外部 I/O、反射或环境访问扩展函数，确保纯确定性沙箱零 RCE 风险；若保存或调度使用 `CEL` 表达式的工作流但当前运行时未启用该插件，立即快速失败返回明确错误码 `EXPRESSION_ENGINE_UNAVAILABLE`；
   - **Enforcer 分层硬隔离**：`ateng-job-core`、`storage-jdbc`、`engine`、`admin-api`、`spring-boot-starter`、`worker-spring-boot-starter` 继续对 `com.google.guava:*`、`com.google.protobuf:*`、`org.antlr:*` 与 `io.netty:*` 维持 100% Enforcer 硬封锁；仅在 `ateng-job-plugin-expr-cel` 与终端发行壳 `ateng-job-server` 中定点放行 `dev.cel:cel` 所需 Apache-2.0 传递依赖。
4. **`ateng-job-server` 全量内置按需激活与四外置日志插件互斥守卫**：
   - `ateng-job-server` Fat Jar 与容器镜像默认内置 `ateng-job-plugin-log-es`、`ateng-job-plugin-log-clickhouse` 与 `ateng-job-plugin-expr-cel`（全部默认关闭），运维通过标准环境变量（如 `ATENG_JOB_LOG_STORE=es|clickhouse`、`ATENG_JOB_EXPR_CEL_ENABLED=true`）一键激活，零手工拼装插件 JAR；嵌入式业务宿主按需显式声明独立插件 Maven 坐标；
   - 将既有外置日志插件启动期互斥快失败守卫扩展至全部四款外置日志插件（`loki` / `s3` / `es` / `clickhouse`），同时激活多个外置日志存储时在启动期直接阻断并给出清晰报错。
5. **前端 `@xyflow/react` 懒加载、`zustand` 传递依赖精准隔离与零 `lodash` 自动布局**：
   - `ateng-job-console` 新增「工作流编排（`WorkflowsPage`）」与条件「日志检索（`LogSearchPage`）」视图，并在既有定义/执行页增量接入 `DynamicSharding` 实时进度条、分片分页筛选与「续跑失败分片」；
   - 鉴于 `@xyflow/react` 内部直接依赖 `zustand`，升级前端依赖门禁脚本 `check-deps.mjs`：将 `@xyflow/react` 纳入 `ALLOWED_DEPENDENCIES`，并将 `zustand` 精确限定为 **禁止作为直接依赖声明、禁止被任何 `src/` 业务源码 `import`，仅允许作为 `@xyflow/react` 的内部传递依赖存在**；
   - DAG 画布一键自动排版自研约 150 行纯 TypeScript 分层拓扑布局算法，拒绝引入会传递拉入黑名单 `lodash` 的 `dagre`；构建验证脚本强制断言 `@xyflow/react` 与其内部依赖 100% 落入动态 `import()` 异步懒加载 chunk，确保首屏主包体积零增长。

## Considered Options

- **引入官方 `co.elastic.clients:elasticsearch-java` 与 `com.clickhouse:clickhouse-java` 客户端 SDK**：已被否决。`elasticsearch-java` 携带重型传递依赖且因协议头校验排斥 OpenSearch；`clickhouse-java` 附带 Apache HttpClient/Netty 与压缩库依赖；二者均提供标准 HTTP REST/JSON 接口，纯 JDK 17 `HttpClient` 实现体积小、零依赖冲突且一次覆盖 ES 与 OpenSearch 双生态。
- **为 `ateng-job-plugin-log-es` 与 `ateng-job-plugin-log-clickhouse` 复用 JDBC 短命热表缓冲**：已被否决。ES 与 ClickHouse 原生支持近实时增量查询，不像对象存储 S3 无法按游标流式读取，双写再删关系库热表只会徒增主库写入压力与状态复杂度。
- **将 `ateng-job-plugin-expr-cel` 与 `ateng-job-plugin-log-clickhouse` 延后至 M3 之后交付**：已被否决。在 M3 内一次性完整收口全部规划插件可避免路线图碎片化，同时借助既有三层依赖物理隔离与 `ateng-job-server` 默认关闭机制，不会增加默认核心包体积或复杂度。
- **前端画布直接引入 `dagre` 自动布局或彻底删除 `zustand` 黑名单校验**：已被否决。引入 `dagre` 会通过传递依赖带入黑名单 `lodash`；彻底撤除 `zustand` 校验会导致应用层全局状态管理防线失守，采取“源码禁引 + 仅放行 `@xyflow/react` 内部传递 + 异步 chunk 隔离断言”能兼顾可视化上限与零杂牌红线。

## Consequences

- **M3 插件真实容器集成门禁**：CI 与本地验证须通过 Testcontainers 实测 **Elasticsearch**、**OpenSearch** 与 **ClickHouse** 的批量写入、近实时 `tail` 与跨执行全文检索，并覆写 `cel-java` 沙箱成本上限与非法函数阻断单测。
- **前后端综合示例与文档同步**：新增 `samples/sample-m3-orchestration` 一键 `docker compose` 演示动态切片、跨微服务条件 DAG、`cel-java` 表达式与 ES/ClickHouse 全文检索，同步完成 VitePress 文档站升级、OpenAPI 契约同步、Playwright E2E 全路径验证与 JDK 17 / 21 / 25（虚拟线程）矩阵全绿门禁。
- **前端 CI 守卫扩展**：`ateng-job-console` 的构建与依赖检查脚本须同步纳入源码 `zustand` 禁用扫描与 Vite 打包产物首屏 chunk 零 `@xyflow/react` 断言。
