# RFC 9457 错误码速查与 FAQ

> **场景痛点**：控制面 API 返回非 2xx 错误、未知数据库启动报错、独立控制台弹出令牌解锁页、免登 `iframe` 握手超时、反向代理下 SSE 日志流卡顿、日志担心双打或重启后在线修改貌似“没生效”时，需要一眼定位根因与标准解药。

## RFC 9457 `application/problem+json` 错误体形态

控制面全部错误响应均遵循 RFC 9457 规范（作用域限定在 `AdminApiControllerMarker`，**绝不干扰宿主业务接口异常格式**）：

```json
{
  "type": "https://ateng-job.dev/problems/permission_denied",
  "title": "Forbidden",
  "status": 403,
  "detail": "缺少所需权限: ateng-job:definition:write",
  "instance": "/ateng-job/api/v1/definitions",
  "code": "PERMISSION_DENIED",
  "requiredPermission": "ateng-job:definition:write"
}
```

## 核心错误码速查表

| HTTP 状态 | `code` | 触发原因 | 处理建议 |
| :---: | :--- | :--- | :--- |
| `400` | `INVALID_ARGUMENT` | 必填字段缺失、字段超物理列宽上限或非法数值范围 | 对照 `detail` 与 [全量配置参考](./configuration.md) 列宽护栏修正输入 |
| `400` | `INVALID_CRON` | 6 位 Cron 表达式语法非法或不可触发 | 确认采用 6 位格式（`秒 分 时 日 月 周`）并先调用 `/cron/preview` 验真 |
| `400` | `INVALID_TIMEZONE` | IANA 时区标识非法 | 使用标准 IANA 时区名（如 `Asia/Shanghai`、`UTC`） |
| `400` | `INVALID_TRIGGER_CONFIG` | `triggerType` 与 `triggerConfig` 字段不匹配（如 `FIXED_RATE` 缺正整数间隔） | 核对触发类型对应的 `triggerConfig` JSON 结构 |
| `400` | `INVALID_JSON` | 请求体或结构化配置 JSON 语法错误 | 检查 `Content-Type: application/json` 与载荷结构 |
| `400` | `INVALID_PARAMS_JSON` | `defaultParams` 或手动触发/重跑入参 JSON 语法非法或超 1 MiB 上限 | 核查入参 JSON 合法性与体积上限 |
| `400` | `INVALID_CALENDAR_RULES` | `ExclusionCalendar` 规则格式非法（如非 ISO 日期、`start >= end` 区间、非法星期名或 `start == end` 每日时段） | 核对 4 类规则 JSON 结构与半开区间边界 |
| `400` | `INVALID_WORKFLOW_DAG` | `WorkflowDag` 节点为空、节点 ID 非法/重复、非法 `joinPolicy` 或 `DELAY` 时长非法 | 修正 DAG JSON 结构，确保节点 ID 匹配 `^[A-Za-z0-9_-]{1,128}$` |
| `400` | `WORKFLOW_DAG_CYCLE` | `WorkflowDag` 存在自环或有向环路，未通过 Kahn 拓扑排序防环校验 | 移除循环依赖边，确保工作流拓扑严格无环 |
| `400` | `WORKFLOW_NODE_LIMIT_EXCEEDED` | 单张 `WorkflowDag` 节点数超出上限（默认 `200`） | 拆分大工作流或调整 `ateng.job.workflow.max-nodes` 护栏配置 |
| `400` | `UNKNOWN_WORKFLOW_NODE_TYPE` | `WorkflowDag` 节点声明了不受支持的类型（仅允许 `TASK` / `CONDITION` / `DELAY`） | 将节点 `type` 收敛至 `TASK`、`CONDITION` 或 `DELAY` |
| `400` | `WORKFLOW_DEFINITION_REF_NOT_FOUND` | `TASK` 节点引用了同租户下不存在或归属其他租户的 `JobDefinition` | 先在同租户创建目标 `JobDefinition` 后再保存工作流 |
| `400` | `WORKFLOW_INVALID_EDGE` | 有向边引用不存在节点、重复边，或 `CONDITION` 节点分支目标与声明出边不一致（悬空边） | 核对 `edges` 与 `CONDITION` 节点的 `branches` / `defaultTargetNodeId` 双向一致 |
| `400` | `WORKFLOW_INVALID_CONDITION` | `CONDITION` 节点分支为空、`RULE_TREE` 语法/算子非法，或 `CEL` 表达式触发语法/类型/未注册函数/反射拦截及运行期成本上限熔断 | 核对 `RULE_TREE` 结构或按 `detail` 修正 `CEL` 布尔表达式与沙箱配额 |
| `400` | `EXPRESSION_ENGINE_UNAVAILABLE` | `CONDITION` 节点使用了 `CEL` 表达式但运行时未装配或未开启 `ateng-job-plugin-expr-cel` 插件 | 改用内核自带 `RULE_TREE` 条件树，或引入插件并开启 `ateng.job.expr.cel.enabled=true` |
| `400` | `WORKFLOW_PARAM_TEMPLATE_ERROR` | `TASK` 节点声明式 `${...}` 入参模板存在非法 JSON、未闭合占位符或非法确定性 JSONPath 语法 | 检查 `${...}` 占位符闭合与路径语法（禁止 `..` 深度扫描等非确定性表达式） |
| `400` | `WORKFLOW_NODE_NOT_FOUND` | 断点续跑 `fromNodeIds` 指定了不存在于原运行实例固化拓扑快照中的节点 ID | 核对原 `WorkflowRun` 的固化 DAG 节点列表并传入合法节点 ID |
| `400` | `INVALID_TIME_RANGE` | 查询起止时间倒挂或大盘时间窗超过 31 天 | 确保 `from <= to` 且指标查询区间 `<= 31d` |
| `400` | `VALIDATION_FAILED` | Jakarta Bean Validation 校验失败 | 根据 `detail` 提示修正字段取值 |
| `400` | `VERSION_REQUIRED` | `PUT /definitions/{key}` 缺失乐观锁 `version` | 先 `GET` 最新定义携带当前 `version` 提交 |
| `400` | `INVALID_LAST_EVENT_ID` | SSE 请求头 `Last-Event-ID` 不是 `<attempt>:<seq>` 格式 | 确保格式形如 `1:42`，首连可省略或传 `1:0` |
| `400` | `PRINCIPAL_ID_IMMUTABLE` | 在线更新托管 `AccessToken` 时尝试修改已固化的 `principalId` | `principalId` 创建后不可变以保障审计连续；如需更换主体请签发新令牌并吊销旧令牌 |
| `400` | `INVALID_PERMISSIONS` | 签发或更新 `AccessToken` 时权限列表为空或包含未定义的权限原子 | 仅可从 6 项固定 `JobPermission` 中至少选择 1 项 |
| `400` | `INVALID_WORKER_GROUPS` | 签发或更新 `AccessToken` 时 `allowedWorkerGroups` 含空白项或超长度上限 | 清理空分隔符并确保每个工作组名合法（长度 `≤ 64`） |
| `400` | `INVALID_TOKEN_MANAGER_SCOPE` | 为缺少全部 6 项权限或限定了 `allowedWorkerGroups` 的受限令牌开启 `canManageTokens=true` | 仅允许向拥有全部 6 项权限且不限工作组的全局运维令牌授予令牌管理权 |
| `400` | `INVALID_EXPIRES_AT` | 签发或更新 `AccessToken` 时传入的 `expiresAt` 早于或等于当前服务端时间 | 传入未来 UTC 毫秒时间戳或传 `null` 表示永不过期 |
| `401` | `UNAUTHORIZED` | 未携带令牌、令牌无效/过期/已吊销或 `TRUSTED_HEADER` 共享密钥不匹配 | 确认 `Authorization: Bearer`、独立解锁令牌（如被吊销请重新签发）或网关 `X-Ateng-Job-Proxy-Secret` |
| `401` | `AUTH_INVALID_SIGNATURE` | `/internal/worker/*` 跨库机器请求 `HMAC_SHA256` 签名校验失败 | 核对中心与 Worker 对应 `WorkerGroup` 密钥一致，并确认反向代理未改写原始请求路径 |
| `401` | `AUTH_TIMESTAMP_EXPIRED` | `/internal/worker/*` 机器请求 `X-Ateng-Worker-Timestamp` 超出 `max-clock-skew`（默认 `5m`） | 校对中心与业务微服务节点 NTP 时钟同步 |
| `401` | `AUTH_NONCE_REPLAYED` | `/internal/worker/*` 机器请求重复提交相同 `X-Ateng-Worker-Nonce` 防重放头 | 排查中间代理错误重放非幂等请求或自定义客户端未按次生成随机 Nonce |
| `403` | `PERMISSION_DENIED` | 缺少目标操作所需的 6 项语义权限原子之一 | 检查响应扩展字段 `requiredPermission` 并核对宿主角色映射或托管令牌权限 |
| `403` | `WORKER_GROUP_FORBIDDEN` | 越权访问不在 `allowedWorkerGroups` 范围内的任务/执行，或远程 Worker 跨组调用 | 为控制台主体补充 `ateng-job:group:<name>` / 放宽托管令牌工作组范围，或核对远程 Worker 密钥归属的 `WorkerGroup` |
| `403` | `ACCESS_TOKEN_MANAGE_FORBIDDEN` | 普通托管令牌调用 `/api/v1/access-tokens/**` 管理接口 | 使用环境变量引导根令牌或具备 `canManageTokens=true` 的全局运维管理员令牌操作 |
| `403` | `BOOTSTRAP_ROOT_PROTECTED` | 尝试编辑或吊销受系统保护的环境变量引导根令牌 | 引导根令牌不可在界面或 API 改动；如需轮换请修改 `ATENG_JOB_SERVER_STATIC_TOKEN` 并滚动重启 |
| `403` | `SELF_REVOKE_FORBIDDEN` | 托管令牌管理员尝试吊销当前会话正在使用的自身令牌 | 请切换至引导根令牌或其他令牌管理员凭据执行吊销 |
| `403` | `SELF_MANAGEMENT_LOCKED` | 托管令牌管理员尝试在线降权或取消当前会话自身令牌的 `canManageTokens` | 为防锁死自身管理通道，请切换至引导根令牌或其他管理员令牌调整 |
| `404` | `NOT_FOUND` | 定义、执行实例不存在或属于其他租户域 | 核对 `X-Tenant-Id` 与目标标识 |
| `405` | `METHOD_NOT_ALLOWED` | HTTP 方法与端点不匹配 | 对照 [OpenAPI 3.1.0 契约](../api/index.md) 修正方法 |
| `409` | `DEFINITION_ALREADY_EXISTS` | 新建的 `(tenantId, definitionKey)` 已存在 | 改用 `PUT /definitions/{key}` 或 Java `saveOrUpdateDefinition` |
| `409` | `VERSION_CONFLICT` | 更新 `JobDefinition` 时传入的乐观锁 `version` 已过期 | 重新拉取最新定义获取最新 `version` 后重试 |
| `409` | `ACTIVE_EXECUTIONS_EXIST` | 尝试删除仍存在活跃 `PENDING`/`RUNNING` 执行的定义 | 先取消或等待活跃执行进入终态后再删除 |
| `409` | `EXECUTION_ALREADY_RUNNING` | 对 `RUNNING` 状态活跃 `bizKey` 发起 `RESCHEDULE_IF_PENDING` | 改为先取消或换用 `IGNORE_EXISTING` 策略 |
| `409` | `BIZ_KEY_CONFLICT` | 重跑或触发指定的 `bizKey` 与既有活跃实例冲突 | 更换新 `bizKey` 或先取消既有活跃执行 |
| `409` | `TARGET_NODE_OFFLINE` | 对广播子执行或定向执行发起单子重跑时，原 `targetNodeId` 节点已离线或不再持有目标处理器 | 确认目标节点重新上线并上报心跳后重试，或改对广播父实例发起重跑以按最新在线节点集重新扇出 |
| `409` | `CALENDAR_ALREADY_EXISTS` | 新建的 `(tenantId, calendarKey)` 排除日历已存在 | 改用 `PUT /calendars/{key}` 携带乐观锁 `version` 更新，或使用 `POST /calendars/import`（`overwrite=true`） |
| `409` | `CALENDAR_IN_USE` | 尝试删除仍被任意 `JobDefinition.calendarKey` 或 `WorkflowDefinition.calendarKey`（含跨租户引用 `global`）绑定的排除日历 | 先解绑全部引用该日历的任务定义与工作流定义后再执行删除 |
| `409` | `DEFINITION_IN_USE_BY_WORKFLOW` | 尝试删除仍被同租户下 `WorkflowDefinition` 的 `TASK` 节点引用的 `JobDefinition` | 先修改或删除引用该定义的 `WorkflowDefinition` 后再删除任务定义 |
| `409` | `WORKFLOW_ALREADY_EXISTS` | 同租户下已存在同名 `workflowKey` 的 `WorkflowDefinition` | 改用乐观锁更新或 `saveOrUpdateWorkflow` |
| `409` | `ACTIVE_WORKFLOW_RUNS_EXIST` | 尝试删除仍存在活跃 `PENDING`/`RUNNING` 运行实例的 `WorkflowDefinition` | 先取消或等待在途 `WorkflowRun` 进入终态后再删除 |
| `409` | `WORKFLOW_NOT_RESUMABLE` | 对非终态或终态非 `FAILED`/`CANCELLED`（如 `SUCCEEDED` / `DISCARDED`）的 `WorkflowRun` 调用「断点续跑」 | 仅面向已进入 `FAILED` 或 `CANCELLED` 终态的历史 `WorkflowRun` 触发断点续跑 |
| `409` | `SHARDING_NOT_RESUMABLE` | 对非终态、已 `SUCCEEDED`、`SHARD_MAP` 未成功或所属定义已切换非 `SHARDING` 模式的动态切片父实例调用「续跑失败分片」 | 仅面向已进入 `FAILED`/`CANCELLED` 终态且拆片成功的 `SHARD_PARENT` 调用续跑；拆片未成功时请改用整批重跑（`rerun`） |
| `409` | `ACCESS_TOKEN_REVOKED` | 尝试在线编辑一条已被永久吊销的托管 `AccessToken` | 已吊销令牌仅作不可变审计留痕，不可恢复或修改；请直接签发全新访问令牌 |
| `409` | `CONFLICT` | 其他领域状态冲突 | 根据响应 `detail` 排查当前实体状态 |
| `415` | `UNSUPPORTED_MEDIA_TYPE` | 请求体 `Content-Type` 不受支持 | 使用 `application/json` |
| `500` | `INTERNAL_ERROR` | 服务器发生未预期内部异常 | 查看服务端日志堆栈并核对数据库连接与配置 |
| `501` | `LOG_SEARCH_UNAVAILABLE` | 未装配或未启用支持 `SearchableJobLogStore` 的外部日志插件（ES/OpenSearch 或 ClickHouse）时调用 `GET /logs/search` | 核对 `/bootstrap` 中 `capabilities.logSearch`，或按需开启 `log-es` / `log-clickhouse` 插件 |
| `501` | `NOT_IMPLEMENTED` | 当前引擎或客户端未启用对应可选能力（如实时日志尾随） | 检查 `JobClient` / `JobLogStore` 装配配置 |
| `503` | `SSE_CAPACITY_EXCEEDED` | 单节点活跃 SSE 实时日志流数达到 `sse-max-active-streams` 上限 | 关闭多余日志标签页，或按容量评估调高 `ateng.job.console.sse-max-active-streams` |
| `503` | `STREAM_TIMEOUT` | SSE 异步日志流在响应提交前发生超时 | 检查网关/服务端 `sse-stream-timeout` 配置 |

