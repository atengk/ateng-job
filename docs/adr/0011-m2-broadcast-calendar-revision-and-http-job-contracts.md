---
status: accepted
date: 2026-12-29
---

# ADR-0011：M2 父子广播执行状态机、`ExclusionCalendar`、变更审计回滚与零代码 `HttpJob` 安全契约

在 [ADR-0004](./0004-capability-boundaries-and-execution-lifecycle.md)（不可变 6 态 `JobExecution` 生命周期与零返工预留列）、[ADR-0008](./0008-storage-schema-clock-and-auth-invariants.md)（热冷双表、UUIDv7、UTC 毫秒与 6 项零表权限原子）及 [ADR-0009](./0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md)（二维隔离边界与内核动态编排）的基础上，面向 M2 四大高频运维治理能力及数据库增量迁移，我们确立以下五项长期架构契约：

1. **父子轻聚合 `BROADCAST` 执行状态机与极端边界裁决**：
   - 在 `ateng_job_definition` 增加 `execution_mode`（`CLUSTER` / `BROADCAST`，默认 `CLUSTER`），在 `ateng_job_execution` 增加 `execution_kind`（`STANDARD` / `BROADCAST_PARENT` / `BROADCAST_CHILD`，默认 `STANDARD`，同步为 M3 动态切片与 DAG 节点分类铺路）；
   - 触发 `BROADCAST` 定义时，先创建 1 条父汇总 `JobExecution`（`execution_kind = BROADCAST_PARENT`），在活跃期间驻留 `ateng_job_execution_active`（`status = 'RUNNING'`、`lease_owner = NULL`、`lease_until = NULL`）以零改造复用防删定义、`OverlappingPolicy`、`bizKey` 唯一键与活跃水位监控，且不被 Worker 认领、不被租约巡检误判过期；同时按当前目标 `WorkerGroup` 在线且持有该 `JobHandler` 的 `WorkerNode` 快照，为每个节点创建 1 条携带 `target_node_id` 与 `parent_execution_id` 的子 `JobExecution`（`execution_kind = BROADCAST_CHILD`）进入热表，100% 复用 Pull 认领、重试、超时与日志管线；
   - **四项硬边界不变量**：
     1. 触发瞬间在线可执行节点数为 `0` 时，父执行直接收口为 `FAILED`（`errorCode = NO_ONLINE_WORKERS`）并纳入防风暴告警；
     2. 广播子执行绝不跨节点漂移：巡检发现 `target_node_id` 对应 `WorkerNode` 已转为 `OFFLINE` 或不存在、且子执行仍 `PENDING` 或租约过期时，直接将子执行收口为 `FAILED`（`errorCode = TARGET_NODE_OFFLINE`）并触发父汇总检查，防止父实例永久挂死；
     3. 全子执行进入终态后原子收口父实例（全成功→`SUCCEEDED`，任一失败→`FAILED`，全取消→`CANCELLED`，告警按父实例聚合防多节点风暴）；取消父实例级联取消全部活跃子实例；重跑父实例按最新在线节点快照重新扇出；单独重跑失败子实例沿用原 `target_node_id`，若节点已离线返回 `409 TARGET_NODE_OFFLINE`；
     4. `BROADCAST` 定义的 `running_count` 与并发配额仅对父汇总实例计数（1 轮广播占 1 槽位），子实例跳过定义级并发配额检查直接按 `target_node_id` 认领。
2. **`ExclusionCalendar`（业务排除日历）规则模型与 `TenantScope` 复用边界**：
   - 新增 `ateng_job_calendar` 表存储结构化 JSON 排除规则（零脚本，支持年度法定节假日批量导入导出），包含显式 IANA `zoneId` 与 4 类可组合规则：固定日期清单（`excludedDates`）、精确日期时间区间（`excludedRanges`）、每周排除星期（`excludedDaysOfWeek`）与每日排除时段（`excludedDailyWindows`）；
   - 归属遵循 `TenantScope`：平台可在 `global` 域维护公共法定节假日日历供所有租户引用，各租户可维护自有日历，同 `calendarKey` 租户域优先于 `global`；
   - `ExclusionCalendar` 仅拦截自动周期调度（`CRON` / `FIXED_RATE` / `FIXED_DELAY`）并自动前推至下一合法触发时刻（内置 366 天 / 1000 次探查上限防死循环，超限则暂停推进并记系统日志）；人工手动触发、人工重跑与业务 `ONE_SHOT` 显式入队不受排除日历阻拦；`previewCron` 支持传入 `calendarKey` 预览剔除排除窗口后的未来触发时刻；
   - 已被任意 `JobDefinition.calendar_key` 引用的日历禁止删除（`409 CALENDAR_IN_USE`）；修改日历规则后自动触发引用该日历的启用中定义重算 `next_fire_at`。
