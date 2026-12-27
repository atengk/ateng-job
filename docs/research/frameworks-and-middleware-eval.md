# 成熟后端框架借力与 M2/M3 可选中间件架构合理性深度调研

> **调研基准日期**：2026-12-27  
> **关联工单**：[`atengk/ateng-job#9`](https://github.com/atengk/ateng-job/issues/9)  
> **核查方式**：全部版本号、许可证条款、传递依赖树与架构细节均基于官方 GitHub 仓库源码（`pom.xml`、`build.gradle.kts`、`LICENSE`、`cmd/hatchet-lite/main.go` 等）、官方 Release Notes 与一手技术文档逐项核实。

---

## 1. 核心结论摘要

围绕 `ateng-job` 已锁定的核心基线——**「嵌入式极简起步 + 插件化云原生升维」Apache-2.0 全开源零商业墙定位（ADR-0001）**、**纯 Java/JDBC 零重依赖内核 + 三层依赖白名单治理（ADR-0002）** 与 **Pull 拉取驱动统一拓扑 + 三大一等插件接缝（ADR-0003）**——本次对五大后端成熟底座领域与三大 M2/M3 可选中间件方向的一手核查得出以下核心判断：

1. **后端成熟框架借力必须严守“分层借力、零许可证污染、零黑名单回流”底线**：
   - **Schema 迁移（否决 Flyway/Liquibase 进默认链路，内核自研轻量幂等迁移器）**：`Liquibase` 自 2025 年 9 月 `5.0+` 起已弃用 Apache-2.0 切换为非 OSI 开源协议 **`FSL-1.1-ALv2`**，且 `liquibase-standard` 强依赖 `commons-lang3`/`commons-text`/`commons-collections4`/`opencsv`/`snakeyaml`；`Flyway`（`13.15.0`）不仅将 `undo`/`dryRun`/`cherryPick` 划入付费墙，实测其官方仓库及 `flyway-community-db-support` **均无达梦 DM8 与人大金仓 KingbaseES 原生支持**，且作为嵌入式三方库会与宿主业务 Flyway 产生主版本撕裂（`13.x` 已转向 Jackson 3）与元数据表冲突。内核自研约 150~250 行纯 JDBC 幂等迁移器（独立 `ateng_job_schema_version` 表 + `auto-migrate` 可关闭）反而是最干净的工程解。
   - **DTO 自动推导 JSON Schema（推荐在框架适配层借力 `victools/jsonschema-generator`）**：实测 `victools/jsonschema-generator`（Apache-2.0）传递依赖极致纯净——核心仅依赖 `com.fasterxml:classmate` 与宿主已有的 Jackson，其 `jackson` 与 `jakarta-validation` 扩展模块所有依赖均为 `provided`；且版本线天然匹配双代际战略（`v4.38.0` 面向 Jackson 2 / Spring Boot 3.5，`v5.0.0` 面向 Jackson 3 / Spring Boot 4）。内核保留零依赖极简 SPI 与反射兜底，Spring 适配层默认装配 `victools` 可一步到位赋能前端动态参数表单。
   - **M2 跨服务通信协议（坚定选用 JDK 17 原生 `HttpClient` + JSON 长轮询，否决默认 gRPC 与原生 Netty）**：`grpc-java`（`v1.86.0`）不仅存在经典 Kubernetes L4 `ClusterIP` 长连接负载钉死陷阱，且即便使用 ~10 MB 的 `grpc-netty-shaded` 隔离宿主 Netty 冲突，配套 `grpc-protobuf`/`grpc-stub` 仍会把全局黑名单中的 `Guava` 与 `protobuf-java` 拖入业务 `worker-starter` 宿主应用。JDK 17 `java.net.http.HttpClient` 零依赖、原生支持 HTTP/2 与 JDK 21+ 虚拟线程、可无感穿透任意企业 L7 网关与 `curl` 排障。
   - **M3 条件分支与 DAG 编排（内核自研零反射条件树 JSON DSL + 持久化 DB 状态机，坚决否决 LiteFlow / SpEL / AviatorScript）**：源码核查发现 `AviatorScript`（`5.4.4`）为 **LGPL** 协议，`LiteFlow`（`v2.16.2`）不仅本质为无持久化断点续跑能力的进程内规则编排器，其 `liteflow-core/pom.xml` 更是强制捆绑 `hutool-core`、`hutool-crypto`、`qlexpress4`、`commons-beanutils`/`commons-io`/`commons-text`、`dom4j`、`snakeyaml`；`Spring SpEL` 存在持续高危 RCE 注入历史（含 CVE-2022-22965 与 2026 年 CVE-2026-22738）。`cel-java`（`v0.16.0`）安全性堪称标杆（非图灵完备、零反射），但因强制传递 `Guava`、`protobuf-java` 与 `antlr4-runtime`，只适合 M3+ 作为物理隔离的独立可选表达式插件。
   - **调度原语与观测/弹性底座**：内核继续自研纯 Java 6 位 Cron 解析器（以 Spring `CronExpression` 作为测试期对拍基准，不引入 `spring-context`）；观测层在适配层软依赖 `micrometer-observation` 桥接 OpenTelemetry；坚决否决 `Resilience4j` 介入任务重试/超时，由调度执行状态机内聚持久化重试与租约自愈，避免重试乘法风暴。
2. **M2/M3 可选中间件插件架构必须区分“真旗舰升维能力”与“高代价缝合陷阱”**：
   - **Redis 加速插件（接缝二）**：**仅定位为“无状态轻量事件唤醒信号（Pub/Sub 优先）”，RDBMS 保持 100% 单一事实源**——故障零丢任务、自然回退低频 DB 轮询，同时把空转 DB 轮询负载砍掉 90%+ 且实现亚 10ms 即时唤醒；客户端坚定采用 **`Lettuce`**（MIT 协议，Spring Boot 默认标配，异步回调零阻塞虚拟线程），**坚决否决 Redisson、Redis ZSet 延迟主队列与 Redis 分布式锁/Redlock**。PostgreSQL 用户可额外提供零中间件的 `LISTEN/NOTIFY` 唤醒选项（明确 PgBouncer 事务池直连约束）。
   - **云原生海量日志存储插件（接缝三）**：确立清晰落地顺位——M1 默认 **`JDBC 裁剪日志表`**；M2 优先交付 **`S3 / MinIO 热缓冷归插件`**（解决 80% 企业的 DB 膨胀与成本痛点）与 **`Grafana Loki 插件`**（纯 JDK `HttpClient` 零 SDK 依赖直连 HTTP Push + WebSocket Tail + Loki 3.0+ Structured Metadata 完美破解 `execution_id` 高基数检索）；M2 后期/M3 按需交付 **`Elasticsearch / OpenSearch 插件`**（面向已有 ELK 集群企业）；`ClickHouse` 列为远期有条件可选。
   - **消息队列（Kafka / RocketMQ / RabbitMQ）**：一手源码复盘 `Hatchet v1`（`hatchet-lite` 默认 `SERVER_MSGQUEUE_KIND=postgres`）证实，强行把 MQ 塞入调度派发主链路会系统性击穿**任务取消、租约心跳、防重叠限流、动态优先级与同事务入队**。结论：**明确否决 MQ 作为调度派发层或延迟主队列**；仅允许在 M2/M3 作为物理隔离的**可选下游生命周期事件总线（`ExecutionEventSink`）**，单向异步广播执行终态以对接企业告警与审计体系。

---

## 2. 评估准绳与既定架构边界

本次所有技术选型评估均以 `ateng-job` 已确立的三份架构决策（`ADR-0001`、`ADR-0002`、`ADR-0003`）与统一领域术语（`JobHandler`、`JobDefinition`、`JobExecution`、`TenantScope`、`TransactionalEnqueue`、`WorkerGroup`、`ExecutionLease`）为刚性标尺：

- **三层物理依赖治理边界（ADR-0002）**：
  1. **内核层（`core` / `engine` / `storage-jdbc`）**：仅限 JDK 17 标准库 + `slf4j-api`，严禁引入 Spring、ORM、Jackson 具体版本、Netty 与任何中间件客户端；
  2. **框架适配层（`spring-boot3-starter` / 未来 `spring-boot4-starter`）**：复用宿主框架底座（Spring WebMVC / Spring TX / 宿主 Jackson / 可选 Micrometer），适配层可按需引入极轻且全开源的辅助底座；
  3. **独立可选插件层（M2+ 物理隔离 Maven 子模块）**：按需显式引入，禁止通过默认 Starter 隐式传递；
  4. **全局硬红线**：严禁传染性或非 OSI 限制性协议（GPL / LGPL / SSPL / FSL）进入默认分发链路；严禁 Hutool、Guava、Apache Commons-*、Lombok、MyBatis/JPA/Hibernate 污染内核与默认 Starter。
- **默认零中间件铁律（ADR-0001 & ADR-0003）**：任何 M2/M3 中间件插件都只能作为三大接缝（`ExecutionTransport`、`ScheduleWakeupNotifier`、`JobLogStore`）及外围旁路扩展的可选装配项，默认嵌入式与单库启动路径必须始终保持“仅需一个关系数据库即可完整运行”。

---

## 3. 维度一：成熟后端框架与专业底座深度评估

### 3.1 数据库自动建表与多版本 Schema 迁移

#### 3.1.1 一手版本、许可证与依赖对比

| 维度 | `Flyway`（`flyway/flyway`） | `Liquibase`（`liquibase/liquibase`） | 内核自研轻量幂等版本迁移器 |
| :--- | :--- | :--- | :--- |
| **基准版本（日期）** | `flyway-13.15.0`（2026-12-16） | `v5.0.5`（2026-12-09） | 内核内置（约 150~250 行纯 JDBC） |
| **核心许可证** | 社区版核心 `Apache-2.0` + 商业闭源模块（Teams/Enterprise） | **5.0+ 起切换为 `FSL-1.1-ALv2`（非 OSI 开源协议）** | **`Apache-2.0`**（自有代码，零外部风险） |
| **商业功能墙** | `undo`、`check -dryrun`、`cherryPick`、Schema Model、Drift Detection 均锁在 Teams/Enterprise | 5.0+ 强区分 Community（FSL）与 Liquibase Secure 商业版，FSL 禁止用于直接竞争性托管服务 | **无商业墙** |
| **核心传递依赖** | 模块化拆分（`flyway-core` + 各库子模块如 `flyway-database-postgresql`/`flyway-mysql`/`flyway-database-oracle`）；`13.x` `flyway-core` 已切向 `tools.jackson.core`（Jackson 3） | `liquibase-standard/pom.xml` 强制编译依赖 `opencsv`、`snakeyaml`、`jaxb-api`、`commons-lang3`、`commons-io`、`commons-collections4`、`commons-text` | **零外部依赖**（纯 JDBC + `slf4j-api`） |
| **主流库支持（PG / MySQL 8 / Oracle）** | 官方独立模块原生支持 | 官方原生支持 | 依托内核 `DatabaseDialect` 按方言加载内嵌 SQL |
| **信创库支持（达梦 DM8 / 人大金仓 KingbaseES）** | **官方核心与 `flyway-community-db-support` 均不支持**，依赖三方魔改 SPI | **无官方一等原生支持**，依赖社区扩展或伪装 Oracle/PG 驱动 | **一等原生支持**（内嵌经实测的专属方言 SQL 脚本） |
| **嵌入式宿主冲突风险** | **极高**：与宿主业务 Flyway 争抢自动装配、版本冲突（Boot 3.5 默认 Flyway 10/11 vs 13.x）及 `flyway_schema_history` 冲突 | **高**：与宿主 Liquibase 冲突且强拉整套 Apache Commons 与 SnakeYAML 污染类路径 | **零冲突**：独占 `ateng_job_schema_version` 表，并支持 `auto-migrate=false` |

#### 3.1.2 源码与官方实证拆解

1. **`Flyway` 的商业边界、信创盲区与嵌入式冲突**：
   - **商业墙边界**：据 [Redgate Flyway 官方文档](https://documentation.red-gate.com/fd)，自 Flyway 10+ 起 Redgate 虽取消了对旧数据库版本的付费连接限制，但 `undo` 回滚、`check -dryrun`（`dryRunOutput`）、`cherryPick` 以及 Schema Model / Drift Detection 仍全部锁在 Teams/Enterprise 商业版中。
   - **国产信创库原生缺失（源码实证）**：逐项核查 [`flyway/flyway` 的 `flyway-database/` 目录](https://github.com/flyway/flyway/tree/main/flyway-database)（含 `postgresql`、`mysql`、`oracle`、`sqlserver`、`db2`、`snowflake` 等）及官方社区扩展仓库 [`flyway/flyway-community-db-support`](https://github.com/flyway/flyway-community-db-support)（仅含 `clickhouse`、`cubrid`、`db2zos`、`dsql`、`duckdb`、`ignite`、`iris`、`oceanbase`、`questdb`、`tidb`、`timeplus`、`yugabytedb`），**两者均完全不包含达梦 DM8 与人大金仓 KingbaseES**。强行使用 Flyway 意味着 `ateng-job` 必须自行维护跨 Flyway 大版本极易断裂的非官方 `DatabaseType` SPI 适配插件。
   - **嵌入式宿主版本撕裂**：实测 [`flyway/flyway` `flyway-core/pom.xml`](https://github.com/flyway/flyway/blob/main/flyway-core/pom.xml)，最新的 `flyway-13.x` 已引用 `tools.jackson.core:jackson-databind`（Jackson 3）。在嵌入式场景下，宿主业务工程自身大概率已引入由 Spring Boot BOM 管控的 Flyway 10/11/12 管理业务库表；三方调度库若引入 Flyway，不仅会引发 `Flyway` 主版本与各数据库插件版本错配崩溃，还容易误触发宿主 Spring Boot 的 `FlywayAutoConfiguration`。
2. **`Liquibase` 的许可证红线与重度依赖污染**：
   - **许可证变局（源码实证）**：2025 年 9 月，Liquibase 官方发布公告（[Strengthening Liquibase Community for the Future](https://www.liquibase.com/blog/strengthening-liquibase-community-for-the-future)），自 5.0 起放弃 Apache-2.0。实测 [`liquibase/liquibase` 根目录 `LICENSE.txt`](https://github.com/liquibase/liquibase/blob/main/LICENSE.txt)，其协议已变更为 **`Functional Source License, Version 1.1, ALv2 Future License (FSL-1.1-ALv2)`**（非 OSI 认证开源协议，2 年后自动转 Apache-2.0，期间禁止商业竞争性封装）。该变更已直接触发 Apache 软件基金会下游项目（如 Apache Fineract、Keycloak 等社区讨论）的合规审查，与 `ateng-job` 全栈 Apache-2.0 零合规顾虑的立身之本冲突。
   - **依赖树踩雷（源码实证）**：实测 [`liquibase/liquibase` `liquibase-standard/pom.xml`](https://github.com/liquibase/liquibase/blob/main/liquibase-standard/pom.xml)，其 compile 范围强制引入 `com.opencsv:opencsv`、`org.yaml:snakeyaml`、`javax.xml.bind:jaxb-api`、`org.apache.commons:commons-lang3`、`commons-io`、`commons-collections4`、`commons-text`，几乎逐一触犯 `ADR-0002` 全局黑名单。
3. **内核自研轻量幂等版本迁移器的工程收益**：
   - `ateng-job` 核心表精简可控（M1 核心表数量极小，不涉及复杂存储过程/视图 diff），内核仅需约 150~250 行纯 JDBC 迁移器即可实现：启动时创建独占元数据表 `ateng_job_schema_version` → 利用数据库唯一主键/轻量咨询锁防多节点并发建表冲突 → 按 `DatabaseDialect` 顺序执行内嵌在 `classpath:/META-INF/ateng-job/schema/<dialect>/V001__*.sql` 的带 SHA-256 校验和的版本化 DDL → 记录迁移历史。
   - **企业 DBA 友好**：提供 `ateng.job.schema.auto-migrate=false` 开关与标准 SQL 导出能力，让金融/政企用户既可开箱自动建表，也可将现成 SQL 交给 DBA 审批执行或纳入宿主自己的 Flyway/Liquibase 流水线。

> **本节建议**：**明确否决在默认链路引入 Flyway 或 Liquibase**；**推荐在内核层（`storage-jdbc`）自研轻量幂等 JDBC 版本迁移器**，并开放 `auto-migrate=false` 配置兼容外部 DBA 管控。

---

### 3.2 DTO 自动推导 JSON Schema（赋能前端动态参数表单）

#### 3.2.1 一手版本、许可证与依赖对比

| 维度 | `victools/jsonschema-generator` | 纯 JDK 反射轻量自研推导器 |
| :--- | :--- | :--- |
| **基准版本（日期）** | `v4.38.0`（2025-03-24，Jackson 2） / `v5.0.0`（2026-02-10，Jackson 3 + JDK 17） | 自研代码 |
| **许可证** | **`Apache-2.0`**（无任何商业墙） | **`Apache-2.0`** |
| **实测传递依赖（核心 + 扩展）** | 核心 `jsonschema-generator` 仅依赖 `com.fasterxml:classmate`（~70 KB，零传递依赖）+ `jackson-core/databind`；`jsonschema-module-jackson` 与 `jsonschema-module-jakarta-validation` 的全部依赖均为 `<scope>provided</scope>` | **零第三方依赖** |
| **泛型嵌套与 Java `record`** | 基于 `classmate` 完整解析多层泛型（`Map<String, List<OrderItem>>`）、继承多态、循环引用（`$defs`/`$ref`）与 Java `record` | 基础扁平 DTO 易实现；复杂泛型擦除还原、自引用环检测与继承展开极易膨胀为数千行脆弱代码 |
| **Jackson & Jakarta 注解映射** | 原生支持 `@JsonProperty`、`@JsonPropertyDescription`、`@JsonIgnore`、`@JsonFormat`、`@NotNull`/`@NotBlank`/`@Min`/`@Max`/`@Size`/`@Pattern`/`@Email` 等 | 需手工维护大量注解反射分支，极易遗漏边界语义（如 `@DecimalMin(inclusive=false)`、`@Positive`、`@Valid` 级联） |
| **JSON Schema 标准对齐** | 原生输出标准 **Draft 2020-12** / Draft 2019-09 / Draft-07，无缝对接前端 JSON Schema 表单渲染器 | 需自行保障 Draft 2020-12 规范一致性 |

#### 3.2.2 源码与双代际演进实证拆解

1. **令人惊喜的极致依赖洁癖（源码实证）**：
   - 核查 [`victools/jsonschema-generator` `v4.38.0` 的 `jsonschema-generator/pom.xml`](https://github.com/victools/jsonschema-generator/blob/v4.38.0/jsonschema-generator/pom.xml) 与 [`v5.0.0` 的 `jsonschema-generator/pom.xml`](https://github.com/victools/jsonschema-generator/blob/v5.0.0/jsonschema-generator/pom.xml)，核心库**不含任何 Guava、Apache Commons 或杂牌工具包**，除 Jackson 外仅多一个极轻量、零传递依赖的 `com.fasterxml:classmate`；
   - 核查 [`jsonschema-module-jackson/pom.xml`](https://github.com/victools/jsonschema-generator/blob/v5.0.0/jsonschema-module-jackson/pom.xml) 与 [`jsonschema-module-jakarta-validation/pom.xml`](https://github.com/victools/jsonschema-generator/blob/v5.0.0/jsonschema-module-jakarta-validation/pom.xml)，其声明的全部外部 API 依赖（`jackson-core`、`jackson-annotations`、`jakarta.validation-api`）均为 `<scope>provided</scope>`，完全复用宿主已有依赖，**零类路径污染**。
2. **与 `ateng-job` Jackson 2 / Jackson 3 双代际策略天作之合**：
   - `v4.38.0` 绑定 `com.fasterxml.jackson.core`（Jackson 2），精准匹配 M1 首发 `ateng-job-spring-boot3-starter`（Spring Boot 3.5.x）；
   - [`v5.0.0`](https://github.com/victools/jsonschema-generator/releases/tag/v5.0.0) 明确以 Java 17 为基线并切换至 `tools.jackson.core`（Jackson 3），精准匹配未来 `ateng-job-spring-boot4-starter`（Spring Boot 4.0+）。
3. **纯反射方案的真实边界**：
   - 仅靠 JDK `java.lang.reflect` 写 200 行代码可以应付简单平铺 DTO，但一旦业务在 `JobHandler` 中声明嵌套对象、枚举集合、`@JsonProperty("batch_size")` 重命名、`@NotBlank` + `@Pattern` 校验或自引用树结构，纯反射方案要么功能残缺导致前端表单失真，要么被迫重造半个 `classmate` + `victools`。

> **本节建议**：**采用“内核 SPI 极简兜底 + 框架适配层借力 `victools`”的双轨架构**：
> - **内核层**：仅定义 `JobParamSchemaResolver` SPI，内置零依赖的极简反射兜底实现（确保无 Spring 纯 Java 嵌入可用）；
> - **框架适配层（Starter）**：**推荐引入 `victools/jsonschema-generator` + `jsonschema-module-jackson` + `jsonschema-module-jakarta-validation`**（Spring Boot 3.5 绑定 `4.38.x`，Spring Boot 4 绑定 `5.0.x`），将后端 DTO 注解 100% 转化为标准 JSON Schema Draft 2020-12，直驱控制台自动参数表单与前置校验。

---

### 3.3 M2 跨服务通信框架（Hub ↔ Worker Pull 协议）

#### 3.3.1 一手版本、体量与运维维度对比

| 维度 | JDK 17 原生 `java.net.http.HttpClient`（HTTP/1.1 & HTTP/2 长轮询 + JSON） | `gRPC`（`grpc/grpc-java` `v1.86.0` + Netty + Protobuf） | 原生 `Netty` 私有二进制协议 |
| :--- | :--- | :--- | :--- |
| **许可证** | JDK 标准库（GPLv2+CE，无额外传递依赖） | `Apache-2.0` | `Apache-2.0` |
| **对三方业务宿主的依赖冲击** | **零新增依赖**（0 KB，零 Netty/Guava 冲突） | **极重**：`grpc-netty` 极易与宿主 Netty 冲突；改用 `grpc-netty-shaded` 单 JAR 约 **10 MB**，配套 `grpc-protobuf` + `grpc-stub` 仍会强制拉入黑名单中的 **`Guava`** 与 **`protobuf-java`** | **重**：直接引入 Netty 全家桶，与宿主 Spring WebFlux / Lettuce / RocketMQ 极易版本冲突 |
| **Kubernetes 负载均衡兼容性** | **开箱完美**：HTTP/1.1 Keep-Alive 与 L7 Ingress / Nginx / Envoy / APISIX / F5 天然逐请求均衡；长轮询超时重建自动再均衡 | **经典大坑**：K8s 默认 L4 `ClusterIP` 会把 HTTP/2 单长连接流量永久钉死在单个 Hub Pod，必须配置 Headless Service + 客户端 LB 或 Service Mesh | **极差**：同样受困于 L4 长连接钉死，且几乎不被标准 L7 网关识别 |
| **企业防火墙与网关穿透** | 标准 HTTP/HTTPS（80/443），Worker **零入站端口**，完美穿透 WAF / 企业正向代理 / TLS 终结网关 | 要求全链路代理透传 HTTP/2 Trailer 与 gRPC 帧，传统 F5 / 旧版 Nginx / 企业网关改造成本高 | 需单独开放非标 TCP 端口与定制防火墙白名单，企业安全审批阻力极大 |
| **排障与可观测性** | `curl` / 浏览器 / 标准抓包直接明文 JSON 排障，W3C `traceparent` HTTP Header 零适配透传 | 需专用 `grpcurl`、`.proto` 描述或服务端反射，二进制报文一线排查门槛高 | 需自研协议解析插件才能抓包，无现成生态工具 |
| **JDK 21+ 虚拟线程兼容** | **原生友好**（JEP 444 下 `client.send()` 阻塞自动卸载载体线程） | 底层 Netty EventLoop 绑定平台线程，与虚拟线程模型存在额外线程切换 | 同左，且需自研全套编解码/重连/背压/TLS 状态机 |

#### 3.3.2 源码与工程实证拆解

1. **为什么 `worker-starter` 绝不能在 M2 默认捆绑 `gRPC`**：
   - **依赖污染实证**：在 `ateng-job` 的 M2 跨库双模中，`ateng-job-worker-spring-boot-starter` 是要**直接嵌入成百上千个三方业务微服务**的轻量客户端。若采用 `grpc-java`，使用标准 `grpc-netty` 极易因业务宿主自带的 Netty 版本（如 Lettuce、WebFlux、Redisson、ES）不一致而爆发 `NoSuchMethodError` 与 `netty-tcnative` 冲突；而官方推荐的隔离包 `io.grpc:grpc-netty-shaded` 单个 JAR 即高达 **9.3~10.2 MB**，且配套必须引入的 `grpc-protobuf` 与 `grpc-stub` 会强制传递 **`com.google.guava:guava`** 与 `com.google.protobuf:protobuf-java`，直接破坏 `ADR-0002` 对三方业务宿主的“零依赖污染”承诺。
   - **K8s 负载均衡陷阱（官方实证）**：Kubernetes 官方博客经典文章 [*gRPC Load Balancing on Kubernetes without Tears*](https://kubernetes.io/blog/2018/11/07/grpc-load-balancing-on-kubernetes-without-tears/) 早已系统揭示：默认 `ClusterIP` 是 L4 TCP 转发，HTTP/2 的单 TCP 长连接多路复用会导致所有 Worker 节点启动后全数黏连在最早就绪的那一个 Hub Pod 上，扩容 Hub 副本完全不生效，迫使用户额外部署 Istio/Linkerd 或改造 Headless Service。这与竞品调研中 `SnailJob` 1.6+ 强制转向 gRPC 后企业级代理接入阻力显著上升的教训高度一致。
2. **JDK 17 `java.net.http.HttpClient` + 长轮询的吞吐天花板足够支撑 M2 旗舰定位**：
   - `ExecutionTransport` 的四项核心原语（`claimBatch`、`heartbeat`、`appendLogs`、`complete`）均采用**批量聚合通信**：例如每次 `claimBatch` 可一次拉取 N 条任务，`appendLogs` 按 200ms/64KB 攒批压缩（gzip）上报，`heartbeat` 每 10~15 秒合并上报当前节点所有活跃 `ExecutionLease` 并一次性带回取消列表。
   - 据 [JDK 17 `java.net.http.HttpClient` 官方 Javadoc](https://docs.oracle.com/en/java/javase/17/docs/api/java.net.http/java/net/http/HttpClient.html)，`HttpClient` 原生不可变线程安全、内置连接池与 HTTP/1.1 & HTTP/2 支持，在 JDK 21+ 虚拟线程下配合同步 `send()` 即可获得极高的长轮询并发能力，且**零第三方依赖**。默认走 HTTP/1.1（或按配置启用 HTTP/2 + 最大连接存活时间控制），既可在普通 Nginx/K8s Ingress 下实现完美按请求均衡，又让安全鉴权（Bearer Token / HMAC-SHA256 + 幂等键 `Idempotency-Key`）与企业级 WAF/mTLS 零成本对接。

> **本节建议**：**M2 独立传输插件 `ateng-job-transport-http` 坚定采用 JDK 17 原生 `java.net.http.HttpClient` + JSON over HTTP 长轮询**；**明确否决原生 Netty 私有协议与 M2 默认 gRPC**（依托 `ExecutionTransport` SPI，未来仅在超极端内网低延迟需求下保留理论上的独立可选 `transport-grpc` 扩展能力，M2 不投入维护）。

---

### 3.4 M3 条件分支表达式与轻量 DAG 编排底座

#### 3.4.1 条件分支表达式安全与依赖横评

| 方案 | 基准版本 / 许可证 | 图灵完备性 | Java 反射 / RCE 风险 | 实测核心传递依赖 | 前端无代码可视化映射 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **零反射结构化条件树 JSON DSL** | 自研（约 200 行纯 Java） / **`Apache-2.0`** | **非图灵完备**（无循环、无递归，常数级时间终止） | **绝对零风险**（零反射、仅遍历 JSON Map/List 路径） | **零外部依赖** | **原生 100% 双向映射**（可直接渲染可视化下拉条件构建器） |
| **`CEL`（`cel-expr/cel-java`）** | `v0.16.0`（2026-12-15） / `Apache-2.0` | **非图灵完备**（显式禁止任意循环与递归，防 DoS） | **极低（设计级免疫 RCE）**：禁止访问任意 Java 类与反射 | **偏重**：`dev.cel:cel` 强制传递 **`com.google.guava:guava`**、`protobuf-java`、`antlr4-runtime` | 中等（文本表达式，难以反向无损映射为简单表单，适合高级代码模式） |
| **`Spring SpEL`** | 随 Spring Framework / `Apache-2.0` | 图灵完备 | **高危历史**：默认 `StandardEvaluationContext` 支持 `T()` 类加载与反射调用，长期频发 CWE-917 RCE（如 **CVE-2022-22965** 及 2026 年 Spring AI **CVE-2026-22738**）；改用 `SimpleEvaluationContext` 仍易误配 | 绑定 `spring-expression` / `spring-core` | 弱 |
| **`AviatorScript`（`killme2008/aviatorscript`）** | `aviator-5.4.4`（2026-07-20） / **`LGPL`** | 图灵完备（编译为 JVM 字节码） | **中高风险**：原生支持反射/静态方法调用；虽提供 `enableSandboxMode()`，但历史上仍出现过绕过漏洞（如预缓存 `io` 模块逃逸等） | 依赖较轻，但 **`pom.xml` 确认为 LGPL 协议直接红牌** | 弱 |

**核心实证结论**：
- **`AviatorScript` 触犯双红线**：直接核查 [`killme2008/aviatorscript` 的 `pom.xml`](https://github.com/killme2008/aviatorscript/blob/master/pom.xml)，其 `<licenses>` 明确声明为 **`GNU LESSER GENERAL PUBLIC LICENSE`**，对 Apache-2.0 项目存在协议传染/合规风险，且沙箱防逃逸维护成本高，应直接一票否决。
- **`Spring SpEL` 安全纵深不足**：任务调度控制台的分支条件属于运维/租户可动态编辑的持久化字符串，引入图灵完备且带反射基因的 SpEL 无异于在多租户控制面埋下持续安全雷区。
- **“零反射结构化条件树 JSON DSL”是最优默认内核方案**：针对 DAG 条件分支 95%+ 的真实需求（如判断上游节点的 `status == "SUCCEEDED"`、`exitCode == 0`、`output.rows > 0`、`output.region IN ["cn-east", "cn-north"]`、`AND / OR / NOT` 嵌套组合），采用确定性有限算子的 JSON AST 结构，不仅 **100% 免疫 RCE 与死循环 DoS、零第三方依赖**，更能直接驱动前端控制台提供类似“筛选规则构建器”的零代码可视化交互！
- **`cel-java` 的合理定位**：[`cel-expr/cel-java`](https://github.com/cel-expr/cel-java) 是业界公认的表达式安全标杆，但因其强制拉入 `Guava` + `protobuf-java` + `antlr4-runtime`，绝不可进入内核与默认 Starter；仅在 M3+ 确有复杂表达式诉求时，通过独立可选插件模块 `ateng-job-expr-cel` 按需装配。

#### 3.4.2 轻量编排底座评估：`LiteFlow` vs 自研受控持久化数据库状态机

核查 [`dromara/liteflow`](https://github.com/dromara/liteflow)（最新 tag `v2.16.2`，Apache-2.0）的架构设计与源码构建文件后，可以明确得出结论：**`LiteFlow` 极不适合作为分布式任务调度平台的 DAG 编排引擎**，原因有二：

1. **架构模型存在本质错位（进程内瞬时编排 ≠ 分布式持久化断点续跑）**：
   - `LiteFlow` 是优秀的**进程内业务规则编排框架**，其执行上下文通过内存级 `Slot / DataBus` 绑定到单机单次请求线程；
   - 而分布式任务调度平台的 DAG（如“数据抽取 30 分钟 → 节点 B 等待节点 A/C 汇合 → 某分支延迟 2 小时触发 → Worker 宕机后跨机器断点续跑 → 运维人工跳过失败节点继续下游”）要求**强持久化检查点（Durable Checkpoint）、跨进程/跨 `WorkerGroup` 异步 Pull 派发、长周期挂起与重启零状态丢失**。
   - `LiteFlow` 原生不具备分布式持久化状态机与断点恢复引擎；若强行外挂，调度平台依然不得不自建整套数据库 DAG 节点状态表来接管持久化和跨节点派发，`LiteFlow` 最终只会退化为一个增加调试复杂度的无用内存壳子。
2. **依赖树严重污染三方宿主（源码铁证）**：
   - 直接核查 [`dromara/liteflow` 的 `liteflow-core/pom.xml`](https://github.com/dromara/liteflow/blob/master/liteflow-core/pom.xml)，其 compile 范围强制传递引入以下重型库：
     - `cn.hutool:hutool-core`、`cn.hutool:hutool-crypto`（直踩 `ADR-0002` 黑名单）
     - `commons-beanutils`、`commons-io`、`org.apache.commons:commons-text`（直踩 `ADR-0002` 黑名单）
     - `com.alibaba:qlexpress4`（引入额外脚本引擎面与安全审计面）
     - `com.fasterxml.jackson.core:jackson-databind`（硬绑定 Jackson 2，破坏 Spring Boot 4 兼容性）
     - `org.yaml:snakeyaml`、`org.dom4j:dom4j`、`net.bytebuddy:byte-buddy`、`com.alibaba:transmittable-thread-local`、`com.github.ben-manes.caffeine:caffeine`。
3. **自研受控持久化数据库状态机的简洁性**：
   - 依托 `ateng-job` 既有的 `JobExecution` 模型，M3 只需扩展 2 张结构清晰的表（`workflow_execution` 与 `workflow_node_execution`，记录节点拓扑边、入度状态与上游输出快照）：任一节点 `complete` 上报终态时，在数据库事务内评估出边条件（JSON DSL）、原子递减下游节点剩余入度（`pending_deps = pending_deps - 1`），入度归零的下游节点直接生成一条标准 `JobExecution` 进入既有 Pull 调度流水线！天然支持跨节点故障断点续跑、单节点重跑/跳过、完整可视化追踪且零外部依赖。

> **本节建议**：**明确否决 `LiteFlow`、`Spring SpEL` 与 `AviatorScript`**；M3 内核采用 **“零反射结构化条件树 JSON DSL + 自研持久化数据库 DAG 状态机”**；仅将 **`cel-java`** 保留为 M3+ 物理隔离的独立可选高级表达式插件。

---

### 3.5 调度原语（Cron）与可观测 / 弹性底座

#### 3.5.1 Cron 解析器：Spring `CronExpression` vs 内核纯 Java 自研

- **源码实测 [`spring-projects/spring-framework` `CronExpression.java`](https://github.com/spring-projects/spring-framework/blob/main/spring-context/src/main/java/org/springframework/scheduling/support/CronExpression.java)**：
  - `CronExpression` 打包于 `spring-context` 模块，基于 `java.time` 实现，支持 6 位标准表达式、`@yearly`/`@monthly`/`@weekly`/`@daily`/`@hourly` 宏以及 Quartz 风格的 `L`/`LW`/`W`/`#` 日期扩展，且周日严格遵循标准 cron 的 `0-6`（兼认 `7` 为周日，避开了 Quartz `1-7` 的反直觉差异）。
  - 但直接依赖它等于强行把 `spring-context`（及 `spring-core`/`spring-beans`/`spring-aop`/`spring-expression`）拽入内核，彻底打破 `ADR-0002` “内核零 Spring、框架无关、跨 Boot 3/4 与非 Spring 通用”的根基。
- **最佳实践取舍**：
  - **维持 `ADR-0002` 裁决**：在内核层自研约 350~500 行纯 Java `java.time.ZonedDateTime` 6 位 Cron 解析器（M1 覆盖标准 6 位 + 常用宏 + 显式时区与夏令时 DST 春跳/秋回防重防漏语义，并按需平滑补齐 `L`/`W`/`#` 扩展）；
  - **测试期借力对拍**：在 `test` scope 中引入 `spring-context` 仅作为 **属性测试对拍基准（Cross-Check Oracle）**，对数万组随机 Cron 与跨年/闰年/月末/DST 边界时间戳做全量结果比对，既守住运行时零 Spring 洁癖，又获得 Spring 级正确性保障！

#### 3.5.2 可观测性底座：`Micrometer` + `OpenTelemetry`

- **一手核查**：[`micrometer-metrics/micrometer`](https://github.com/micrometer-metrics/micrometer)（`v1.18.1`，Apache-2.0）的 [`micrometer-observation`](https://docs.micrometer.io/micrometer/reference/observation.html) 已成为 Spring Boot 3.5 与 Spring Boot 4 生态的统一厂商中立观测门面（定位类似日志界的 `SLF4J`）。一次 `Observation` 埋点可同时输出 Prometheus/OTLP 指标与分布式链路 Span（通过 `micrometer-tracing-bridge-otel` 无缝对接 [`open-telemetry/opentelemetry-java`](https://github.com/open-telemetry/opentelemetry-java) `v1.69.1`，Apache-2.0）。
- **分层集成方案**：
  - **内核层（零依赖）**：仅提供轻薄观测 SPI（`JobObservationListener` / 钩子回调），并在 `JobExecution` 表中预留标准 `trace_parent` 字段（W3C Trace Context 格式），确保同事务入队及跨 M2 HTTP Pull 远程执行时链路 TraceID 不断链；
  - **框架适配层（Starter）**：通过 `@ConditionalOnClass(ObservationRegistry.class)` **软依赖（optional）**自动装配 `MicrometerJobObservationAdapter`——宿主有 Actuator/Micrometer/OTel 时开箱即得标准指标（触发延迟直方图、活跃租约数、成功/失败/超时计数器、队列积压量）与分布式追踪；无观测栈的轻量用户零额外依赖负担。

#### 3.5.3 弹性容错底座：`Resilience4j` 是否有引入必要？

- **一手核查**：[`resilience4j/resilience4j`](https://github.com/resilience4j/resilience4j)（`v2.4.0`，Apache-2.0）提供的是**进程内内存态瞬时弹性模式**（`Retry`、`CircuitBreaker`、`TimeLimiter`、`Bulkhead`），其设计场景是保护同步微服务间毫秒~秒级的瞬时 RPC/HTTP 调用。
- **与调度引擎的内在冲突（为何否决）**：
  1. **状态易失与跨节点失效**：Resilience4j 的重试计数与退避等待完全驻留在单机 JVM 内存与线程中——进程重启/Pod 缩容即永久丢失重试上下文，完全无法承载调度域常见的“1 分钟 / 10 分钟 / 1 小时指数退避重试 + 跨节点故障转移 + 控制台人工终止/审计”；
  2. **重试乘法风暴（Retry Amplification）**：若业务任务失败同时触发 Resilience4j 内部重试与调度引擎外层 `JobExecution` 状态机重试，极易造成 3 × 3 = 9 次隐式放大执行，且中间失败日志与尝试次数无法独立呈现在调度台；
  3. **并发控制与超时割裂**：调度引擎已通过数据库级并发配额（`max_concurrency` / 防重叠策略）与 `ExecutionLease` 租约超时回收统一管控全局并发与超时，引入 Resilience4j 的进程内 `Bulkhead`/`TimeLimiter` 只会制造本地与全局双轨限流的语义分裂。
- **唯一合理的边缘边界**：M2 `ateng-job-transport-http` 客户端向 Hub 发送心跳/日志上报时面对毫秒级瞬时网络抖动，用不到 30 行原生指数退避 + 抖动循环即可解决，完全无需引入 Resilience4j。

> **本节建议**：**推荐内核自研 6 位 Cron（测试期以 Spring `CronExpression` 对拍）**；**推荐在框架适配层软依赖接入 `micrometer-observation`（原生桥接 OpenTelemetry）**；**明确否决引入 `Resilience4j`**，由调度执行状态机内聚持久化重试、退避、超时与全局并发控制。

---

## 4. 维度二：M2/M3 可选中间件插件架构合理性深度评估

为防止“为了显得大而全而强行缝合重中间件”，本节基于“是否真正突破单库架构上限、是否破坏 RDBMS 单一事实源一致性、客户端与运维代价是否可控”三大判据，逐一审视 Redis、云原生日志存储与消息队列（MQ）的架构合理性。

```mermaid
flowchart LR
    subgraph Core["RDBMS 单一事实源 (M1 默认零中间件闭环)"]
        DB[("PostgreSQL / MySQL 8 / 信创库\nJobDefinition + JobExecution + SKIP LOCKED")]
    end

    subgraph Seam2["接缝二: ScheduleWakeupNotifier"]
        PGNotify["PG LISTEN/NOTIFY\n(零外部依赖 · PG 专属)"]
        RedisPubSub["Redis Pub/Sub (Lettuce)\n(全库通用 · 亚10ms唤醒 · 宕机回退DB轮询)"]
    end

    subgraph Seam3["接缝三: JobLogStore"]
        JdbcLog["JDBC 裁剪日志表\n(M1 默认)"]
        S3Log["S3 / MinIO 热缓冷归\n(M2 首选 · 低成本抗膨胀)"]
        LokiLog["Grafana Loki HTTP/WS\n(M2 首选 · 零SDK + 实时Tail)"]
        ESLog["ES / OpenSearch\n(M2+/M3 · 面向已有ELK企业)"]
    end

    subgraph Bypass["旁路只读扩展 (非调度主链路)"]
        EventSink["ExecutionEventSink\n(Webhook / Kafka / RocketMQ / RabbitMQ)"]
    end

    DB -->|"提交后发极简信号"| Seam2
    Seam2 -.->|"立刻唤醒 claimBatch\n(丢信号无损)"| DB
    DB -->|"日志接缝分流"| Seam3
    DB -.->|"终态只读单向事件广播"| Bypass
```

---

### 4.1 高并发触发加速与即时唤醒：`Redis` 三种定位拆解 vs PostgreSQL `LISTEN/NOTIFY`

#### 4.1.1 深度拆解 Redis 在关系库主控调度引擎中的三种定位

| Redis 架构定位 | 核心机制 | 一致性与故障表现 | 架构裁决 |
| :--- | :--- | :--- | :--- |
| **定位一：无状态轻量事件唤醒（Pub/Sub 优先，可选 Sharded Pub/Sub）** | RDBMS 保持 100% 事实源；新任务入库/就绪提交后，向频道 `ateng:wakeup:<worker_group>` 发布几十字节唤醒信号，闲置节点立即打断等待并执行 `claimBatch` | 据 [Redis Pub/Sub 官方文档](https://redis.io/docs/latest/develop/pubsub/)，Pub/Sub 为 **At-Most-Once（fire-and-forget）**。正因 DB 是唯一真源且保留 5~15s 低频兜底轮询，**Redis 宕机、网络闪断或丢消息 = 0 丢任务、0 双写不一致，毫秒级无感退化为纯 DB 轮询** | **强烈推荐（M2 真旗舰加分项）**：砍掉 90%+ 数据库空轮询 QPS，同时将手动触发/延迟任务/上游 DAG 接力的唤醒延迟压至 **< 10ms** |
| **定位二：Redis `ZSET` 延迟时间轮 / 主任务队列** | 将待执行任务 ID + 触发时间戳双写至 Redis `ZSET`，由调度节点 `ZRANGEBYSCORE` 轮询摘取 | **致命双写死局**：事务提交后写 Redis 失败会造成任务失踪；写 Redis 后事务回滚会制造幽灵任务；控制台暂停/删改 Cron 须同步清洗 ZSet；Redis AOF/RDB 重启丢最近 1s 数据后还须编写全量 DB↔Redis 对账重建引擎 | **明确坚决否决（典型缝合怪陷阱）**：在已有数据库 `next_fire_time` 索引 + `SKIP LOCKED` + 轻量唤醒下，引入 ZSet 延迟主队列弊远大于利 |
| **定位三：Redis 分布式锁 / `Redlock`** | 利用 Redis `SET NX PX` 或多实例 Redlock 充当任务防重抢占锁 | **架构伪需求且安全性劣于 RDBMS**：Martin Kleppmann 在经典分析 [*How to do distributed locking*](https://martin.kleppmann.com/2016/02/08/how-to-do-distributed-locking.html) 中已论证 Redlock 受 JVM GC Pause、时钟跳变与网络延迟影响，缺乏单调递增 Fencing Token，不适合承载正确性锁。而在 `ateng-job` 的 `SKIP LOCKED` + 行级 CAS `version` + `ExecutionLease` 体系下，RDBMS 本身已提供强一致互斥与天然 Fencing Token | **明确坚决否决（冗余伪需求）**：多一道外部故障面，却不提供任何超越数据库行锁的正确性保障 |

> **关于 Redis Pub/Sub vs Redis Streams 的精细权衡**：据 [Redis Streams 官方文档](https://redis.io/docs/latest/develop/data-types/streams/)，Streams 提供持久化日志与 Consumer Group 的 At-Least-Once 语义。但当 Redis 仅承担“**无状态唤醒信号（有活来了快去查 DB）**”职责时，持久化历史信号不仅毫无价值（旧唤醒信号过 5 秒即无意义），反而徒增 `MAXLEN ~` 裁剪、Consumer Group 死消费者清理（`XAUTOCLAIM`/`XDEL`）与内存占用；**标准 Pub/Sub（在 Redis 7+ 集群模式下优先支持 `SPUBLISH`/`SSUBSCRIBE` 分片广播以避免全节点风暴）** 才是最轻盈、零状态维护负担的最优选择。

#### 4.1.2 Java 客户端对比：`Lettuce` vs `Redisson`

| 维度 | `Lettuce`（`redis/lettuce`） | `Redisson`（`redisson/redisson`） |
| :--- | :--- | :--- |
| **基准版本（日期）** | `6.9.0.RELEASE`（2026-10-16） / `8.0.0.BETA2`（2026-11-23） | `redisson-4.9.0`（2026-12-10） |
| **许可证** | **`MIT`**（实测 [`redis/lettuce/LICENSE`](https://github.com/redis/lettuce/blob/main/LICENSE)，原 2023 年前曾用 Apache-2.0，无商业墙） | `Apache-2.0` 核心 + **Redisson PRO 商业闭源墙**（高阶集群故障转移、部分缓存/读写分离特性锁在 PRO） |
| **Spring Boot 生态契合** | `spring-boot-starter-data-redis` 官方默认客户端，可直接复用宿主现有 `RedisConnectionFactory` | 独立客户端栈，宿主已有 Lettuce 时会额外拉起第二套 Netty 连接池与线程组 |
| **实测运行时传递依赖** | 核查 [`redis/lettuce/pom.xml`](https://github.com/redis/lettuce/blob/main/pom.xml)：核心仅 `netty-common/handler/transport/resolver-dns`、`reactor-core`、`redis-authx-core`（Jackson/Pool2/Kotlin/Brave 等均为 `optional`） | 核查 [`redisson/redisson/pom.xml`](https://github.com/redisson/redisson/blob/master/redisson/pom.xml)：强制编译引入 `io.netty`（7+ 模块）、`reactor-core`、`io.reactivex.rxjava3:rxjava`、`com.esotericsoftware:kryo`、`org.yaml:snakeyaml`、`javax.cache:cache-api` 等巨量依赖 |
| **JDK 21+ 虚拟线程兼容** | Netty EventLoop 本身绑定平台线程；历史同步 API 存在少量 `synchronized` pinning 问题（见官方 [`#3085`](https://github.com/redis/lettuce/issues/3085) 推进 `ReentrantLock` 化，且 JDK 24 JEP 491 已从 JVM 层解除 pinning）；**关键优势在于 Pub/Sub 唤醒走纯异步监听器回调，零虚拟线程阻塞** | 内部重度封装同步阻塞 Future 与分布式锁等待原语，高并发虚拟线程下更易出现线程池饥饿与 pinning 隐忧 |

**结论**：M2 独立插件模块 `ateng-job-wakeup-redis` 坚定基于 **`Lettuce`**（并在 Spring 适配层优先复用宿主 `LettuceConnectionFactory`），**严禁引入 Redisson**。

#### 4.1.3 横向对比：PostgreSQL 原生 `LISTEN/NOTIFY`

- **独特优势**：零额外中间件、与事务强绑定（据 [PostgreSQL `NOTIFY` 官方文档](https://www.postgresql.org/docs/current/sql-notify.html)，事务内执行 `NOTIFY` 仅在事务成功 `COMMIT` 时才会派发，事务 `ROLLBACK` 自动丢弃通知，天生零双写！`River` 等 PG 调度标杆已验证其极高性价比）。
- **明确工程边界（一手文档核实）**：
  1. Payload 大小上限 `8000 bytes`（对几十字节的 `worker_group` 唤醒信号毫无压力）；
  2. **PgBouncer 事务连接池（`pool_mode = transaction`）不支持 `LISTEN/NOTIFY`**——监听端必须独占一条绕过事务池的直连长连接（Session 模式或直连 PG），在百节点以上规模需关注直连数配额；
  3. **仅限 PostgreSQL 生效**，无法覆盖 MySQL 8、Oracle、达梦 DM8 等其他受支持数据库。
- **双赢落地策略**：在接缝二 `ScheduleWakeupNotifier` 下同时支持两级可选增强——
  - **PostgreSQL 专属零中间件增强**：提供轻量内置 `PostgresListenNotifyWakeup`（默认关闭或按需一键开启，文档明确标注 PgBouncer 直连注意事项）；
  - **全数据库通用 M2 旗舰加速插件**：提供独立可选模块 `ateng-job-wakeup-redis`（基于 Lettuce Pub/Sub），无差别赋能 MySQL / PG / Oracle / 信创全库集群。

---

### 4.2 海量云原生日志存储插件（接缝三 `JobLogStore`）

#### 4.2.1 五大存储方案全景横向对比

| 评估维度 | `JDBC 裁剪日志表`（M1 默认） | `S3 / MinIO 对象存储`（热缓冷归） | `Grafana Loki`（HTTP/WS API） | `Elasticsearch / OpenSearch` | `ClickHouse` |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **典型官方客户端 / 版本 / 许可** | 标准 JDBC（零依赖） | [`aws-sdk-java-v2`](https://github.com/aws/aws-sdk-java-v2) `s3` `2.61.7`（`Apache-2.0`）或**自研极薄 SigV4 + JDK `HttpClient`** | **无需重型 SDK**：JDK 17 `HttpClient` 直调标准 HTTP/WS API（服务端 `v3.6.24` 为 AGPL-3.0，网络调用**零传染**） | [`elasticsearch-java`](https://github.com/elastic/elasticsearch-java) `v9.6.0`（`Apache-2.0`） / [`opensearch-java`](https://github.com/opensearch-project/opensearch-java) `v3.11.1`（`Apache-2.0`） | [`clickhouse-java`](https://github.com/ClickHouse/clickhouse-java) `client-v2` `v0.11.3`（`Apache-2.0`） |
| **客户端传递依赖体量** | **0 KB** | AWS SDK v2 `s3` 需引入 ~15+ `software.amazon.awssdk:*` 子模块（约 15~20 MB）；极薄 SigV4 方案则 **0 KB** | **0 KB**（仅依赖 JDK 17 标准库 `HttpClient` + `WebSocket`） | **偏重**：实测 `elasticsearch-java` 强制依赖 `rest5-client`、`jakarta.json-api`、`parsson`、`commons-logging`、`opentelemetry-api` 及 Jackson 2/3 | **较重**：实测 `client-v2/pom.xml` 强制依赖 `httpclient5`、`guava`、`gson`、`lz4-java`、`zstd-jni`、`commons-compress`、`RoaringBitmap`、`asm` |
| **高频追加写能力** | 中等（百万行级良好；日千万级以上易引起主库 I/O 与 WAL/Binlog 膨胀） | **不支持逐行追加**，须采用“热缓冲 + 终态/定时分段打包 `.jsonl.gz` 上传” | **极强**（批量 `POST /loki/api/v1/push` 写入压缩块至对象存储，无全文倒排索引写放大） | 强（`BulkProcessor` 5MB 攒批），但全文倒排索引建索引 CPU/内存消耗高 | **超强批量吞吐**（列存高压缩），但**严禁高频逐行小写入**（需攒批或服务端 Async Insert 避免 `Too many parts`） |
| **全文检索与关键词过滤** | 弱（仅 `LIKE`，大数据量慢） | **无原生跨任务全文检索**（单次执行按对象流式拉取 + 关键字过滤极快） | **中强**：LogQL 管道过滤 + **Loki 3.0+ Structured Metadata + Bloom Filter** 精准秒查单个 `execution_id` | **最强**：完整倒排索引、分词高亮、跨千万次执行复杂聚合检索 | 中等（SQL 聚合极强，全文分词检索弱于 ES，依赖 Bloom Filter / 跳数索引） |
| **实时 SSE 消费体验** | 良好（短轮询/事件触发推送最新游标行） | 须配合运行期热缓冲（内存/JDBC 临时区），归档后切换对象存储流式回溯 | **原生顶尖**：直连 **`GET /loki/api/v1/tail`（WebSocket）** 桥接前端 SSE，原生实时尾看 | 中等（受限于默认 `1s` refresh interval，实时流需轮询 `search_after`） | 弱（面向批分析，不适合亚秒级日志实时尾看） |
| **存储成本与企业运维门槛** | 运维门槛**最低**；长周期海量存储成本高 | **存储成本最低**（gzip 压缩 8~10x）；企业云对象存储/MinIO 普及率极高，几乎零新增运维 | **成本极低**（底层直接落对象存储，仅为 ES 的 1/5~1/10）；云原生 Prometheus/Grafana 体系普及度极高 | **运维门槛最高**（JVM GC 调优、分片/Mapping 爆炸、冷热节点治理、高内存账单） | 中高（运维难度低于 ES，但在通用中小业务团队的普及率远低于 S3/Loki/ES） |

#### 4.2.2 关键技术深挖与推荐落地顺位

1. **为什么 `S3 / MinIO` 与 `Grafana Loki` 并列成为 M2 第一梯队旗舰日志插件？**
   - **`S3 / MinIO`（热缓冷归模式）击中 80% 用户的第一刚需**：对于绝大多数任务调度场景，运维排查日志的动作是“打开某次失败的 `JobExecution` 详情页 → 实时尾看或完整回放/下载该次执行的日志”，而非像 ELK 那样全站全文搜索。采用 **“运行期轻热缓（JDBC 临时行/内存环）支撑实时 SSE + 终态/每 5MB 分段压缩 `.jsonl.gz` 归档 S3/MinIO 并立即清理热表”** 的架构，能以近乎零的新增运维成本彻底根除主库膨胀问题，兼容 AWS S3、MinIO、阿里云 OSS、腾讯云 COS、华为云 OBS 等一切 S3 兼容存储！
   - **`Grafana Loki` 是云原生时代的零依赖黑马**：历史上 Loki 最大的顾虑是把百万级 `execution_id` 放进 Stream Label 会引发索引基数爆炸（Cardinality Explosion）。但据 [Grafana Loki Structured Metadata 官方文档](https://grafana.com/docs/loki/latest/get-started/labels/structured-metadata/) 与 [Loki HTTP API 官方文档](https://grafana.com/docs/loki/latest/reference/loki-http-api/)，**Loki 3.0+ 已正式支持 Structured Metadata（`allow_structured_metadata: true`）**：Stream Label 仅保留极低基数的 `tenant_id`、`worker_group`、`job_code`，将高基数的 `execution_id`、`trace_id` 作为 Structured Metadata 附着于日志行并辅以 Bloom Filter 加速查询！更惊艳的是，Loki 的写入（`/loki/api/v1/push`）、历史查询（`/loki/api/v1/query_range`）与实时流（WebSocket `/loki/api/v1/tail`）全为标准开放协议，**基于 JDK 17 原生 `HttpClient` 即可打造零第三方依赖、零 AGPL 传染的 Apache-2.0 官方插件 `ateng-job-logstore-loki`**！
2. **关于 `Elasticsearch / OpenSearch` 与 `ClickHouse` 的克制定位**：
   - `Elasticsearch / OpenSearch` 适合**已有现成 ELK/OS 运维团队的中大型政企客户**（作为 M2 后期 / M3 独立插件 `ateng-job-logstore-es` 按需交付；且设计上可优先采用极简 REST HTTP/JSON 封装直接同时兼容 ES 7/8/9 与 OpenSearch 2/3，规避官方重型 Java Client 的版本割裂与依赖膨胀）。
   - `ClickHouse` 虽具备恐怖的列存吞吐与压缩比，但实测 `client-v2` 依赖较重（强拉 `Guava`/`Gson`/`httpclient5`）且不擅长实时逐行小写入与亚秒级 SSE 尾看，通用企业普及率不及 S3/Loki/ES，应列为**远期有条件可选**，不在 M2 分散研发精力。

> **本节建议（`JobLogStore` 推荐落地顺位）**：
> 1. **M1 默认**：`JDBC 裁剪日志表`（零中间件开箱即用）；
> 2. **M2 第一顺位主力插件**：`ateng-job-logstore-s3`（S3/MinIO 热缓冷归）+ `ateng-job-logstore-loki`（纯 JDK `HttpClient` 零依赖直连 HTTP/WS + Structured Metadata）；
> 3. **M2 后期 / M3 企业扩展**：`ateng-job-logstore-es`（同时兼容 Elasticsearch / OpenSearch）；
> 4. **远期有条件可选**：`ClickHouse`（按社区实际需求评估，暂不立项）。

---

### 4.3 高吞吐派发削峰（MQ 引入合理性深度拷问与 `Hatchet v1` 一手复盘）

#### 4.3.1 一手源码复盘：`Hatchet v1` 为何移除强制 RabbitMQ 转向纯 Postgres 队列？

在现代分布式调度引擎的演进史上，`Hatchet`（`hatchet-dev/hatchet`）从早期强制 `PostgreSQL + RabbitMQ` 转向 v1 / `Hatchet Lite` 默认纯 PostgreSQL 队列，是最具参考价值的一手工程样板。直接核查其官方源码与文档揭示了三层真相：

1. **源码铁证：默认自托管路径彻底移除强制 RabbitMQ**：
   - 核查 [`hatchet-dev/hatchet` `cmd/hatchet-lite/main.go`](https://github.com/hatchet-dev/hatchet/blob/main/cmd/hatchet-lite/main.go) 与 [`frontend/docs/content/docs/self-hosting/hatchet-lite.mdx`](https://github.com/hatchet-dev/hatchet/blob/main/frontend/docs/content/docs/self-hosting/hatchet-lite.mdx)：官方明确将 **`With Postgres (Default)`** 确立为默认体验，程序启动时当用户未显式配置 RabbitMQ 时自动设定 `SERVER_MSGQUEUE_KIND=postgres`，无需拉起 RabbitMQ 容器即可跑通完整调度与队列。
2. **Postgres 工程优化足以承接主流生产吞吐**：
   - 核查 [`hatchet-dev/hatchet` `frontend/docs/content/docs/self-hosting/improving-performance.mdx`](https://github.com/hatchet-dev/hatchet/blob/main/frontend/docs/content/docs/self-hosting/improving-performance.mdx) 与 v1 架构重构实践：通过**热队列表与监控可观测表物理隔离、范围/哈希分区表、Identity 主键、批量缓冲 I/O（bulk push/spawn）以及 `FOR UPDATE SKIP LOCKED`**，一台常规 4C8G PostgreSQL 实例即可承载**数百事件与工作流运行/秒**的吞吐量，完全覆盖 95%+ 企业的生产调度水位（对应 `ADR-0001` 的百级 QPS / 单日百万级执行目标）。
3. **最容易被误解的关键架构真相：即便启用 RabbitMQ，Hatchet 也从未把任务调度状态机交给 MQ**：
   - 核查 [`hatchet-dev/hatchet` `pkg/config/server/server.go`](https://github.com/hatchet-dev/hatchet/blob/main/pkg/config/server/server.go) 与 [`configuration-options.mdx`](https://github.com/hatchet-dev/hatchet/blob/main/frontend/docs/content/docs/self-hosting/configuration-options.mdx) 可见，`SERVER_MSGQUEUE_KIND`（`rabbitmq` / `postgres`）与 `SERVER_MSGQUEUE_PUBSUB_KIND`（`rabbitmq` / `postgres` / `nats`）承载的是**引擎内部控制面服务之间的事件/消息缓冲通道**；
   - **全部任务的队列归属、公平轮转并发、DAG 依赖、重试计数、租约分配与取消状态始终 100% 持久化于 PostgreSQL 中**，Worker 从未直接消费 RabbitMQ 队列来认领任务，而是由控制面基于数据库事实源受控下发！

#### 4.3.2 MQ（Kafka / RocketMQ / RabbitMQ）介入「调度派发主链路」的四大结构性破坏

若将 Kafka、RocketMQ 或 RabbitMQ 强行引入作为 `Hub → Worker` 的任务派发层或延迟主队列，会直接击穿任务调度领域最核心的四条架构不变量：

| 核心调度能力 | 在纯 RDBMS（`SKIP LOCKED` + Pull）下的自然实现 | 强行引入 Kafka / RocketMQ / RabbitMQ 派发后的结构性破坏 |
| :--- | :--- | :--- |
| **1. 任务取消（排队中 / 运行中）** | 排队中：`UPDATE status='CANCELLED'` 原子生效；运行中：置位 `cancel_requested=true`，随 `heartbeat` 毫秒级回传 Worker 触发协作取消 | **全面失效**：Kafka 为不可变提交日志；据 [Apache RocketMQ 延迟消息官方文档](https://rocketmq.apache.org/docs/featureBehavior/02delaymessage/)，消息一旦写入 Broker 定时轮即不可变、**不支持撤回或删除单条待触发延迟消息**；RabbitMQ 亦无法撤销已投递进消费者缓冲区的任务。系统被迫在消费者侧反查数据库状态二次丢弃，MQ 沦为毫无意义的冗余中转 |
| **2. 租约心跳与长任务自愈（`ExecutionLease`）** | 调度任务常耗时数分钟乃至数小时；Worker 每 15s 调用 `heartbeat` 顺延 `lease_until`，宕机超时自动回收重派 | **严重冲突**：Kafka `max.poll.interval.ms` 超时会引发整个 Consumer Group 灾难性 **Rebalance 风暴**（且长任务阻塞分区后续所有无关任务）；RabbitMQ 默认 30 分钟 Consumer Delivery Timeout 超时直接断链重投导致任务重复执行；均无法在心跳中双向透传取消信号 |
| **3. 全局防重叠、并发限流与动态优先级** | 认领 SQL 在同一事务内检查 `JobDefinition` 防并发重入标志、租户活跃并发上限，并按 `ORDER BY priority DESC, next_fire_time ASC` 动态抢占 | **彻底瓦解**：消息散落在不可变的 Kafka 分区/RocketMQ 队列中，无法动态重排优先级，也无法在拉取瞬间原子感知跨节点的全局运行态并发水位；要实现“单任务禁止重叠”，最终还是被迫回退到数据库锁或 Redis 锁 |
| **4. 业务同事务原子入队（`TransactionalEnqueue`）** | 据 [River Transactional Enqueueing 文档](https://riverqueue.com/docs/transactional-enqueueing)，业务表写入与 `JobExecution` 入库在**同一关系库 ACID 事务**提交，100% 消除双写不一致 | **彻底摧毁**：业务库与 MQ 分属两个独立存储，提交前发 MQ 会出现“事务回滚但幽灵任务已执行”，提交后发 MQ 会出现“进程崩溃导致任务永久丢失”；为了填坑又得引入本地消息表（Outbox Pattern）——**兜了一大圈本质上还是退回了关系库表队列** |

#### 4.3.3 清晰裁决：MQ 在 `ateng-job` 中的唯一健康边界

1. **作为“调度派发层 / 延迟任务队列层”**：**明确坚决否决**。无论是 Kafka、RocketMQ 还是 RabbitMQ，都不应进入 `ExecutionTransport` 主链路，也不应作为 M2/M3 可选派发插件分散架构精力与制造双状态泥潭。
2. **作为“可选的下游生命周期事件总线（`ExecutionEventSink` / Event Publisher）”**：**有条件保留至 M2/M3 外围可选扩展插件**。当 `JobExecution` 发生关键生命周期跃迁（如 `FAILED`、`TIMEOUT`、`DEAD_LETTER`、`SUCCEEDED`）时，通过物理隔离的旁路插件（Webhook / Kafka / RocketMQ / RabbitMQ）将标准事件 JSON 单向异步推送至企业现有消息总线，用于对接企业告警中台、监控大盘、审计落库或下游业务系统联动。该通道**纯单向只读旁路，与核心调度正确性完全解耦**，MQ 故障绝不影响任何一次任务调度。

---

## 5. 总览裁决参考矩阵（供下一阶段 HITL 拍板决策）

> 下表将本次全部调研对象收敛为清晰的三态建议分类，明确标注**推荐所属分层**、**适用触发条件**与**一票否决理由**，可直接作为下一张人工决策拍板工单的议题清单。

| 技术 / 中间件类别 | 推荐引入 / 保留（标明所属分层） | 有条件保留（适用边界与前置条件） | 明确建议否决（核心一票否决理由） |
| :--- | :--- | :--- | :--- |
| **1. Schema 自动建表与版本迁移** | **内核自研轻量幂等版本迁移器**（`storage-jdbc` 内核层，~150-250 行纯 JDBC，支持 `auto-migrate=false`） | — | **`Flyway`**（商业功能墙、官方无 DM8/KingbaseES 支持、嵌入式宿主 Flyway 版本撕裂与 `13.x` Jackson 3 冲突）；<br>**`Liquibase`**（5.0+ 已切换非 OSI **`FSL-1.1-ALv2`** 协议、强拉 Apache Commons/SnakeYAML 踩黑名单） |
| **2. DTO 自动推导 JSON Schema** | **内核极简 SPI + 框架适配层引入 `victools/jsonschema-generator`**（`spring-boot3-starter` 用 `4.38.x`、`spring-boot4-starter` 用 `5.0.x`，配 `jackson` + `jakarta-validation` 模块，Apache-2.0，仅多轻量 `classmate`） | 内核自带基础反射兜底实现（仅用于无 Spring 纯 Java 嵌入场景） | 试图仅凭纯反射手写完整 JSON Schema Draft 2020-12 推导器（复杂泛型/循环引用/校验注解维护黑洞） |
| **3. M2 跨服务通信框架（Hub ↔ Worker）** | **JDK 17 原生 `java.net.http.HttpClient` + JSON 长轮询**（M2 `ateng-job-transport-http` 独立插件，零依赖、穿透一切网关、虚拟线程友好） | 理论上预留 `ExecutionTransport` SPI 供远期极特殊内网场景扩展独立 `transport-grpc`（M2 不做） | **M2 默认 `gRPC`**（`grpc-netty-shaded` ~10 MB + 强拉黑名单 `Guava`/`protobuf-java` 污染业务宿主、K8s L4 长连接负载钉死陷阱、企业代理与抓包高门槛）；<br>**原生 `Netty` 私有协议**（冲突、安全、生态与维护成本全败） |
| **4. M3 条件分支表达式** | **内核自研零反射结构化条件树 JSON DSL**（M3 内核层，约 200 行纯 Java，100% 免疫 RCE/DoS，天然双向映射前端可视化构建器） | **`CEL (cel-java)`**（仅在 M3+ 确有复杂脚本表达式需求时，作为物理隔离的独立可选插件 `ateng-job-expr-cel`，隔离其 `Guava`/`protobuf`/`antlr4` 传递依赖） | **`AviatorScript`**（实测 `pom.xml` 为 **`LGPL`** 协议一票否决 + 历史沙箱逃逸）；<br>**`Spring SpEL`**（图灵完备强反射，持续高危 RCE CVE 注入风险） |
| **5. M3 DAG 编排底座** | **内核自研受控持久化数据库 DAG 状态机**（M3 内核层，扩展 2 张轻量拓扑/节点状态表，天然断点续跑与跨节点 Pull） | — | **`LiteFlow`**（进程内内存态规则编排架构错位、无原生分布式持久化检查点；实测 `pom.xml` 强制捆绑 `Hutool`/`Commons-*`/`QLExpress`/`Jackson 2` 全面踩爆黑名单） |
| **6. 调度原语（Cron）** | **内核自研纯 Java 6 位 Cron 解析器**（内核层零 Spring，支持 DST/时区与按需 `L/W/#`；`test` scope 借力 Spring `CronExpression` 作对拍基准） | — | 在内核层直接依赖 `spring-context` 的 `CronExpression`（破坏零 Spring 框架无关内核不变量） |
| **7. 可观测与弹性底座** | **`Micrometer Observation` 软依赖适配 + W3C `traceparent` 透传**（框架适配层 `@ConditionalOnClass` 自动桥接 OpenTelemetry，内核层仅留零依赖钩子 SPI） | M2 HTTP Transport 内置极简 ~30 行网络瞬时抖动退避重试 | **`Resilience4j`**（进程内内存态瞬时重试重启丢失、无法持久化退避、易与调度状态机叠加制造重试乘法风暴） |
| **8. 高并发触发加速与即时唤醒（接缝二）** | **`Redis Pub/Sub` 无状态轻量唤醒插件（`Lettuce` 客户端）**（M2 独立插件 `ateng-job-wakeup-redis`，MIT 协议、复用宿主连接、故障零丢任务自然回退 DB 轮询） | **`PostgreSQL LISTEN/NOTIFY`**（PG 专属零中间件内置唤醒选项，须明确 PgBouncer 事务池直连约束） | **`Redis ZSET` 延迟主队列**（RDBMS↔Redis 双写不一致与重建对账陷阱）；<br>**`Redis` 分布式锁 / `Redlock`**（`SKIP LOCKED` 架构下纯伪需求且缺乏 Fencing Token）；<br>**`Redisson`**（巨量依赖污染 + PRO 商业墙） |
| **9. 云原生海量日志存储（接缝三）** | ① M1 默认 **`JDBC 裁剪日志表`**；<br>② M2 主力 **`S3 / MinIO 热缓冷归插件`**（低成本终结 DB 膨胀）；<br>③ M2 主力 **`Grafana Loki 插件`**（纯 JDK `HttpClient` 零依赖 + WebSocket Tail + Structured Metadata） | ① **`Elasticsearch / OpenSearch 插件`**（M2 后期 / M3，面向已有 ELK/OS 集群企业，推荐轻薄 REST 封装兼容双生态）；<br>② **`ClickHouse 插件`**（远期按需，客户端依赖较重且非实时尾看强项） | 任何依赖执行器本地磁盘的日志方案；强制要求无日志中间件无法启动 |
| **10. 消息队列（Kafka / RocketMQ / RabbitMQ）** | —（不进入核心调度链路） | **下游生命周期事件总线 `ExecutionEventSink`**（M2/M3 外围可选只读旁路插件，单向异步广播终态/告警至 Kafka/RocketMQ/RabbitMQ/Webhook，故障零影响调度） | **MQ 作为调度派发层或延迟主队列**（一手复盘 `Hatchet v1` 移除强制 RabbitMQ 的教训：系统性破坏任务取消、长任务租约心跳、全局防重叠限流、动态优先级与同事务入队） |

---

## 6. 一手参考信源索引

### 维度一：成熟后端框架与底座
- **Flyway**：
  - 官方仓库与 `flyway-core/pom.xml`：<https://github.com/flyway/flyway> 、<https://github.com/flyway/flyway/blob/main/flyway-core/pom.xml>
  - 官方内置数据库模块目录：<https://github.com/flyway/flyway/tree/main/flyway-database>
  - 官方社区扩展库目录（实证无 DM8/KingbaseES）：<https://github.com/flyway/flyway-community-db-support>
  - Redgate Flyway 官方文档与版本能力矩阵：<https://documentation.red-gate.com/fd>
- **Liquibase**：
  - 官方仓库与 `FSL-1.1-ALv2` 许可证原文：<https://github.com/liquibase/liquibase> 、<https://github.com/liquibase/liquibase/blob/main/LICENSE.txt>
  - 2025-09 许可迁移官方公告：<https://www.liquibase.com/blog/strengthening-liquibase-community-for-the-future>
  - `liquibase-standard/pom.xml` 编译依赖：<https://github.com/liquibase/liquibase/blob/main/liquibase-standard/pom.xml>
- **JSON Schema 生成**：
  - `victools/jsonschema-generator` 官方仓库与双代际版本：<https://github.com/victools/jsonschema-generator> 、<https://github.com/victools/jsonschema-generator/releases/tag/v4.38.0> 、<https://github.com/victools/jsonschema-generator/releases/tag/v5.0.0>
  - `v5.0.0` 核心与扩展模块 `pom.xml`：<https://github.com/victools/jsonschema-generator/blob/v5.0.0/jsonschema-generator/pom.xml> 、<https://github.com/victools/jsonschema-generator/blob/v5.0.0/jsonschema-module-jackson/pom.xml> 、<https://github.com/victools/jsonschema-generator/blob/v5.0.0/jsonschema-module-jakarta-validation/pom.xml>
- **跨服务通信（HttpClient vs gRPC）**：
  - JDK 17 `java.net.http.HttpClient` 官方文档：<https://docs.oracle.com/en/java/javase/17/docs/api/java.net.http/java/net/http/HttpClient.html>
  - Kubernetes 官方博客 *gRPC Load Balancing on Kubernetes without Tears*：<https://kubernetes.io/blog/2018/11/07/grpc-load-balancing-on-kubernetes-without-tears/>
  - `grpc/grpc-java` 官方仓库：<https://github.com/grpc/grpc-java>
- **表达式与编排底座**：
  - `cel-expr/cel-java` 官方仓库：<https://github.com/cel-expr/cel-java>
  - `killme2008/aviatorscript` 官方仓库与 `pom.xml`（LGPL 实证）：<https://github.com/killme2008/aviatorscript> 、<https://github.com/killme2008/aviatorscript/blob/master/pom.xml>
  - `dromara/liteflow` 官方仓库与 `liteflow-core/pom.xml`（依赖实证）：<https://github.com/dromara/liteflow> 、<https://github.com/dromara/liteflow/blob/master/liteflow-core/pom.xml>
- **Cron、观测与弹性**：
  - Spring Framework `CronExpression.java` 源码：<https://github.com/spring-projects/spring-framework/blob/main/spring-context/src/main/java/org/springframework/scheduling/support/CronExpression.java>
  - Micrometer Observation 官方文档与仓库：<https://docs.micrometer.io/micrometer/reference/observation.html> 、<https://github.com/micrometer-metrics/micrometer>
  - OpenTelemetry Java 官方仓库：<https://github.com/open-telemetry/opentelemetry-java>
  - Resilience4j 官方仓库：<https://github.com/resilience4j/resilience4j>

### 维度二：M2/M3 可选中间件插件评估
- **Redis 与数据库原生唤醒**：
  - Redis Pub/Sub 与 Streams 官方语义文档：<https://redis.io/docs/latest/develop/pubsub/> 、<https://redis.io/docs/latest/develop/data-types/streams/>
  - Martin Kleppmann *How to do distributed locking*（Redlock 经典分析）：<https://martin.kleppmann.com/2016/02/08/how-to-do-distributed-locking.html>
  - `redis/lettuce` 仓库、MIT 许可证、`pom.xml` 与虚拟线程 Issue：<https://github.com/redis/lettuce> 、<https://github.com/redis/lettuce/blob/main/LICENSE> 、<https://github.com/redis/lettuce/blob/main/pom.xml> 、<https://github.com/redis/lettuce/issues/3085>
  - `redisson/redisson` 仓库与 `redisson/pom.xml`：<https://github.com/redisson/redisson> 、<https://github.com/redisson/redisson/blob/master/redisson/pom.xml>
  - PostgreSQL `NOTIFY` 官方文档：<https://www.postgresql.org/docs/current/sql-notify.html>
- **云原生日志存储**：
  - AWS SDK for Java v2（S3）：<https://github.com/aws/aws-sdk-java-v2> 、<https://github.com/aws/aws-sdk-java-v2/blob/master/services/s3/pom.xml>
  - Grafana Loki 官方仓库、HTTP/WebSocket API 与 Structured Metadata 文档：<https://github.com/grafana/loki> 、<https://grafana.com/docs/loki/latest/reference/loki-http-api/> 、<https://grafana.com/docs/loki/latest/get-started/labels/structured-metadata/>
  - Elasticsearch Java Client 与 OpenSearch Java Client：<https://github.com/elastic/elasticsearch-java> 、<https://github.com/elastic/elasticsearch-java/blob/main/java-client/build.gradle.kts> 、<https://github.com/opensearch-project/opensearch-java>
  - ClickHouse Java `client-v2`：<https://github.com/ClickHouse/clickhouse-java> 、<https://github.com/ClickHouse/clickhouse-java/blob/main/client-v2/pom.xml>
- **消息队列与 Hatchet v1 / River 工程复盘**：
  - `hatchet-dev/hatchet` 官方仓库：<https://github.com/hatchet-dev/hatchet>
  - Hatchet Lite 默认切换 `SERVER_MSGQUEUE_KIND=postgres` 源码与文档：<https://github.com/hatchet-dev/hatchet/blob/main/cmd/hatchet-lite/main.go> 、<https://github.com/hatchet-dev/hatchet/blob/main/frontend/docs/content/docs/self-hosting/hatchet-lite.mdx>
  - Hatchet 性能调优与队列配置源码：<https://github.com/hatchet-dev/hatchet/blob/main/frontend/docs/content/docs/self-hosting/improving-performance.mdx> 、<https://github.com/hatchet-dev/hatchet/blob/main/frontend/docs/content/docs/self-hosting/configuration-options.mdx> 、<https://github.com/hatchet-dev/hatchet/blob/main/pkg/config/server/server.go>
  - River 同事务入队官方文档：<https://riverqueue.com/docs/transactional-enqueueing>
  - Apache RocketMQ 定时/延迟消息官方文档：<https://rocketmq.apache.org/docs/featureBehavior/02delaymessage/>
