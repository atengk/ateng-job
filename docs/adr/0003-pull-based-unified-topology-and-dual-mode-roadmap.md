---
status: accepted
date: 2026-12-27
---

# ADR-0003：Pull 拉取驱动统一拓扑、三大插件接缝与 M1/M2/M3 演进路线

在 [ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md)（B+C 融合定位）与 [ADR-0002](./0002-backend-tech-stack-and-dependency-governance.md)（纯 Java/JDBC 框架无关内核与分层依赖治理）的基础上，为彻底打通“零额外进程嵌入三方系统”与“集成多类优质中间件的旗舰分布式调度中心”两种形态，同时规避单人 + AI Agent 一次性并行开发导致的战线失控，我们决定采用 **Pull 拉取驱动（`claim → heartbeat → appendLogs → complete`）统一内核**、**三正交节点角色开关**（`scheduler.enabled` / `worker.enabled` / `console.enabled`）、**数据库原生 Active-Active 无选主多活调度**，并围绕 **三大一等插件接缝（Seam）** 按 **M1 → M2 → M3** 积木式里程碑演进：

- **M1（嵌入式核心闭环 — 兑现 B 形态与三大接缝基座）**：交付 ① **嵌入式 P2P 集群**（零额外进程，多副本直连同库）与 ② **共享库独立调度控制台壳**（无业务代码，直连同库统一运维）；三大接缝全部提供零中间件默认 JDBC 实现，立刻可投产。
- **M2（旗舰分布式中心与优质中间件插件 — 兑现 C 形态）**：基于 M1 预留的三大接缝零重构装入独立跨库 `ateng-job-server` + `worker-starter`（HTTP Pull 传输插件），以及经专项评估通过的官方免费开源中间件插件（触发唤醒/调度加速插件、云原生海量日志存储插件等）。
- **M3（高阶编排与计算能力跃迁）**：在稳定内核与观测底座之上，按能力裁剪裁决结果增量交付高阶编排能力（如动态切片、轻量 JSON DAG、业务日历等）。

## Considered Options

- **传统 Hub 主动 Push 推送式双模（如 XXL-JOB / 早期草案设想）**：已被否决。Hub 主动向 Worker 推送迫使系统自建服务注册中心、心跳摘除、多种负载均衡路由算法、双向入站防火墙打通与反向 HTTP 取消通道，并使嵌入式本地抢占与远程推送分裂为两套完全不同的状态机。
- **M1 一口气交付嵌入式 + 跨库中心 + 多套中间件插件 + 全套高阶编排**：已被否决。虽然愿景宏大，但首版验证矩阵与调试面指数级膨胀，极易陷入“每项都做了但每项都不稳”的半成品陷阱；拆分为可独立投产的 M1/M2/M3 里程碑可确保每一步都有扎实的可用成品。
- **单点选主（Leader Election）驱动定时触发扫描**：已被否决。选主引入租约脑裂与主备切换空窗；多节点 Active-Active 直接依托数据库行级原子推进与抢占锁协同更简单且无单点故障。

## Consequences

### 1. M1 必须严格守住的 5 项架构不变量（防遗忘契约）

为确保 M1 落地后，M2 跨库双模升维与官方中间件插件装配**零内核重构、零表结构推倒、零业务 `JobHandler` 改造**，M1 设计与实现必须强制遵守以下 5 条架构不变量：
1. **接缝一 — 执行传输接缝（`ExecutionTransport`）**：Worker 执行循环只能通过单一深模块接口 `ExecutionTransport` 执行四项原语——`claimBatch`（按 `WorkerGroup` 与本地 `JobHandler` 能力集批量领任务）、`heartbeat`（续期 `ExecutionLease` 并**带回协作式取消标志**）、`appendLogs`（批量上报结构化日志）与 `complete`（上报终态与结果）；M1 仅交付 **`DirectJdbcTransport`**，严禁 Worker 逻辑绕过该接缝直接读写数据库。
2. **接缝二 — 触发唤醒与调度加速接缝（`ScheduleWakeupNotifier` / 触发协调接缝）**：调度扫描与延迟任务就绪唤醒必须通过清晰接缝解耦，M1 默认提供纯数据库轮询（含可选数据库原生通知或自适应退避）；严禁把“强依赖 DB 定时轮询”硬编码死在执行路径中，为 M2 经评估通过的轻量唤醒/加速插件（如 Redis 或其他方案，具体形态由 M2 中间件评审拍板）留出无侵入接入位。
3. **接缝三 — 云原生日志存储接缝（`JobLogStore`）**：执行日志的批量写入、分页回溯与实时流式订阅（SSE）必须完全封装在 `JobLogStore` 接缝之后，严禁依赖执行器本地磁盘；M1 默认交付纯 JDBC 裁剪日志表实现，M2 按评估结论零重构插拔云原生日志插件（如对象存储 / 检索型存储等）。
4. **原生数据模型预埋列与三正交角色开关**：核心表从 M1 第一天起必须原生包含 `tenant_id`、`worker_group`（单应用默认零配置隐式对齐）、`lease_owner` / `lease_until` 与 `cancel_requested`；内核代码不得假设调度器、执行器与控制台在同一 JVM 内，`scheduler.enabled` / `worker.enabled` / `console.enabled` 三开关独立生效。
5. **明确事务语义边界**：同库嵌入式模式原生提供 `TransactionalEnqueue` 原子同事务入队；跨库远程 Worker 模式下业务主动派发走显式 HTTP 入队，不伪装跨库分布式事务。

### 2. M2 旗舰分布式中心与中间件插件演进清单（防遗忘跟踪，具体中间件以专项评估结论为准）

待 M1 嵌入式闭环稳定并经真实项目验证后，承接以下 M2 清单（各中间件具体选型由专项调研与决策工单正式裁决）：
- [ ] **跨库同源双模传输与独立中心**：新增 `ateng-job-transport-http`（JDK 17 原生 `HttpClient` 单向出站长轮询 + Token/HMAC 鉴权与幂等键，Worker 零入站端口）、Hub 侧 `/internal/worker/*` 端点、`ateng-job-worker-spring-boot-starter`（零 DB 依赖）与 `ateng-job-server` 独立发行壳；
- [ ] **触发加速 / 唤醒插件**：按《M2/M3 中间件合理性评估》拍板结果，在接缝二落地官方 Apache-2.0 开源插件；
- [ ] **云原生海量日志存储插件**：按《M2/M3 中间件合理性评估》拍板结果，在接缝三落地官方 Apache-2.0 开源日志插件（彻底突破单库日志容量与检索瓶颈）；
- [ ] **广义广播与集群可观测增强**：如需跨库广播，在 Hub 侧依托轻量节点心跳过期表派发子 `JobExecution`（仍复用 Pull 认领），并完善全链路 OpenTelemetry / Micrometer 观测生态。