3. **Append-Only `DefinitionRevision` 审计留痕与追加式回滚**：
   - 新增 `ateng_job_definition_revision` 表，仅在 `JobDefinition` 受管配置发生 `CREATE` / `UPDATE` / `ENABLE` / `DISABLE` / `ROLLBACK` 变更时追加 1 条不可变版本记录（含定义内 1-based 单调 `revision_no`、操作人、可选变更原因、完整受管配置 JSON 快照与字段级 Diff 摘要）；调度循环高频更新的 `next_fire_at`、`running_count`、`consecutive_failures` 等运行态列不写入审计表；
   - 一键回滚至版本 `R` 基于最新乐观锁 `version` 写回受管配置、重算 `next_fire_at`，并追加 1 条新 `ROLLBACK` 版本记录（标注 `rollbackFromRevision = R`），保持全审计史 Append-Only；查看历史与回滚直接复用既有 `ateng-job:read` / `ateng-job:definition:write` 权限原子（不新增权限项），Retention 按每定义默认保留最近 `100` 条版本防膨胀。
4. **零代码 `HttpJob` 内置处理器、确定性路径断言与防 SSRF/密钥脱敏基线**：
   - 将 `HttpJob` 实现为内核内置受管 `JobHandler`（固定保留名 `ateng.http`），天然复用统一 Pull 执行状态机、租约、并发配额、重试、超时与日志流；支持通过配置开关在嵌入式节点或 `ateng-job-server` 按需启用，并可绑定至专用 `WorkerGroup` 以隔离出网安全域与独立扩缩容；
   - **防 SSRF 默认拒绝**：默认阻断回环（`127.0.0.0/8`、`::1`）、私网（RFC 1918 / ULA）、链路本地与云元数据地址（`169.254.169.254`），在每次 DNS 解析及 HTTP 重定向每一跳复检真实目标 IP（防 DNS Rebinding 与 302 绕过）；支持显式配置 `allow-cidrs` / `allow-hosts` 白名单放行受信任内网微服务，云元数据地址默认不可被通配符误放行；
   - **零依赖确定性 JSONPath 子集与零明文密钥落库**：不引入第三方 JSONPath 库，内核自研确定性路径断言求值器（覆盖 `$`、`.a.b`、`[0]`、`[*]`、`.length()` 与 `==`/`!=`/`>`/`>=`/`<`/`<=`/`contains`/`regex`/`exists`/`notNull` 及 HTTP 状态码区间校验）；Header / Query / URL 支持 `${ENV_VAR}` 占位符由执行节点在请求瞬间内存解析，落库定义、执行快照、`DefinitionRevision` 审计与日志绝不保存真实密钥，日志自动将 `Authorization` / `Cookie` / `X-Api-Key` / `Token` 等敏感 Header 脱敏为 `***`；
   - **纵深防外带与覆写权限收口（2027-01-01 安全基线增量修订）**：
     1. **环境变量白名单前缀（Fail-Closed）**：内核 `HttpJobConfig` 与全部 Spring Boot Starter（含嵌入式与零库远程 Worker）统一默认仅放行 `ATENG_JOB_HTTP_SECRET_` 前缀环境变量（`ateng.job.http-job.env.allowed-prefixes`），显式设为空列表 `[]` 表示彻底禁用 `${ENV_VAR}` 解析；前缀按大小写敏感匹配且启动期强制校验 `^[A-Za-z_][A-Za-z0-9_]*$`（禁止空串、`*` 或通配放通全量系统变量）；未命中白名单的占位符在查询 `envLookup` 前即短路抛出不可重试错误 `HTTP_ENV_VAR_NOT_ALLOWED`，绝不探测或泄露目标环境变量是否存在；
     2. **低权触发/重跑禁止篡改 `HttpJob` 入参**：在不扩充 [ADR-0008](./0008-storage-schema-clock-and-auth-invariants.md) 既定 6 项 `JobPermission` 原子的前提下，控制面 `triggerDefinition` / `rerunExecution` 针对 `ateng.http` 任务强制要求：缺少 `ateng-job:definition:write` 权限的主体仅允许原样触发/重跑（省略 `params` 或与基准快照 JSON 树语义完全一致），任何参数修改（含篡改 URL 外带原白名单密钥或注入占位符）均返回 `403 PERMISSION_DENIED`；控制台前端对无 `definition:write` 主体同步呈现只读提示并省略 `params`；
     3. **工作流二阶占位符注入阻断与零库远程 Worker 隔离**：当 `WorkflowDag` 的 `TASK` 节点绑定 `ateng.http` 且声明非空 `paramsTemplate` 时，若渲染产物在 URL / Query / Header 中出现任何 `${ENV_VAR}` 占位符，派发前即阻断并将节点置为 `FAILED`（`WORKFLOW_PARAM_TEMPLATE_ERROR`），未声明 `paramsTemplate` 时继续安全继承 `JobDefinition.defaultParams`；同步在 `ateng-job-worker-spring-boot-starter` 中提供同构 `ateng.job.http-job.*` 自动装配，并在 `ateng-job-server` 同时开启本地 `worker` 与 `http-job` 时输出启动安全提醒，引导生产环境通过独立零密钥远程 Worker 承载 `ateng.http`。