> **执行态常见终态错误码（落盘于 `JobExecution.errorCode`）**：除上述 HTTP 接口错误码外，调度与执行运行态还使用 `TIMEOUT`（硬超时耗尽宽限期）、`SSRF_BLOCKED`（`HttpJob` 命中高危网段或云元数据拦截，短路不重试）、`HTTP_ENV_VAR_NOT_ALLOWED`（`HttpJob` `${ENV_VAR}` 占位符未命中 `ateng.job.http-job.env.allowed-prefixes` 白名单前缀，查环境变量前短路不重试且不探测变量是否存在）、`HTTP_MISSING_ENV_VAR`（命中白名单的 `${ENV_VAR}` 环境变量未配置，短路不重试）、`NO_ONLINE_WORKERS`（`BROADCAST` 触发瞬间无在线可执行节点）、`TARGET_NODE_OFFLINE`（广播子执行目标节点下线，禁止跨节点漂移）、`OUTPUT_LIMIT_EXCEEDED`（`output_json` 超出受控字节上限）、`SHARD_LIMIT_EXCEEDED`（动态切片分片数或单片载荷超护栏上限）、`SHARD_TASK_FAILED`（动态切片部分子分片失败）与 `SHARD_FAIL_FAST`（动态切片触发快速止损取消剩余活跃分片）。

