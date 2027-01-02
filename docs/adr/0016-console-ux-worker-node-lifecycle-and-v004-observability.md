---
status: accepted
date: 2027-01-02
---

# ADR-0016：`WorkerNode` 默认标识防撞派生、离线生命周期治理、`V004` 观测迁移与控制台交互基线

在 `v1.0.0` GA 交付 M1–M3 全链路功能并确立 [ADR-0015](./0015-v1-semver-compatibility-and-support-policy.md) 语义化兼容契约后，面向真实生产与本地调测的高频运维体验，我们发现三类影响日常可用性的底层与控制台结构性缺口：① 未配置 `ateng.job.node-id` 时统一回落随机 UUID，导致单机/容器重启即裂变新 `WorkerNode` 记录，叠加 24 小时离线保留与启动后 1 小时首次 Retention 盲区，控制台长期滞留大量僵尸离线节点且缺乏手工剔除能力；② `ateng_job_worker_node` 缺少运行环境与下线原因观测信息、执行表缺少按 `lease_owner` 检索索引、节点重启上线未刷新 `started_at`，难以支撑节点详情与按节点排障；③ 前端缺乏服务端时钟校准、URL 查询态同步、弹窗首帧无闪烁渲染与任务↔执行原地闭环。

为此，我们在严守 `1.x` 向后兼容、零第三方前端杂牌依赖与 6 项固定 `JobPermission` 零扩张边界的前提下，正式确立以下五项长期契约：

1. **`WorkerNode` 默认 `node-id` 确定性防撞派生与 `started_at` 刷新语义**：
   - 显式配置 `ateng.job.node-id`（含 Kubernetes Downward API 注入 Pod 名）始终享有最高优先级，100% 保持既有配置兼容；
   - 未显式配置 `node-id` 时，Spring Boot 自动配置层（嵌入式 Starter 与远程 Worker Starter 同口径）仅在确认为 **Spring Web 应用（非 `WebApplicationType.NONE`）** 且监听端口为固定正整数（`server.port` 未配置时取 Spring Boot 默认 `8080`，显式配置 `server.port=0` 视为随机端口不采用）时，派生可读且重启稳定的默认标识 **`<workerGroup>@<hostName>:<port>`**（超过 128 字符时执行稳定截断并附 8 位十六进制哈希防碰撞）；
   - 非 Web 进程、`server.port=0` 随机端口或脱离 Spring 的纯 Java `JobEngineConfig` 场景，统一回落可读短随机标识 **`<workerGroup>@<hostName>-<8位短随机>`**，杜绝同机多后台进程碰撞 `node_id` 破坏 `ExecutionLease` 租约归属；
   - 节点进程重新启动注册（或从 `OFFLINE` 恢复为 `ONLINE`）时，心跳登记同步刷新 `started_at` 为当前进程启动时刻，修复固定 `node-id` 重启后启动时间永远滞留于首次入库时刻的语义偏差。
2. **离线 `WorkerNode` 生命周期治理与 6 项 `JobPermission` 零扩张清理边界**：
   - 将默认 `offlineNodeRetention` 从 `24h` 缩短为 **`1h`**（保留既有 `ateng.job.retention.offline-node-retention` 覆盖能力），并将 Retention 后台清扫的首次触发延迟从 `retentionInterval`（默认 `1h`）缩短为引擎启动后 **`1 分钟`**，消除冷启动长时间无法淘汰历史离线节点的盲区；
   - 默认仍保留短期离线观测窗口（以便区分优雅下线与异常失联），同时新增可选配置项 `ateng.job.worker.remove-node-on-graceful-shutdown`（默认 `false`），允许高频滚动发布环境按需开启“优雅停机直接物理移除节点记录”；
   - 控制面新增单节点查询 `GET /api/v1/nodes/{nodeId}`、单离线节点删除 `DELETE /api/v1/nodes/{nodeId}` 与批量离线清理 `DELETE /api/v1/nodes/offline`（支持可选 `workerGroup` 筛选），`GET /api/v1/nodes` 默认按 `status = 'ONLINE'` 置顶、`last_heartbeat_at DESC` 排序；同时为 `GET /api/v1/overview/metrics` 增补可选 `workerGroup` 过滤参数，支撑全局工作组视角大盘与节点页真实集群摘要聚合；
   - 严格守住 [ADR-0008](./0008-storage-schema-clock-and-auth-invariants.md) 与 [ADR-0014](./0014-server-managed-access-tokens-and-zero-user-boundary.md) 确立的 6 项固定 `JobPermission` 边界：节点清理接口统一复用 `ateng-job:definition:write` 权限，并严格受主体 `allowedWorkerGroups` 数据域约束；服务端强制拒绝删除 `ONLINE` 节点（返回 `409 Conflict`）。
3. **向后兼容的 `V004` 增量迁移（覆盖全部 9 套内置方言）**：
   - 在 `ateng_job_worker_node` 新增 2 个可空列：
     - `offline_reason VARCHAR(32)`：明确区分 `GRACEFUL_SHUTDOWN`（优雅停机）与 `HEARTBEAT_TIMEOUT`（心跳超时失联），节点恢复上线时自动置空；
     - `runtime_metadata`（PostgreSQL/SQLite/KingbaseES 用 `TEXT`，MySQL/MariaDB 用 `LONGTEXT`，H2/Oracle/DM8 用 `CLOB`）：以结构化 JSON 承载 `appName`、`appVersion`、`sdkVersion`、`pid`、`bootId`、`port`、`javaVersion`、`osName`、`osArch`、`virtualThreadsActive` 等只读进程环境信息，避免后续每次新增观测指标都触发跨 9 库 DDL 变更；
   - 在执行热表与冷表新增 2 个节点排障索引：`idx_ateng_job_active_lease_owner`（`ateng_job_execution_active (tenant_id, lease_owner)`）与 `idx_ateng_job_exec_lease_owner`（`ateng_job_execution (tenant_id, lease_owner, created_at)`），支撑节点详情实时查看在途与近期执行及 `GET /api/v1/executions?leaseOwner=...` 高性能检索；
   - 跨库 `/internal/worker/node/heartbeat` 协议与核心 `WorkerNodeInfo` / `WorkerNodeHeartbeat` / `ExecutionQuery` 模型全量通过可选字段与向后兼容重载构造器扩展，确保未升级的 `v1.0.0` 远程 Worker 与既有客户端零破坏接入。