5. **9 方言同步 `V002` 增量平滑迁移与前端零重依赖增量交付**：
   - 新增 `V002__m2_governance_and_broadcast.sql`（同步维护 `ansi` + 8 内置方言共 9 套脚本，零破坏平滑升级 `V001` 存量库），覆盖 `ateng_job_definition.execution_mode`、`ateng_job_execution.execution_kind`、`ateng_job_worker_node.transport_mode`（区分 `DIRECT_JDBC` / `HTTP_PULL`）以及 `ateng_job_calendar`、`ateng_job_definition_revision` 两张新表；
   - `ateng-job-console` 坚守 [ADR-0005](./0005-frontend-tech-stack-and-embedded-console-delivery.md) 零新增重型依赖原则，在既有 4 页骨架上新增「排除日历」页、`DefinitionsPage` 集成 `BROADCAST` 切换 / `HttpJob` 专属表单 / `DefinitionRevision` 历史 Diff 回滚抽屉、`ExecutionsPage` 集成广播父子进度视图与单节点重跑、`NodesPage` 区分接入模式，CI 强制保障 OpenAPI 与前端 TypeScript 契约零漂移。

## Considered Options

- **`BROADCAST` 触发时直接平铺创建 N 条无父关联的独立 `JobExecution`**：已被否决。平铺模型会导致一次广播在控制台刷屏 N 行、无法展示本轮广播聚合进度，且多节点同时异常时每条子实例各自触发告警造成告警风暴；父子轻聚合模型同时为 M3 `DynamicSharding` 复用统一父子收口骨架。
- **在 `HttpJob` 中引入 Jayway JsonPath 或在数据库新建独立密钥托管表**：已被否决。Jayway JsonPath 会拉入 `json-smart` / `asm` 并引入复杂过滤表达式 ReDoS 面；自建加密密钥表背离轻量化零基础设施定位且引入 KMS 主密钥轮换负担，采用内核确定性路径子集 + `${ENV_VAR}` 占位符 + 敏感头自动脱敏最简最安全。
- **回滚 `JobDefinition` 时物理删除回滚点之后的版本记录或为审计/日历新增独立 RBAC 权限码**：已被否决。物理删除会破坏合规审计可追溯性；新增权限码会打破 [ADR-0008](./0008-storage-schema-clock-and-auth-invariants.md) 承诺给三方宿主的 6 项稳定权限原子契约。
- **在 `HttpJob` 触发覆写防护中仅禁止“新增 `${ENV_VAR}`”或允许白名单配置 `*` 通配放行**：已被否决。仅禁止新增 `${ENV_VAR}` 无法阻止仅持 `ateng-job:execution:trigger` 的主体保留原 `Authorization: Bearer ${ATENG_JOB_HTTP_SECRET_*}` 并将 `url` 篡改为外部站点以窃取白名单内业务密钥，也无法阻止借内网 SSRF 白名单横向探测；放通 `*` 则使同进程运行时的数据库密码、S3 密钥与根令牌重新暴露于环境变量读取面。收口为默认 `ATENG_JOB_HTTP_SECRET_` 白名单 + 禁止 `*` + 无 `definition:write` 不可修改 `HttpJob` 入参最简最彻底。

## Consequences

- **全方言迁移测试门禁升级**：Testcontainers 多库测试与 `scripts/verify-xinchuang.sh` 须同步验证 `V001 → V002` 存量库平滑升级与全新库直建一致性，以及 `SchemaDdlExporter` 全量导出。
- **控制面 API 与 OpenAPI 同步演进**：新增排除日历 CRUD、定义变更历史查询与回滚、广播子执行列表查询与单节点重跑、以及 `previewCron` 日历参数支持，全部通过 CI OpenAPI 与 TypeScript 契约一致性检查。
- **领域术语统一生效**：[CONTEXT.md](../../CONTEXT.md) 已同步收录 `DefinitionRevision` 与 `HttpJob`，全仓代码、接口、表列与文档统一遵循标准术语并规避 `_Avoid_` 同义词。