## 高频踩坑 FAQ

### 1. 启动时报“未能识别目标数据库方言”怎么办？

在默认的 `ateng.job.storage.dialect: auto` 模式下，为防止将未知数据库误判为不兼容方言造成运行时 SQL 报错，引擎会**快速失败**并输出探测到的 JDBC 产品名与 URL。请按三步选择：
1. 若为协议兼容库（如 OceanBase MySQL/Oracle、TiDB、PolarDB、GaussDB、CockroachDB），直接将 `ateng.job.storage.dialect` 显式设为 `mysql` / `postgresql` / `oracle`；
2. 若为其他标准 ANSI SQL 数据库，显式设为 `ansi` 并使用 `bash scripts/export-ddl.sh --dialect ansi` 导出校验建表 SQL；
3. 若存在专有语法差异，继承 `AbstractAnsiSqlDialect` 并通过 `@Bean SqlDialect` 或 `SqlDialectProvider` SPI 扩展（详见 [多库方言、扩展与 DBA 运维](../guide/databases-and-dba.md)）。

### 2. 独立部署开启 `STATIC_TOKEN` 或 `ACCESS_TOKEN` 后，浏览器打开控制台出现令牌解锁页是正常的吗？

完全正常。这是独立部署（非 `?embed=1` 嵌入模式）下的专用安全解锁体验：
- 服务端自动注入 `<meta name="ateng-job-auth-mode" content="server-static-token" />` 或 `server-access-token`，控制台免发未认证预探测直达解锁页，绝不把 Bearer 令牌存入 `localStorage` 或 URL 参数；
- 输入引导根令牌或受限托管 `ajk_` 令牌解锁后默认仅驻留页面内存闭包，若希望刷新当前标签页不重复输入可勾选「仅在当前标签页记住（使用 `sessionStorage`）」；在 `ACCESS_TOKEN` 模式下，若令牌过期或被多副本 0 秒吊销，控制面返回 `401` 后前端会立即清空本地凭据并回落解锁页提示重新输入；
- 无前置认证网关但需要按人/按组分发只读或值班凭据时推荐使用 `ACCESS_TOKEN`；若企业已有 SSO 网关并希望浏览器完全免登，或需要生产级多租户硬隔离，请切换为 `TRUSTED_HEADER` 模式并前置 Nginx / OAuth2 Proxy（详见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)）。

