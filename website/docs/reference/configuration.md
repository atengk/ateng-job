# 全量配置参考

> **场景痛点**：在生产调优、排查环境变量映射、核对任务默认策略或配置多数据源与安全加固时，需要一份与后端 `AtengJobProperties`、`ServerAuthProperties`、`JobDefinitionDefaults` 和 `JobInputValidator` 源码完全一致、带默认值与单位说明的配置速查表。

## 1. 通用、存储方言与角色开关（`ateng.job.*`）

三正交角色开关互不隐式耦合，可任意组合为全能嵌入式节点、纯执行节点（Worker）、纯调度节点或纯控制台节点。

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.enabled` | `true` | 总开关；设为 `false` 彻底关闭自动装配 |
| `ateng.job.node-id` | 随机生成 | 当前节点唯一标识，生产建议显式注入 Pod 名或主机名 |
| `ateng.job.worker-group` | `default` | 节点默认归属 `WorkerGroup`；`@AtengJob` 未显式指定 `workerGroup` 时自动继承该值 |
| `ateng.job.virtual-threads` | `false`（读取 `-Dateng.job.virtual-threads`） | JDK 21+ 环境下启用虚拟线程执行器 |
| `ateng.job.storage.dialect` | `auto` | 数据库方言：`auto`（自动识别，未知库快速失败）、8 套内置名（`postgresql`/`mysql`/`mariadb`/`dm8`/`kingbase`/`oracle`/`h2`/`sqlite`）、`ansi` 或外部 `SqlDialectProvider` SPI 方言名 |
| `ateng.job.schema.auto-migrate` | `true` | 启动期自动幂等建表；生产无 DDL 权限时设为 `false` 并配合 `scripts/export-ddl.sh` |

> **多数据源宿主绑定**：若宿主容器存在多个 `DataSource` Bean，声明名为 `atengJobDataSource` 的 Bean 可精准指定调度表数据源（优先级高于 `@Primary`）；如需使用 `TransactionalEnqueue`，须保证其与业务 `@Transactional` 共享同一数据源。

## 2. 调度器与执行器（`scheduler.*` / `worker.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.scheduler.enabled` | `true` | 是否开启周期触发扫描、租约过期巡检与 Retention 清理 |
| `ateng.job.scheduler.scan-interval` | `500ms` | 周期定义扫描间隔 |
| `ateng.job.scheduler.batch-size` | `100` | 单轮扫描推进的最大定义数 |
| `ateng.job.scheduler.lease-sweep-interval` | `15s` | 过期租约回收与 `running_count` 自愈巡检间隔 |
| `ateng.job.scheduler.lease-sweep-batch-size` | `100` | 单次巡检回收的最大条数 |
| `ateng.job.scheduler.worker-offline-threshold` | `45s` | `WorkerNode` 心跳超时判定为 `OFFLINE` 的阈值 |
| `ateng.job.worker.enabled` | `true` | 是否开启 Pull 任务认领与执行循环 |
| `ateng.job.worker.max-concurrency` | `max(2, CPU*2)` | 本节点 `Semaphore` 并发槽位上限 |
| `ateng.job.worker.claim-batch-size` | `0`（自动） | 单轮批量认领数量，`0` 时由内核按空闲槽位自适应计算 |
| `ateng.job.worker.lease-duration` | `60s` | `ExecutionLease` 单次租约有效期 |
| `ateng.job.worker.heartbeat-interval` | `15s` | 租约续期与协作取消信号拉取间隔（建议 ≤ `lease-duration / 3`） |
| `ateng.job.worker.timeout-grace-period` | `5s` | 硬超时中断后的宽限等待时长，耗尽后强制终态 `TIMEOUT` |
| `ateng.job.worker.poll-min-backoff` | `200ms` | 空闲退避轮询最小间隔 |
| `ateng.job.worker.poll-max-backoff` | `2s` | 空闲退避轮询最大间隔 |
| `ateng.job.worker.shutdown-timeout` | `10s` | 优雅停机等待在途任务排空超时 |
| `ateng.job.worker.fatal-exceptions` | `[]` | 命中列表的异常类直接短路进入终态 `FAILED`，跳过重试 |

## 3. 控制台、SSE 容量与权限软桥接（`console.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.console.enabled` | `true` | 是否挂载控制面 REST/SSE 与单 Jar 静态 SPA |
| `ateng.job.console.base-path` | `/ateng-job` | 控制台挂载子路径（推荐不带尾斜杠） |
| `ateng.job.console.openapi-enabled` | `true` | 是否暴露 `/api/v1/openapi.json` |
| `ateng.job.console.frame-ancestors` | `["'self'"]` | `CSP frame-ancestors` 嵌入白名单，严禁 `*` 或 `null` |
| `ateng.job.console.sse-heartbeat-interval` | `15s` | SSE 保活心跳间隔，防网关闲置断开 |
| `ateng.job.console.sse-stream-timeout` | `0s` | `0s` 表示不设强杀超时，由终态或断连收口 |
| `ateng.job.console.sse-max-active-streams` | `100` | 单节点最大同时活跃 SSE 实时日志流连接数（`0` 表示不限制；超限返回 `503 SSE_CAPACITY_EXCEEDED`） |
| `ateng.job.console.auth.spring-security.enabled` | `false` | 启用零代码 Spring Security `GrantedAuthority` 软桥接 |
| `ateng.job.console.auth.spring-security.authority-prefix` | `""` | 匹配权限前的统一前缀 |
| `ateng.job.console.auth.spring-security.worker-group-authority-prefix` | `ateng-job:group:` | 解析 `allowedWorkerGroups` 数据域的前缀 |
| `ateng.job.console.auth.spring-security.allow-anonymous` | `false` | 是否允许未认证访问（默认严禁） |
| `ateng.job.console.auth.spring-security.authority-mappings` | `{}` | 角色到 6 项权限原子的映射表（`*` 表示全部权限） |

## 4. 时钟、唤醒、日志、告警、清理与指标

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.clock.db-synced` | `true` | 是否启用 `DatabaseSyncedClock` 校准多节点时钟偏移 |
| `ateng.job.clock.refresh-interval` | `1m` | 数据库时间校准周期 |
| `ateng.job.clock.max-jump-threshold` | `5m` | 异常时间跳变保护阈值（连续 3 次确认） |
| `ateng.job.wakeup.postgres-listen-enabled` | `false` | 是否启用 PostgreSQL 原生 `LISTEN/NOTIFY` 跨节点唤醒 |
| `ateng.job.wakeup.postgres-channel` | `ateng_job_wakeup` | PostgreSQL 通知频道名称 |
| `ateng.job.log.batch-size` | `100` | 结构化日志攒批刷盘行数阈值 |
| `ateng.job.log.flush-interval` | `250ms` | 结构化日志攒批刷盘时间阈值 |
| `ateng.job.log.max-lines-per-execution` | `50000` | 单次执行日志软上限（超限自动写入 `SYSTEM` 截断提示） |
| `ateng.job.log.tail-poll-interval` | `500ms` | SSE 实时日志尾随数据库轮询间隔 |
| `ateng.job.log.mirror-to-slf4j` | `true` | 是否将 `ctx.log()` 同步镜像输出至宿主 SLF4J 控制台（带 `[AtengJob]` 前缀，自动规避 MDC 回环） |
| `ateng.job.log.mdc-bridge-enabled` | `false` | 是否开启 Logback MDC 自动捕获业务 SLF4J 日志（内置重入与防双打护栏） |
| `ateng.job.alert.log-enabled` | `true` | 是否启用默认 SLF4J 告警/恢复事件日志留痕（可与自定义 `ExecutionEventSink` 并存） |
| `ateng.job.retention.enabled` | `true` | 是否在 `scheduler.enabled=true` 节点自动清理历史数据 |
| `ateng.job.retention.interval` | `1h` | 清理调度周期 |
| `ateng.job.retention.execution-retention` | `30d` | 终态执行记录保留时长 |
| `ateng.job.retention.log-retention` | `7d` | 终态执行日志保留时长（跳过活跃任务旧日志） |
| `ateng.job.retention.offline-node-retention` | `24h` | `OFFLINE` 节点记录保留时长 |
| `ateng.job.retention.batch-size` | `500` | 单批删除上限 |
| `ateng.job.retention.batch-pause` | `100ms` | 批间休眠间隔 |
| `ateng.job.metrics.enabled` | `true` | 类路径含 Micrometer 时自动注册 `ateng.job.*` 指标 |

