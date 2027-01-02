# ateng-job 项目级 AI Agent 协作与工程准则

`ateng-job` 是完全独立演进的 Apache-2.0 全开源任务调度平台（Maven `io.github.atengk`，Java 根包 `io.github.atengk.job`），采用“嵌入式极简起步 + 插件化云原生升维”架构。所有参与本仓库设计、编码、评审与运维的 Agent 均须以本文档为执行基准。

---

## 1. 按需查阅上下文指针 (Progressive Disclosure)

不要凭记忆复述或猜测架构约定；触及以下任意工作分支前，先读取对应单一真源文档：

| 触发场景 | 必读真源文档 |
| :--- | :--- |
| 命名任何领域实体、状态、API、表列或测试用例 | [CONTEXT.md](./CONTEXT.md)（严格遵循术语表，避开 `_Avoid_` 同义词） |
| 确认 M1 / M2 / M3 里程碑范围、四大接缝与 M1 预留列 | [docs/ROADMAP.md](./docs/ROADMAP.md) |
| 权衡产品定位、多库兼容阶梯或 DB-Wins 运行态真源 | [ADR-0001](./docs/adr/0001-product-positioning-and-embedded-first-baseline.md) |
| 修改 Maven 依赖、拆分模块或编写内核 / JDBC 代码 | [ADR-0002](./docs/adr/0002-backend-tech-stack-and-dependency-governance.md) 与 [ADR-0006](./docs/adr/0006-frameworks-middleware-plugins-and-virtual-threads.md) |
| 设计节点拓扑、执行循环、心跳租约或跨库传输接口 | [ADR-0003](./docs/adr/0003-pull-based-unified-topology-and-dual-mode-roadmap.md) |
| 实现执行状态机、`bizKey` 幂等、重试或 Retention 清理 | [ADR-0004](./docs/adr/0004-capability-boundaries-and-execution-lifecycle.md) |
| 开发控制台界面、SSE 日志流、动态表单或 `iframe` 嵌入 | [ADR-0005](./docs/adr/0005-frontend-tech-stack-and-embedded-console-delivery.md) |
| 配置工程模块、CI 门禁、测试金字塔、示例或服务端发行物 | [ADR-0007](./docs/adr/0007-project-coordinates-server-distribution-and-dx-standards.md) |
| 设计物理表结构、跨库 `bizKey` 唯一键、时钟配额或零表细粒度权限 | [ADR-0008](./docs/adr/0008-storage-schema-clock-and-auth-invariants.md) |
| 权衡二维隔离（拒绝 `Namespace`）、自定义方言 SPI、动态 `JobClient` 或独立态解锁边界 | [ADR-0009](./docs/adr/0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md) |
| 实现 M2 跨库 HTTP 长轮询、远程 Worker 鉴权、插件 Enforcer 分层、相对 `loader.path` 或 Redis/Loki/S3/MQ 插件 | [ADR-0010](./docs/adr/0010-m2-distributed-transport-plugin-governance-and-middleware-architecture.md) |
| 实现 M2 `BROADCAST` 父子广播、`ExclusionCalendar`、`DefinitionRevision` 审计回滚、`HttpJob` 或 `V002` 迁移 | [ADR-0011](./docs/adr/0011-m2-broadcast-calendar-revision-and-http-job-contracts.md) |
| 实现 M3 `DynamicSharding`、`WorkflowDefinition`/`WorkflowRun`/`WorkflowRevision`、断点续跑、`output_json` 或 `V003` 迁移 | [ADR-0012](./docs/adr/0012-m3-dynamic-sharding-workflow-dag-and-v003-storage-contracts.md) |
| 实现 M3 ES/ClickHouse 纯 JDK 日志与全局检索、`cel-java` 表达式沙箱插件或前端 `@xyflow/react` 懒加载治理 | [ADR-0013](./docs/adr/0013-m3-es-clickhouse-cel-plugins-and-xyflow-governance.md) |
| 实现独立 `ateng-job-server` `ACCESS_TOKEN` 模式、专属 `SERVER_AUTH_V001` 迁移或「访问令牌」管理菜单 | [ADR-0014](./docs/adr/0014-server-managed-access-tokens-and-zero-user-boundary.md) |
| 判断 `1.x` 公开 API/SPI 兼容边界、内部实现免锁范围、废弃策略、Spring Boot 3/4 适配路线或安全支持窗口 | [ADR-0015](./docs/adr/0015-v1-semver-compatibility-and-support-policy.md) |
| 实现默认 `node-id` 端口防撞派生、离线 `WorkerNode` 生命周期与清理权限、`V004` 节点观测与索引或控制台统一交互基线 | [ADR-0016](./docs/adr/0016-console-ux-worker-node-lifecycle-and-v004-observability.md) |
| 复核选型背后的业界竞品、许可证与源码实证 | [docs/research/](./docs/research/) |