### 3. 嵌入式启动看到 `[AtengJob][SECURITY ADVISORY]` 告警是什么意思？

这表示当前启用了嵌入式控制台（`ateng.job.console.enabled=true`），但既未开启 Spring Security 软桥接、也没有注册自定义的 `AtengJobAuthProvider` Bean，因此控制面暂时回落到开发友好的 `allow-all` 模式。生产上线前请二选一收口：① 开启 `ateng.job.console.auth.spring-security.enabled=true` 或注册 `AtengJobAuthProvider`；② 在外层认证网关/拦截器保护 `${basePath}/api/v1/**`。

### 4. 同时开启 `mirror-to-slf4j: true` 与 `mdc-bridge-enabled: true` 会把同一条日志打两遍或死循环吗？

不会。框架内部做了三重防双打/防回环护栏：`AtengJobMdcAppender` 会忽略全部 `io.github.atengk.job.*` 内部包前缀（`ctx.log()` 镜像到 SLF4J 时使用的就是 `io.github.atengk.job.engine.execution.*`），并通过轻量重入标志与 `JobContext.appendExternalLog(...)` 单向写入持久化日志通道。详见 [可观测性、双通道日志与告警 SPI](../guide/observability-and-alerts.md)。

### 5. 多数据源宿主声明了 `atengJobDataSource` 后，还能用 `TransactionalEnqueue` 吗？

