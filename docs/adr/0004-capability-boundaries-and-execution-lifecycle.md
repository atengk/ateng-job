---
status: accepted
date: 2026-12-27
---

# ADR-0004：核心能力里程碑裁剪、不可变执行状态机与零返工预留契约

在 [ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md) ~ [ADR-0003](./0003-pull-based-unified-topology-and-dual-mode-roadmap.md) 锁定“嵌入式极简起步 + 插件化云原生升维”定位与 Pull 统一内核后，为防止首版出现状态机膨胀失控、同时确保后续演进零表结构推倒，我们正式确立 **M1 / M2 / M3 三阶能力边界**、**不可变 6 态 `JobExecution` 生命周期**、**活跃态 `bizKey` 幂等边界**与 **内置小批量 Retention 自清理底线**。

### 1. 三阶能力里程碑矩阵

| 里程碑 | 必做核心能力 | 架构定位与演进目标 |
| :--- | :--- | :--- |
| **M1（嵌入式核心闭环）** | 6 位 Cron（含显式时区与未来 N 次预演）、`FIXED_RATE`/`FIXED_DELAY`/`MANUAL`、**一次性/延迟任务 `ONE_SHOT`（含 `TransactionalEnqueue` 同事务入队与按 `bizKey` 幂等/改期/取消/重跑）**、`OverlappingPolicy`（`SKIP`/`QUEUE`/`CONCURRENT`/`CANCEL_PREVIOUS`）、`MisfirePolicy`（`IGNORE`/`FIRE_ONCE`）、`ExecutionLease` 心跳续期与宕机 Failover、退避重试（含致命异常短路）、硬超时与协作式取消、结构化日志（JDBC `JobLogStore` + SSE 流）、三阶防风暴告警 SPI、**Code-First 元数据自发现 + DTO 自动推导参数表单 Schema**、`WorkerNode` 存活登记与 `CLUSTER` 执行模式、**热冷隔离与内置小批量 Retention 自动清理** | 零重中间件即交付完整生产可用性与核心差异化体验，首版可直接投产 |
| **M2（旗舰分布式与运维治理）** | 跨库远程 Worker 传输与独立 `ateng-job-server`（见 [ADR-0003](./0003-pull-based-unified-topology-and-dual-mode-roadmap.md)）、经评审通过的官方开源中间件插件、**`BROADCAST` 广播执行模式**（基于 `WorkerNode` 存活清单按 `target_node_id` 扇出）、**业务排除日历（`ExclusionCalendar`）**、**零代码 `HttpJob`**（内置防 SSRF 与 JSONPath 断言）、**`JobDefinition` 配置变更审计与历史版本回滚** | 补齐跨微服务集群、无代码运维治理与高并发/海量日志能力 |
| **M3（高阶编排跃迁）** | **动态切片计算（`DynamicSharding`）**（父子 `JobExecution` 树模型、实时百分比进度条、单片重试、父级协作中止、可选 Reduce 收口）、**轻量 JSON DAG 编排（`WorkflowDag`）**（顺序/并行汇聚、零反射结构化 JSON 条件分支、上下文传参、失败节点断点续跑） | 坚持集中式数据库状态机驱动、零 Worker 间 RPC 与零内嵌 H2，可控释放旗舰编排能力 |

### 2. 核心执行状态机与幂等不变量

1. **6 态不可变 `JobExecution` 生命周期**：状态仅允许沿 `PENDING → RUNNING → {SUCCEEDED | FAILED | CANCELLED | DISCARDED}` 单向流转。其中 `CANCELLED`（人工中止或 `CANCEL_PREVIOUS` 取消）与 `DISCARDED`（`SKIP` 跳过）均不触发故障告警，消除误报风暴。
2. **`attempt` 分段留痕 vs 人工重跑派生**：同一执行实例的自动退避重试与宕机租约 Failover 复用同一条 `JobExecution`，原子递增 1-based `attempt` 序号并回拨为 `PENDING`（日志按 `attempt` 分段留痕，绝不覆盖前次现场）；控制台人工“重新执行”始终创建全新 `JobExecution`，保证已落盘终态历史 100% 不可变。
3. **`bizKey` 活跃态唯一边界**：一次性/延迟任务仅在活跃态（`PENDING`/`RUNNING`）对 `(tenant_id, definition_key, biz_key)` 施加唯一约束，终态历史记录不阻挡同 `bizKey` 未来重入。重复提交活跃 `bizKey` 支持显式策略：`IGNORE_EXISTING`（默认幂等返回既有执行 ID）或 `RESCHEDULE_IF_PENDING`（仅 `PENDING` 时原地改期/改参，已 `RUNNING` 拒绝改期）；按 `bizKey` 取消在 `PENDING` 时原子置 `CANCELLED`，在 `RUNNING` 时置位 `cancel_requested=true` 经心跳协作中止。

## Considered Options

- **将 `ONE_SHOT` 一次性延迟任务推迟至 M2**：已被否决。在统一 `JobExecution` 模型下，一次性延迟任务仅是直接向执行队列插入带 `scheduled_at` 与 `biz_key` 的待执行记录，100% 复用既有抢占/心跳/日志/重试管线，几乎不增状态机复杂度，却能赋予 M1 最具杀伤力的 `TransactionalEnqueue` 同事务防丢单体验。
- **在 M1 同期交付动态切片与可视化 DAG**：已被否决。二者涉及父子执行汇聚与有向无环图拓扑校验，同期落地会成倍扩大首版状态机验证面与前端工作量；通过 M1 预留极薄关联列，可在 M3 零重构平滑长出。
- **重试或人工重跑原地覆写历史执行记录**：已被否决。原地覆写会销毁故障现场与审计链路，无法满足生产事故追溯需求。
- **采用 Worker 内嵌 H2 数据库与 Worker 间直连 RPC 实现动态切片**：已被否决。该模式大幅提高运维网络拓扑复杂度且违反云原生无状态容器原则；改用集中式数据库父子 `JobExecution` 树模型完全复用 Pull 管线，结构极度收敛。

## Consequences

- **M1 必须严格守住的零返工预留列（叠加 [ADR-0003](./0003-pull-based-unified-topology-and-dual-mode-roadmap.md) 不变量）**：
  - `JobDefinition` 表从 M1 起原生预留可空 `calendar_key` 列（支撑 M2 `ExclusionCalendar` 无缝挂载）；
  - `JobExecution` 表从 M1 起原生预留可空 `parent_execution_id`、`root_execution_id`（支撑 M3 `DynamicSharding` 与 `WorkflowDag`）与 `target_node_id`（支撑 M2 `BROADCAST` 定向认领），以及 `biz_key` 与 `attempt` 列；
  - `WorkerNode` 心跳表从 M1 起落地，确保 M1 控制台具备在线节点健康视图并为 M2 广播提供现成节点真源。
- **数据库活跃唯一索引实现约束**：由于不同关系库对“条件部分唯一索引”（Partial Unique Index）支持不一（PostgreSQL 支持 `WHERE status IN (...)`，MySQL 8 / 国产库不支持原生带条件唯一索引），后续存储设计需采用跨库兼容方案（如维护活跃态唯一派生键或独立热队列活跃唯一约束）以保证双阶梯多库一致性。
- **防库表膨胀硬底线**：M1 交付时必须启用默认小批量低冲击 Retention 清理任务，严禁在无自动淘汰机制的前提下直接向生产投放持久执行与日志表。