## 5. `@AtengJob` 与 `JobDefinition` 默认策略及列宽护栏

全链路（注解扫描、Java `JobClient`、控制面 REST API 与前端表单）共享统一默认值（`JobDefinitionDefaults`）与物理表列宽护栏（`JobInputValidator`）：

| 策略 / 字段 | 统一默认值 / 长度上限 | 工程语义说明 |
| :--- | :--- | :--- |
| `workerGroup`（`@AtengJob` 留空时） | 继承 `ateng.job.worker-group`（默认 `default`） | 避免微服务内每个任务注解重复填写工作组名 |
| `overlappingPolicy` | `SKIP` | 默认防慢任务重入，跳过仅冷表记录 `DISCARDED` 不触发告警 |
| `misfirePolicy` / `misfireThresholdMs` | `IGNORE` / `60000`（60s） | 默认防重启瞬间补偿风暴，按业务幂等按需切 `FIRE_ONCE` |
| `maxRetries` / `retryBackoffMs` | `0` / `5000`（5s） | 默认保护非幂等任务；开启重试时采用 5s 基准指数退避（±20% 抖动，上限 1h） |
| `failoverMaxRetries` | `1` | 节点宕机租约过期允许自动回收重派 1 次（严格至多一次可置 `0`） |
| `alertFailureThreshold` / `alertCooldownMs` | `1` / `300000`（5m） | 连续失败达阈值触发告警，冷却期内精准抑制并累计抑制次数 |
| 标识符物理列宽上限 | `id ≤ 36`、`tenantId ≤ 64`、`workerGroup ≤ 64`、`definitionKey ≤ 128`、`handlerName ≤ 128`、`calendarKey ≤ 128`、`updatedBy/triggeredBy/traceParent ≤ 128` | 写库前统一拦截，避免不同数据库截断行为不一致 |
| 文本与 JSON 载荷上限 | `displayName ≤ 255`、`bizKey ≤ 255`、`description ≤ 1024`、JSON 载荷 `≤ 1048576`（1 MiB 字符） | 超限直接抛出 `JobValidationException`（HTTP `400 INVALID_ARGUMENT`） |