---

## 2. 不可妥协的架构不变量

### 后端内核与依赖分层
- **三层物理依赖隔离**：
  1. **内核层（`core` / `storage-jdbc` / `engine`）**：仅使用 **JDK 17 标准库（含 `record`）+ `slf4j-api`**，零 Spring、零 ORM、零 Lombok、零第三方工具包；内置纯 Java 6 位 Cron 解析器与轻量幂等 JDBC 迁移器；
  2. **框架适配层（`admin-api` / `spring-boot-starter`）**：通过 `ConnectionProvider`、`JobJsonCodec`、`JobSchemaGenerator` 等 SPI 桥接宿主事务、Jackson 2/3（M1 首发 Spring Boot 3.5 WebMVC，预留 Spring Boot 4 适配位）、`victools/jsonschema-generator` 与可选 `Micrometer`；
  3. **独立插件层（`ateng-job-plugins/`）**：经批准的 M2/M3 可选插件（`HttpPullTransport`、`Lettuce` Redis 无状态唤醒、纯 JDK `HttpClient`/WS `Loki 3.0+`、`S3/MinIO`、`ES/OpenSearch`、`ClickHouse`、`cel-java` 表达式沙箱、旁路事件总线）物理独立，绝不通过默认 Starter 隐式传递。
- **零杂牌与零传染红线**：全局禁止引入零散工具包（Hutool、Guava、Apache Commons-*）、重量级 ORM（MyBatis/JPA/Hibernate）、Lombok、Resilience4j、Flyway/Liquibase 5、Aviator、LiteFlow、Redisson 及任何 GPL/LGPL/FSL 非 OSI 传染性依赖。
- **JDK 21 / JDK 25 虚拟线程一等兼容**：保持 JDK 17 最低编译兼容；凡含阻塞 I/O 的临界区统一使用 `ReentrantLock`（规避 `synchronized` 导致 Carrier Pinning），并发槽位采用 `Semaphore` 背压，`ThreadLocal` 仅存轻量上下文、严禁缓存大对象。

### 数据主权、插件接缝与演进契约
- **RDBMS 唯一事实源**：默认启动路径仅依赖单个关系数据库（PostgreSQL / MySQL 8+ / MariaDB 走 `FOR UPDATE SKIP LOCKED` 快路径；达梦 / 人大金仓 / Oracle 走 ANSI SQL + 乐观锁降级）；严禁将消息队列或 Redis ZSet 引入调度派发主链路。
- **严守四大插件接缝**：Worker 与引擎代码只能经由 `ExecutionTransport`、`ScheduleWakeupNotifier`、`JobLogStore`、`ExecutionEventSink` 协作，日志严格脱离执行器本地磁盘。
- **守住 M1 零返工预留与运行态语义**：保持 `JobDefinition`（DB-Wins，重启不覆盖运维在线配置）与 6 态不可变 `JobExecution`（`attempt` 分段留痕、人工重跑派生新实例）解耦；原生保留 `tenant_id`、`worker_group`、`calendar_key`、`biz_key`、`lease_*`、`cancel_requested`、`target_node_id`、`parent_execution_id`、`root_execution_id` 及 `WorkerNode` 心跳表；内核不得假设调度器、执行器与控制台处于同一 JVM。