- 如果 `atengJobDataSource` **指向与业务 `@Transactional` 相同的物理数据源与事务管理器**（例如业务表在 `public` Schema、调度表在 `ateng_job` Schema），`TransactionalEnqueue` 完全生效，业务写库与延迟任务原子同提交/同回滚，唤醒通知推迟到事务提交后触发；
- 如果将 `atengJobDataSource` 指向了物理分离的另一套独立调度库，则业务事务与调度写库分属不同 JDBC 连接，此时在业务 `@Transactional` 内调用 `enqueue(...)` 会自动按独立短事务落盘并立即触发唤醒（不依赖业务事务提交，也无法跨库回滚）；启动日志中同时会输出 `[AtengJob][DATASOURCE]` 提示明确该事务边界。

### 6. 免登嵌入应该装 npm 包 `@atengk/job-embed` 还是直接引 `/ateng-job/embed-sdk.js`？

两者共用同一份 TypeScript 源码真源、协议与能力 100% 等价：
- 使用 **Vite / React / Vue / Angular + TypeScript** 的现代前端工程推荐 `pnpm add @atengk/job-embed`，享受完整 TS 类型推导、ESM Tree-shaking 与组件封装体验；
- 传统服务端渲染页面或希望免构建、永远跟随服务端版本自动升级的宿主，直接 `<script src="/ateng-job/embed-sdk.js"></script>` 即可。

### 7. 为什么 AtengJob 没有 `Namespace` 概念？多环境和多应用怎么隔离？

AtengJob 有意避免把环境、租户和应用分组塞进同一个 `Namespace` 字段：
- **开发/测试/生产环境**：强隔离在**不同物理数据库或独立 Schema**；
- **多租户归属**：使用 **`TenantScope`**（默认 `default`，多租户按租户 ID，平台共用 `global`）；
- **不同微服务/业务线**：使用 **`WorkerGroup`**（并可直接叠加 `allowedWorkerGroups` 做数据域权限裁剪）。

