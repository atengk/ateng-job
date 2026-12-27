---
status: accepted
date: 2026-12-27
---

# ADR-0002：后端核心技术栈、纯自研 JDBC 内核与分层依赖治理

为支撑 [ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md) 确立的“嵌入式极简起步 + 插件化云原生升维”融合定位，同时应对 Spring Boot 3.5（Jackson 2）与 Spring Boot 4.0+（Jackson 3 `tools.jackson`）的生态代差并严守零依赖污染红线，我们决定采用 **Java（JDK 17 LTS 最低编译基线，全链路采用 `ReentrantLock` 原生兼容 JDK 21+ 虚拟线程）**、**基于标准 JDBC 精简自研框架无关调度内核**，并以 **Apache Maven 3.9+（配 `./mvnw`）** 组织多模块构建与分层依赖隔离：

- **内核层（`core` / `engine` / `storage-jdbc`）**：严格保持零 Spring、零 ORM、零中间件客户端、零杂牌工具包与零 Lombok 的极致纯净（运行时仅依赖 **JDK 17 标准库 + `slf4j-api`**），内置纯 Java 轻薄 6 位标准 Cron 解析器，并通过极薄 SPI 隔离宿主事务（`ConnectionProvider`）、JSON 编解码（`JobJsonCodec`）以及三大演进接缝（触发加速、日志存储、执行传输）。
- **宿主框架适配层**：M1 首发 **Spring Boot 3.5.x + Servlet / Spring WebMVC** 薄 Starter（复用宿主 Web 容器、事务管理器与 Jackson，不同时双写 Reactive WebFlux 控制器），架构上天然预留未来以极薄适配层兼容 Spring Boot 4 及非 Spring Java 框架的能力。
- **官方可选插件层（M2+ 按需引入）**：经专项调研与决策评审通过的优质中间件插件（如 Redis 加速、对象存储/检索日志、HTTP 远程传输等）必须以**物理独立的 Maven 子模块**交付，仅允许引入对应中间件的官方成熟客户端，绝不反向渗透进内核层或默认 Starter 依赖树。

## Considered Options

- **Go / Rust 独立后端内核**：已被否决。虽然适合纯独立中心，但无法以进程内库方式零额外进程嵌入 Java / Spring Boot 宿主，更无法共享宿主 JDBC 连接实现业务同事务原子入队（`TransactionalEnqueue`）。
- **基于 `db-scheduler` 作为底层内核薄封装**：已被否决。`db-scheduler` 采用单表活体队列模型（完成即删/覆写，无历史/日志/在线定义管理与多租户位），与本项目的 `JobHandler → JobDefinition（DB-Wins）→ JobExecution` 三层解耦模型及未来三大插件接缝存在根本阻抗，强行外挂会引发双状态同步泥潭（详见 [scheduler-frameworks-landscape.md](https://github.com/atengk/ateng-job/blob/research/scheduler-frameworks-landscape/docs/research/scheduler-frameworks-landscape.md)）。
- **内核层直接绑定 Spring Framework 6（`spring-jdbc`）与 Jackson 2**：已被否决。会使内核永久锁死在 Spring 6 与 `com.fasterxml.jackson` 上，跨 Spring Boot 4（`tools.jackson`）时需重构或双线维护内核。
- **引入第三方 Cron / 通用杂牌工具包（如 `cron-utils`、Hutool、Guava、Lombok、MyBatis-Plus）**：已被否决。零散工具包与重量级 ORM 会污染三方宿主依赖树并埋下传递冲突与 CVE 风险；Java 17 原生 `record` 与标准库足以支撑内核编解码与建模。

## Consequences

- **三层依赖门禁**：
  1. **内核层白名单**：仅限 JDK 17 标准库 + `slf4j-api`；
  2. **框架适配层白名单**：仅限成熟框架底座（Spring Boot / Spring WebMVC / Spring TX 桥接、复用宿主 Jackson、可选 `micrometer-core`）；
  3. **独立可选插件层白名单**：仅允许引入经决策工单批准的官方成熟中间件客户端，禁止通过默认 Starter 隐式传递；
  4. **全局黑名单**：Hutool、Guava、Apache Commons-*、Lombok、MyBatis/MyBatis-Plus/JPA/Hibernate、Netty（除非未来经专项评估在独立插件层显式豁免）。
- **测试层基线**：仅 `test` scope 引入 JUnit 5 + AssertJ + Testcontainers（多库及未来可选中间件真集成验证）+ H2。
- **自研 6 位 Cron 解析器测试义务**：必须在 CI 中覆盖闰年、月末、跨时区夏令时（DST）、周日 `0/7` 边界与非法表达式校验。
- **跨代际平滑演进红利**：未来适配 Spring Boot 4 只需新增薄 Starter 适配自动装配与 `tools.jackson`，核心调度内核与全部插件零修改。