### 前端控制台与宿主嵌入
- **极简成熟底座**：使用 **React 19 + TypeScript（严格模式）+ Vite + pnpm + Tailwind CSS v4 + `shadcn/ui (@base-ui/react)` + `lucide-react` + TanStack（Table / Virtual / Query）+ React Router + 按需 ECharts 6**（M3 按需懒加载 `@xyflow/react`）。
- **浏览器原生优先**：使用原生 `fetch() + ReadableStream + TextDecoderStream` 实现带鉴权与租户头的 SSE 日志流，自研轻薄 JSON Schema 表单渲染器，使用原生 `Intl.DateTimeFormat`；禁止引入 `axios`、`lodash`、`moment`/`dayjs`、`Redux`/`Zustand`、`Formily`/`RJSF`。
- **交付与联编边界**：一套静态构建同时服务单 Jar 内置 SPA（`base: './'` + Hash 路由）与免登通信 `iframe`（`postMessage` 内存态 Token 续期 + `CSP frame-ancestors` + `?theme=` 显式主题同步），不提供 Shadow DOM Web Component；Maven 默认跳过前端编译，仅 `-Pbuild-ui` 触发联编。

---

## 3. 分支协作、提交与交付验收标准

### GitHub Flow 与规范提交
- **短命特性分支**：所有开发从最新 `main` 切出短命分支（`feat/*`、`fix/*`、`docs/*`、`ci/*`、`refactor/*`），严禁直接在 `main` 上开发；PR 标题遵守 Conventional Commits，CI 全绿后通过 **Squash and merge** 合入主干（合入自动删源分支）。
- **精准暂存与门面脚本**：必须逐路径显式暂存（`git add <file-path>`），严禁 `git add .` 或 `-A`；统一通过 [scripts/commit.sh](./scripts/commit.sh) 提交：
  - 格式：`<type>(<scope>): <清晰中文描述>`，多项改动用 `-l/--item` 逐条列出，工单用 `-c/--close` 或 `-i/--issue` 生成标准 `Closes #ID` / `Refs #ID` Git Trailer；
  - 演练预览：`bash scripts/commit.sh -n`；自动推送追加 `-p -y`，授权受控变基追加 `-r/--rebase`。

### 交付、文档与安全底线（全部满足方可视为完成）
1. **语言与文件规范**：对话、文档、注释与提交信息统一使用自然中文（代码标识符、命令、专有名词与报错堆栈保持英文）；仓库内 Markdown 必须 UTF-8 无 BOM + LF 换行，文档互链统一使用相对路径（`./`、`../`）与标准 HTTPS URL（不写本机绝对路径或本地文件协议链接），正文脱离对话上下文独立可读。
2. **特性即文档三板斧**：新增能力、对外接口或配置变更须在同一 PR 同步交付配套文档与可运行用例，并完整覆盖：① 一句话场景痛点、② 复制即用的最小配置/代码、③ 预期输出/响应/落库形态。
3. **验证闭环**：修改源码、脚本或配置后，提交前必须执行最小范围验证（编译、单测/对拍、Lint 或链接校验），如实报告结果，绝不虚报通过。
4. **零凭据落盘**：源码、配置、文档与脚本中凭据统一使用大写占位符（如 `YOUR_API_TOKEN`、`user@example.com`）或环境变量（`${API_KEY}`），严禁硬编码任何真实密钥或个人敏感凭据。
5. **本地 Docker 依赖服务使用**：开发、联调与验证过程需要数据库（如 PostgreSQL、MySQL、MariaDB、达梦 DM8、人大金仓、Oracle）或中间件（如 Redis、Grafana Loki、MinIO/S3、Kafka、RabbitMQ、RocketMQ 等）时，可直接使用本机 Docker（`docker` / `docker compose` / Testcontainers）拉起并操作对应容器实例；临时容器在验证结束后应及时清理，避免端口占用或脏状态影响后续任务。

---

## Agent skills

### Issue tracker

本仓库使用 GitHub Issues（`atengk/ateng-job`，通过 `gh` CLI 操作）作为工单、里程碑与规格追踪器。详见 [docs/agents/issue-tracker.md](./docs/agents/issue-tracker.md)。

### Triage labels

使用默认的 5 个标准分诊标签（`needs-triage`、`needs-info`、`ready-for-agent`、`ready-for-human`、`wontfix`）。详见 [docs/agents/triage-labels.md](./docs/agents/triage-labels.md)。

### Domain docs

采用单上下文（`single-context`）领域文档布局，已沉淀根目录 [CONTEXT.md](./CONTEXT.md) 与 [docs/adr/](./docs/adr/)（`ADR-0001` ~ `ADR-0016`）。详见 [docs/agents/domain.md](./docs/agents/domain.md)。