详见 [核心概念与架构原理](../guide/concepts.md) 中的竞品概念对照表与 [ADR-0009](https://github.com/atengk/ateng-job/blob/main/docs/adr/0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md)。

### 8. 免登 `iframe` 提示被浏览器拒绝嵌入或一直“等待宿主 INIT 握手超时（5s）”？

- **Spring Security 默认输出 `X-Frame-Options: DENY`**：请在宿主 `SecurityFilterChain` 中显式禁用：
  ```java
  http.headers(h -> h.frameOptions(f -> f.disable()));
  ```
- **检查 `frame-ancestors` 白名单**：`ateng.job.console.frame-ancestors` 必须精确匹配宿主的 `(scheme, host, port)`，严禁填写 `*` 或导致 `"null"` 起源的 `sandbox` 属性；
- **检查 SDK 调用**：确认宿主已通过 `@atengk/job-embed` 或 `/ateng-job/embed-sdk.js` 调用 `mount(...)`。

### 9. Nginx 代理下 SSE 实时日志迟迟不输出或每分钟断连？

确保 Nginx 为 `/ateng-job/api/v1/` 显式关闭代理缓冲并调高读超时（仓库 [deploy/docker/nginx.cluster.conf](https://github.com/atengk/ateng-job/blob/main/deploy/docker/nginx.cluster.conf) 已内置正确样板）：

```nginx
proxy_http_version 1.1;
proxy_set_header Connection "";
proxy_buffering off;
proxy_cache off;
proxy_read_timeout 3600s;
```

### 10. 为什么改了 `@AtengJob(cron = "...")` 重启后，控制台里还是旧的 Cron？

这是符合预期的 **DB-Wins（数据库为运行态真源）** 设计：首次发现会自动建档入库，此后重启**不会**覆盖运维在线修改过的计划或启停状态。如需更新已存在任务计划，请在控制台编辑保存、通过 `PUT /definitions/{key}` 或 Java `jobClient.updateDefinition(...)` 携带最新 `version` 更新。

### 11. `@AtengJob` 注解打在带 `@Transactional` / AOP 代理的 Bean 上没被扫描到？

若项目强制使用 JDK 动态代理（`spring.aop.proxy-target-class=false`），请确保将 `@AtengJob` 声明在接口方法上，或启用 CGLIB 代理（Spring Boot 默认 `true`）。

### 12. PostgreSQL 开启 `postgres-listen-enabled: true` 后经过 PgBouncer 会丢任务吗？

不会。PostgreSQL 原生 `LISTEN/NOTIFY` 需要直连会话或 Session Pooling；处于 PgBouncer Transaction Pooling（事务池）下时，`PostgresListenWakeupNotifier` 会自动降级回自适应退避轮询（`200ms → 2s`），任务触发零丢失。

### 13. 默认 `./mvnw verify` 为什么访问 `/ateng-job/` 返回 404？

为了保证纯 Java 后端开发与单测**零 Node/pnpm 依赖**，Maven 默认跳过前端编译。打包内置控制台静态 SPA 时，请显式激活 `-Pbuild-ui`：

```bash
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server -am package -DskipTests
```

### 14. 同时开启多款外置日志插件（Loki / S3 / ES / ClickHouse）为什么会在启动期报错？

这是刻意设计的**四选一互斥快速失败护栏**。接缝三（`JobLogStore`）在同一中心实例上只能激活单一外部日志后端（默认 `JDBC` 兜底，或 `Loki 3.0+` / `S3` / `Elasticsearch & OpenSearch` / `ClickHouse` 四选一）；无论运行在嵌入式 Spring Boot 还是 `ateng-job-server` 中，若同时将任意两项及以上外置日志开关置为 `true`，自动装配层会在容器刷新期直接抛出清晰的中文 `IllegalStateException`，避免依赖类路径顺序产生隐式覆盖。

### 15. 零 DB 跨库微服务的 `HttpJobClient.enqueue(...)` 支持和本地业务库同事务回滚吗？

**不支持本地 ACID 同事务**。`ateng-job-worker-spring-boot-starter` 的核心价值是零数据库直连，因此 `HttpJobClient` 本质上是对独立调度中心的显式 HTTP 远程调用。如遇网络抖动或超时，中心可能已落盘；生产务必在本地事务提交后（`TransactionSynchronization#afterCommit`）调用，并传入稳定 `bizKey` 配合 `IGNORE_EXISTING` 实现幂等补偿。对强同事务延迟场景，请改用同库嵌入式 `ateng-job-spring-boot-starter`（详见 [零 DB 跨库执行器指南](../guide/remote-worker.md)）。

### 16. 零代码 `HttpJob` 回调内网微服务报 `SSRF_BLOCKED` 怎么排查？

`HttpJob` 默认硬阻断环回（`127.0.0.0/8`、`::1`）、私有内网（`10/8`、`172.16/12`、`192.168/16`）、链路本地与云厂商元数据 IP，且**不可重试**（短路进入终态 `FAILED`）。调用受信任内网业务服务时，请按最小权限在出口节点配置白名单 `ateng.job.http-job.ssrf.allow-hosts`（精确主机名或 `*.svc.cluster.local`，禁止纯 `*`）或 `allow-cidrs`（如 `10.20.0.0/16`）；注意 `block-cloud-metadata: true` 优先级始终高于白名单。

### 17. `ateng-job-plugin-event-rocketmq` 能否直接连接存量 RocketMQ 4.x NameServer？

**不能**。为避免传统 RocketMQ 4.x 客户端携带冲突的 Netty/Guava 依赖，官方插件采用 Apache 官方 5.x Shaded 客户端 `rocketmq-client-java`（Apache-2.0），仅通过 gRPC 对接 **Apache RocketMQ 5.x Proxy（默认端口 `8081`）**，不支持 4.x NameServer（`9876`）Remoting 协议。存量 RocketMQ 4.x 环境可通过自定义 `ExecutionEventSink` Bean 桥接，或改用 Webhook / Kafka / RabbitMQ 插件。

### 18. `BROADCAST` 广播任务有单个节点中途宕机下线，会影响其他节点或导致父任务卡死吗？

不会。广播子执行（`BROADCAST_CHILD`）严格绑定目标 `target_node_id`，**严禁跨节点漂移**；当某目标节点下线后，租约巡检会自动将该节点子执行收敛为 `FAILED`（错误码 `TARGET_NODE_OFFLINE`），其余健康节点不受影响继续执行，待全部子节点到达终态后父实例（`BROADCAST_PARENT`）正常收口为 `FAILED` 并聚合评估一次告警。待故障节点恢复上线后，可在控制台详情抽屉仅对失败子节点点击「定向重跑」（详见 [广播、日历、审计回滚与 `HttpJob`](../guide/m2-governance-features.md)）。

### 19. 保存含 `CEL` 条件分支的工作流时报错 `EXPRESSION_ENGINE_UNAVAILABLE` 怎么解决？

为保证内核与默认嵌入式 Starter 零 Guava/Protobuf/ANTLR4 污染，AtengJob 默认仅启用内置零反射 `RULE_TREE` 条件树引擎。若需在工作流 `CONDITION` 节点中使用 `CEL` 表达式：
1. 独立 `ateng-job-server` 已内置 `ateng-job-plugin-expr-cel`（默认关闭），直接设置环境变量 `ATENG_JOB_EXPR_CEL_ENABLED=true` 即可激活；
2. 嵌入式 Spring Boot 工程按需引入 `io.github.atengk:ateng-job-plugin-expr-cel` 并在配置中开启 `ateng.job.expr.cel.enabled: true`；
3. 核验 `GET /ateng-job/api/v1/bootstrap` 返回 `capabilities.celExpression: true` 后，控制台工作流画布即自动解锁 `CEL` 表达式编辑器。

### 20. 为什么动态切片任务调用「续跑失败分片」返回 `409 SHARDING_NOT_RESUMABLE`？

「续跑失败分片」仅面向**已进入 `FAILED` 或 `CANCELLED` 终态、且 `SHARD_MAP` 阶段已经成功落盘全部子分片**的 `SHARD_PARENT` 父实例生效，同时要求所属 `JobDefinition` 当前仍为 `SHARDING` 模式。若父实例仍在运行中、已经 `SUCCEEDED`，或失败发生在 `SHARD_MAP` 拆片阶段（尚未生成子分片），请分别等待收口或改用常规「人工重跑（`rerun`）」从头重新拆片。

### 21. 为什么控制台左侧看不到「日志检索」菜单，或调用 `/logs/search` 返回 `501 LOG_SEARCH_UNAVAILABLE`？

默认 JDBC 日志表与 Loki / S3 日志插件不支持跨 `JobExecution` 全文检索（`/bootstrap` 下发 `capabilities.logSearch: false`），控制台会按能力发现自动隐藏「日志检索」入口以保持界面清爽。需要跨执行全局检索时，按需切换为纯 JDK 插件 `ateng-job-plugin-log-es`（Elasticsearch 8/9 / OpenSearch 2/3）或 `ateng-job-plugin-log-clickhouse`（ClickHouse `MergeTree`）并关闭其余外置日志后端，重启后自动激活（详见 [官方云原生中间件插件指南](../guide/cloud-native-plugins.md)）。

### 22. 为什么 `HttpJob` 执行报 `HTTP_ENV_VAR_NOT_ALLOWED`，或手动触发/重跑覆写参数返回 `403 PERMISSION_DENIED`？

这是 `HttpJob`（`ateng.http`）纵深防密钥外带的三道安全护栏（详见 [ADR-0011](https://github.com/atengk/ateng-job/blob/main/docs/adr/0011-m2-broadcast-calendar-revision-and-http-job-contracts.md) 第 4 项）：
- **报 `HTTP_ENV_VAR_NOT_ALLOWED`（短路不重试）**：执行节点的 `ateng.job.http-job.env.allowed-prefixes` 默认仅放行 `ATENG_JOB_HTTP_SECRET_` 前缀（严禁 `*` 放通全部系统环境变量），防止读取数据库密码、S3 密钥或服务端根令牌。请将业务凭证环境变量命名为 `ATENG_JOB_HTTP_SECRET_*`，或按需在 `ateng.job.http-job.env.allowed-prefixes` 中显式追加受控业务前缀；
- **手动触发/重跑 `HttpJob` 返回 `403 PERMISSION_DENIED`（所需权限 `ateng-job:definition:write`）**：仅持 `ateng-job:execution:trigger` 而缺少 `ateng-job:definition:write` 的主体，只允许原样触发或重跑既有快照（省略 `params` 或与原快照语义一致），禁止修改 `url`、`headers` 等参数以防外带白名单凭证或借内网 SSRF 白名单横向探测；如确需动态改参调试，请授予 `ateng-job:definition:write` 权限。
- **工作流 `HttpJob` 节点报 `WORKFLOW_PARAM_TEMPLATE_ERROR`**：禁止通过工作流 `paramsTemplate`（`${workflow.input.*}` / 上游节点输出）向 `HttpJob` 的 URL、Query 或 Header 动态注入 `${ENV_VAR}` 占位符；如需引用受控密钥，请清空节点 `paramsTemplate` 直接继承 `JobDefinition.defaultParams`。

### 23. 宿主 Spring Boot 应用开启全局 `Long -> String` 或 `SNAKE_CASE` 命名策略会影响控制台或 Worker 吗？

不会。`ateng-job-spring-boot-starter` 与 `ateng-job-worker-spring-boot-starter` 默认以独立干净的 Jackson `ObjectMapper` 基线（关闭时间戳日期序列化与未知字段失败）驱动内部协议、存储与 Schema/OpenAPI，并在 Spring MVC 中通过作用域限定 `GenericHttpMessageConverter` 仅隔离 `ateng-job` 控制面与 `/internal/worker/**` 端点，对宿主业务控制器零侵入。若某个 `@AtengJob` 业务入参 DTO 字段本身包含 64 位雪花 ID 且希望在控制台表单中以字符串编辑，直接在该字段使用 `String` 类型或标注 `@JsonFormat(shape = JsonFormat.Shape.STRING)` 即可。

### 24. Spring Boot 3.0 ~ 3.3.x 宿主应用接入 Starter 或官方插件会有条件注解兼容问题吗？

不会。虽然工程编译与测试 BOM 基线为 Spring Boot `3.5.x`，但全部 Starter 与官方插件自动装配类均通过 Spring Boot 1.3+ 原生 `AllNestedConditions` 表达组合属性条件（绝不在同一类或方法上叠写重复 `@ConditionalOnProperty` 合成 Spring Boot 3.4+ 专属 `@ConditionalOnProperties`），并由 CI 字节码守卫测试持续校验编译产物，确保在 Spring Boot `3.0 ~ 3.5.x` 宿主中条件开关（含 `ateng.job.worker.enabled=false` 纯客户端模式与 `ateng.job.http-job.enabled=false` 保护边界）严格生效。

### 25. 零 DB 远程 Worker 冷启动时 `ateng-job-server` 暂不可达会导致业务微服务起不来吗？

默认不会。`ateng.job.remote.fail-fast-on-startup-register` 默认值为 `false`：
- 若本地 `@AtengJob` 元数据或触发器配置本身非法（如字段超长、非法表达式），仍会**立刻快速失败**暴露开发错误；
- 若仅因外置 `ateng-job-server` 尚未就绪、滚动升级或短暂网络抖动导致启动期 `/internal/worker/handlers/register` 失败（含 401/403 等确定性拒绝），引擎会记录 `WARN`（4xx 升级为醒目 `ERROR`）并放行宿主微服务正常启动，启动诊断摘要会标注 `registrationStatus=DEFERRED_PENDING_RETRY(pendingGroups=[...])`；
- 待后续周期节点心跳探活连通后，引擎自动按 `WorkerGroup` 幂等补报尚未建档的处理器（连续 4xx 按指数退避限频重试，避免刷屏）；
- 若交付流程希望在启动期强制校验中心连通性与机器鉴权，可显式设置 `ateng.job.remote.fail-fast-on-startup-register: true`（或环境变量 `ATENG_JOB_REMOTE_FAIL_FAST_ON_STARTUP_REGISTER=true`）。