## 6. 独立服务端轻鉴权、多租户与环境变量映射（`ateng.job.server.*`）

> 独立服务端 `ateng-job-server` 默认 `worker.enabled=false`、`worker.max-concurrency=8`、`worker.shutdown-timeout=20s`，并内置完整环境变量绑定：

| 配置项 | 环境变量 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `ateng.job.storage.dialect` | `ATENG_JOB_STORAGE_DIALECT` | `auto` | 数据库方言（`auto` / 8 套内置名 / `ansi` / 自定义 SPI 名） |
| `ateng.job.schema.auto-migrate` | `ATENG_JOB_SCHEMA_AUTO_MIGRATE` | `true` | 是否自动幂等建表 |
| `ateng.job.alert.log-enabled` | `ATENG_JOB_ALERT_LOG_ENABLED` | `true` | 告警/恢复事件默认日志留痕 |
| `ateng.job.console.sse-max-active-streams` | `ATENG_JOB_CONSOLE_SSE_MAX_ACTIVE_STREAMS` | `100` | 单节点活跃 SSE 实时日志流上限 |
| `ateng.job.server.auth.mode` | `ATENG_JOB_SERVER_AUTH_MODE` | `NONE` | 三态轻鉴权：`NONE`（启动告警）、`STATIC_TOKEN`、`TRUSTED_HEADER` |
| `ateng.job.server.auth.static-token` | `ATENG_JOB_SERVER_STATIC_TOKEN` | `""` | `STATIC_TOKEN` 模式下必填，建议 ≥32 位高熵随机串（缺失快速失败） |
| `ateng.job.server.auth.static-token-principal-id` | `ATENG_JOB_SERVER_STATIC_TOKEN_PRINCIPAL_ID` | `server-admin` | 静态令牌主体 ID（审计留痕） |
| `ateng.job.server.auth.static-token-display-name` | `ATENG_JOB_SERVER_STATIC_TOKEN_DISPLAY_NAME` | `Server Admin` | 静态令牌展示名 |
| `ateng.job.server.auth.trusted-header.user-header` | `ATENG_JOB_SERVER_TRUSTED_USER_HEADER` | `X-Forwarded-User` | 前置网关透传用户 ID 的请求头 |
| `ateng.job.server.auth.trusted-header.display-name-header` | `ATENG_JOB_SERVER_TRUSTED_DISPLAY_NAME_HEADER` | `X-Forwarded-User-Name` | 用户显示名请求头 |
| `ateng.job.server.auth.trusted-header.permissions-header` | `ATENG_JOB_SERVER_TRUSTED_PERMISSIONS_HEADER` | `X-Forwarded-Permissions` | 逗号分隔的权限原子请求头（显式空/非法值不回退默认权限） |
| `ateng.job.server.auth.trusted-header.worker-groups-header` | `ATENG_JOB_SERVER_TRUSTED_WORKER_GROUPS_HEADER` | `X-Forwarded-Worker-Groups` | 允许访问的 `WorkerGroup` 列表请求头 |
| `ateng.job.server.auth.trusted-header.tenant-header` | `ATENG_JOB_SERVER_TRUSTED_TENANT_HEADER` | `X-Forwarded-Tenant` | 可信租户请求头 |
| `ateng.job.server.auth.trusted-header.default-permissions` | `ATENG_JOB_SERVER_AUTH_TRUSTED_HEADER_DEFAULT_PERMISSIONS` | `["ateng-job:read"]` | 网关未传权限头时的默认最小只读权限 |
| `ateng.job.server.auth.trusted-header.shared-secret-header` | `ATENG_JOB_SERVER_TRUSTED_SECRET_HEADER` | `X-Ateng-Job-Proxy-Secret` | 防绕过网关伪造请求头的共享密钥头 |
| `ateng.job.server.auth.trusted-header.shared-secret` | `ATENG_JOB_SERVER_TRUSTED_SECRET` | `""` | 启用后使用恒定时间比对校验共享密钥 |
| `ateng.job.server.multi-tenant.enabled` | `ATENG_JOB_SERVER_MULTI_TENANT_ENABLED` | `false` | 独立服务端是否启用多租户切换 |
| `ateng.job.server.multi-tenant.available-tenants` | `ATENG_JOB_SERVER_MULTI_TENANT_AVAILABLE_TENANTS` | `[]` | 可切换的租户标识列表 |