4. **服务端统一时钟基准向前端透传**：
   - `GET /api/v1/bootstrap` 与 `GET /api/v1/nodes` 响应附带服务端校准时刻 `serverTimeMs`（源自 `DatabaseSyncedClock`）；前端维护客户端与服务端时钟偏移量，统一计算节点心跳距今、下次触发倒计时与在途执行耗时，根除因浏览器本机时钟与服务端存在偏差导致在线节点误显“数分钟前心跳”的观测假象。
5. **控制台统一交互与性能基线**：
   - 确立全站 URL 查询参数双向同步（同时兼容 `?embed=1` 嵌入路由协议）、顶栏全局 `WorkerGroup` 切换与 `Cmd/Ctrl+K` 快捷命令面板/权限明细弹窗、弹窗首帧零闪跳秒开规范（复用列表已有 Schema/默认参数、禁用基于 `dataUpdatedAt` 强拆表单子树）、内置 `HttpJob` 触发复用专用可视化编辑器及 `SchemaDynamicForm` 单字段级联合类型优雅降级、任务详情原地三 Tab 抽屉（「配置概览 / 最近执行 / 配置修订」，明确区分 `JobExecution` 与 `DefinitionRevision` 文案）、日志终端保留上下文高亮跳转双模检索、表格当前页客户端列排序，以及操作列「高频直出（≤3）+ 低频/高危入 `⋯` 菜单」与关键写操作二次确认/未保存脏检查护栏。

## Considered Options

- **仅使用 `<workerGroup>@<hostName>` 作为默认 `node-id`（不带端口）**：已被否决。同一物理机或开发机部署多实例微服务（不同端口）时会碰撞出完全相同的 `node_id`，导致心跳互相覆写、并发槽位错乱并直接破坏 `ExecutionLease` 独占执行权。
- **优雅停机时默认直接物理删除 `ateng_job_worker_node` 记录**：未作为默认行为。虽可让正常发布后的节点列表绝对纯净，但会瞬间销毁刚下线节点的故障线索与运行环境快照（例如排查刚缩容节点是否优雅退出），且无法覆盖 `kill -9`/OOM 等异常失联场景；通过“默认保留 1h + 列表默认聚焦在线 + 明确区分 `offline_reason` + 支持手动单删/批量清理 + 可选优雅停机即删开关”可兼顾可观测性与界面洁净度。
- **为节点运行环境在 `ateng_job_worker_node` 拆建 8~10 个独立物理列**：已被否决。环境元信息属于纯展示只读观测字段、不参与 SQL 过滤索引，以单列 `runtime_metadata` JSON 承载可大幅降低 9 套方言 DDL 维护成本，并为后续增量扩展环境指标免去重复迁移。
- **坚持零 DDL 变更、不为执行表补充 `lease_owner` 索引**：已被否决。节点详情的「近期执行记录」与「执行历史按节点筛选」在百万级冷表下缺乏 `(tenant_id, lease_owner, created_at)` 索引会退化为全表扫描，难以在生产集群稳定使用；`ADR-0015` 明确允许 `1.x` 向前平滑增量迁移 `V004`。
- **新增第 7 项独立权限 `ateng-job:node:manage` 管控离线节点清理**：已被否决。扩张 `JobPermission` 会破坏外部宿主既有权限映射与零表极简契约；复用 `ateng-job:definition:write` 并叠加 `allowedWorkerGroups` 校验与禁止删除 `ONLINE` 节点硬护栏，语义自然且零外溢。

## Consequences

- **9 套内置方言与导出器同步义务**：`V004__v1_1_worker_node_observability_and_lease_index.sql` 须同步落地至 `postgresql`、`mysql`、`mariadb`、`oracle`、`dm8`、`kingbase`、`h2`、`sqlite` 与 `ansi` 共 9 套资源目录，并在 `JdbcSchemaMigrator`、多库集成测试与 `SchemaDdlExporter` 中验证向前幂等升级。
- **Core 与协议向后兼容门禁**：`WorkerNodeInfo`、`WorkerNodeHeartbeat`、`ExecutionQuery` 新增字段须保留既有参数签名构造器，`WorkerNodeStore` 新增清理/删除方法须提供 `default` 默认实现，确保第三方或既有调用方零源码/二进制破坏。
- **前后端 E2E 与行为验证覆盖**：后端测试须覆盖默认 `node-id` 在 Web 固定端口 / `server.port=0` / 非 Web 环境下的防撞推导、`started_at` 重启刷新、`offline_reason` 区分、`ONLINE` 节点拒删 `409`、受限 `allowedWorkerGroups` 防越权清理及 `leaseOwner` 查询；前端测试与构建须覆盖触发弹窗无二次重置、联合类型单字段渲染、URL 深链同步与全局 `WorkerGroup` 联动。
