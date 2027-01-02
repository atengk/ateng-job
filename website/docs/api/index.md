<!-- 自动生成文件：源自 docs/openapi/ateng-job-admin-v1.json，请勿手工修改。更新命令：pnpm --dir website run sync:openapi -->

# 控制面 REST / SSE API 契约（OpenAPI 3.1.0）

> **场景痛点**：外部运维平台、CI 流水线或自研宿主前端需要调用 AtengJob 控制面接口时，最怕手写文档与后端控制器漂移。本页在每次构建与 CI 中由 [`docs/openapi/ateng-job-admin-v1.json`](https://github.com/atengk/ateng-job/blob/main/docs/openapi/ateng-job-admin-v1.json) 自动同步生成，并支持全站中文检索。

- **契约标题**：ateng-job Admin Control Plane API
- **当前版本**：`1.1.0`（OpenAPI `3.1.0`）
- **默认服务前缀**：`/ateng-job/api/v1`（部署于非根 `server.servlet.context-path` 时自动拼接前缀）
- **原始契约下载**：[ateng-job-admin-v1.json](/openapi/ateng-job-admin-v1.json){target="_blank"}（运行时端点：`/ateng-job/api/v1/openapi.json`）
- **错误体规范**：全部非 2xx 错误统一返回 RFC 9457 `application/problem+json`（详见 [错误码与 FAQ](../reference/error-codes-and-faq.md)）

## 鉴权、租户头与 6 项权限原子

| 请求头 | 用途 | 说明 |
| :--- | :--- | :--- |
| `Authorization: Bearer YOUR_API_TOKEN` | 身份认证 | 嵌入式委派宿主鉴权 SPI；独立 `ateng-job-server` 支持 `NONE` / `STATIC_TOKEN` / `ACCESS_TOKEN` / `TRUSTED_HEADER` / `TRUSTED_HEADER_OR_ACCESS_TOKEN` |
| `X-Tenant-Id: tenant-a` | 多租户作用域 | 未注册 `TenantScopeResolver` 时默认 `default`；持 `ateng-job:tenant:admin` 可切换并管理 `global` |
| `X-Forwarded-Prefix: /gw` | 反向代理前缀 | `/bootstrap` 据此动态计算 `apiPrefix` 与 `basePath`，避免硬编码路径 |

| 权限原子 | 业务含义 |
| :--- | :--- |
| `ateng-job:definition:write` | 创建、修改、启停、删除与回滚 JobDefinition / WorkflowDefinition / ExclusionCalendar |
| `ateng-job:execution:cancel` | 取消活跃 PENDING/RUNNING 状态的任务执行或工作流运行实例 |
| `ateng-job:execution:trigger` | 手动触发任务或工作流、人工重跑、分片续跑或工作流断点续跑 |
| `ateng-job:log:read` | 读取任务执行结构化日志与实时 SSE 日志流 |
| `ateng-job:read` | 只读查看任务与工作流定义、执行/运行历史、修订审计、处理器、节点与大盘指标 |
| `ateng-job:tenant:admin` | 跨租户切换与管理平台级 global 定义域 |

## 全量端点速查（共 58 个）

| 方法 | 路径 | 所需权限 | 说明 |
| :--- | :--- | :--- | :--- |
| `GET` | [`/bootstrap`](#get-bootstrap) | `authenticated` | 获取运行时引导配置、主体权限与租户域 |
| `GET` | [`/calendars`](#get-listcalendars) | `ateng-job:read` | 分页查询当前租户及可选平台公共 ExclusionCalendar |
| `POST` | [`/calendars`](#post-createcalendar) | `ateng-job:definition:write` | 新建 ExclusionCalendar（写 global 域须 TENANT_ADMIN） |
| `GET` | [`/calendars/export`](#get-exportcalendars) | `ateng-job:read` | 导出 ExclusionCalendar 年度节假日批量 JSON |
| `POST` | [`/calendars/import`](#post-importcalendars) | `ateng-job:definition:write` | 批量导入 ExclusionCalendar JSON（写 global 域须 TENANT_ADMIN） |
| `GET` | [`/calendars/{key}`](#get-getcalendar) | `ateng-job:read` | 查询单个 ExclusionCalendar（默认租户优先回落 global） |
| `PUT` | [`/calendars/{key}`](#put-updatecalendar) | `ateng-job:definition:write` | 乐观锁更新 ExclusionCalendar 并联动重算受影响启用定义 |
| `DELETE` | [`/calendars/{key}`](#delete-deletecalendar) | `ateng-job:definition:write` | 删除未被任意 JobDefinition 或 WorkflowDefinition 引用的 ExclusionCalendar |
| `POST` | [`/cron/preview`](#post-previewcron) | `ateng-job:read` | 按指定时区与可选排除日历预演 6 位 Cron 未来 N 次触发时刻 |
| `GET` | [`/definitions`](#get-listdefinitions) | `ateng-job:read` | 分页查询 JobDefinition |
| `POST` | [`/definitions`](#post-createdefinition) | `ateng-job:definition:write` | 新建 JobDefinition |
| `POST` | [`/definitions/batch-disable`](#post-batchdisabledefinitions) | `ateng-job:definition:write` | 批量停用 JobDefinition（返回逐项成功与失败明细） |
| `POST` | [`/definitions/batch-enable`](#post-batchenabledefinitions) | `ateng-job:definition:write` | 批量启用 JobDefinition（返回逐项成功与失败明细） |
| `GET` | [`/definitions/{key}`](#get-getdefinition) | `ateng-job:read` | 查询单个 JobDefinition |
| `PUT` | [`/definitions/{key}`](#put-updatedefinition) | `ateng-job:definition:write` | 乐观锁更新 JobDefinition |
| `DELETE` | [`/definitions/{key}`](#delete-deletedefinition) | `ateng-job:definition:write` | 删除无活跃执行且未被工作流引用的 JobDefinition |
| `POST` | [`/definitions/{key}/disable`](#post-disabledefinition) | `ateng-job:definition:write` | 停用 JobDefinition |
| `POST` | [`/definitions/{key}/enable`](#post-enabledefinition) | `ateng-job:definition:write` | 启用 JobDefinition 并重算下次触发时刻 |
| `GET` | [`/definitions/{key}/revisions`](#get-listdefinitionrevisions) | `ateng-job:read` | 分页查询 JobDefinition 变更修订历史与字段级 Diff |
| `GET` | [`/definitions/{key}/revisions/{revisionNo}`](#get-getdefinitionrevision) | `ateng-job:read` | 查询单条 DefinitionRevision 完整配置快照与字段 Diff |
| `POST` | [`/definitions/{key}/revisions/{revisionNo}/rollback`](#post-rollbackdefinition) | `ateng-job:definition:write` | 基于乐观锁一键追加式回滚 JobDefinition 至历史版本 |
| `GET` | [`/definitions/{key}/schema`](#get-getdefinitionschema) | `ateng-job:read` | 获取定义入参 JSON Schema |
| `POST` | [`/definitions/{key}/trigger`](#post-triggerdefinition) | `ateng-job:execution:trigger` | 手动触发一次 JobExecution |
| `GET` | [`/executions`](#get-listexecutions) | `ateng-job:read` | 按多维条件与精确到秒时间窗分页查询执行历史 |
| `POST` | [`/executions/cancel-by-biz-key`](#post-cancelexecutionbybizkey) | `ateng-job:execution:cancel` | 按业务幂等键 (definitionKey + bizKey) 原子取消活跃 JobExecution |
| `GET` | [`/executions/{id}`](#get-getexecution) | `ateng-job:read` | 查询单个 JobExecution 详情 |
| `POST` | [`/executions/{id}/cancel`](#post-cancelexecution) | `ateng-job:execution:cancel` | 取消活跃 JobExecution |
| `GET` | [`/executions/{id}/children`](#get-listexecutionchildren) | `ateng-job:read` | 查询广播父执行实例下的子执行明细与聚合进度统计 |
| `GET` | [`/executions/{id}/logs`](#get-listexecutionlogs) | `ateng-job:log:read` | 按 (attempt, seq) 游标分页查询执行结构化日志 |
| `GET` | [`/executions/{id}/logs/stream`](#get-streamexecutionlogs) | `ateng-job:log:read` | 原生鉴权 SSE 实时执行日志流（支持 Last-Event-ID 断点续传与终态收口） |
| `POST` | [`/executions/{id}/rerun`](#post-rerunexecution) | `ateng-job:execution:trigger` | 人工重跑并派生全新不可变 JobExecution |
| `POST` | [`/executions/{id}/resume-failed-shards`](#post-resumefailedshards) | `ateng-job:execution:trigger` | 面向终态动态切片父实例派生全新不可变实例续跑失败/取消分片 |
| `GET` | [`/executions/{id}/shards`](#get-listexecutionshards) | `ateng-job:read` | 分页筛选查询动态切片父执行实例的实时进度、聚合统计与子分片明细 |
| `GET` | [`/handlers`](#get-listhandlers) | `ateng-job:read` | 列出本地与在线节点注册的 JobHandler |
| `GET` | [`/logs/search`](#get-searchlogs) | `ateng-job:log:read` | 跨 JobExecution 全局全文日志检索（需装配 ES/ClickHouse SearchableJobLogStore，强收口租户与 allowedWorkerGroups） |
| `GET` | [`/nodes`](#get-listnodes) | `ateng-job:read` | 分页查询集群 WorkerNode 存活、环境元数据与容量（ONLINE 置顶） |
| `DELETE` | [`/nodes/offline`](#delete-cleanupofflinenodes) | `ateng-job:definition:write` | 批量清理主体数据域内处于 OFFLINE 状态的历史 WorkerNode |
| `GET` | [`/nodes/{nodeId}`](#get-nodedetail) | `ateng-job:read` | 查询单个 WorkerNode 详情、在途执行与近期执行历史 |
| `DELETE` | [`/nodes/{nodeId}`](#delete-deleteofflinenode) | `ateng-job:definition:write` | 手动删除单个处于 OFFLINE 状态的 WorkerNode（禁止删除 ONLINE 节点） |
| `GET` | [`/openapi.json`](#get-openapi) | `ateng-job:read` | 导出 OpenAPI 3.1.0 文档 |
| `GET` | [`/overview/metrics`](#get-overviewmetrics) | `ateng-job:read` | 查询大盘聚合 KPI 与时序桶趋势 |
| `GET` | [`/workflow-runs`](#get-listworkflowruns) | `ateng-job:read` | 分页倒序查询 WorkflowRun 历史（按 allowedWorkerGroups 全包含过滤） |
| `POST` | [`/workflow-runs/cancel-by-biz-key`](#post-cancelworkflowrunbybizkey) | `ateng-job:execution:cancel` | 按活跃业务幂等键 (workflowKey + bizKey) 原子取消 WorkflowRun |
| `GET` | [`/workflow-runs/{runId}`](#get-getworkflowrundetail) | `ateng-job:read` | 查询单次 WorkflowRun 及全量 WorkflowNodeRun 节点状态详情 |
| `POST` | [`/workflow-runs/{runId}/cancel`](#post-cancelworkflowrun) | `ateng-job:execution:cancel` | 人工中止指定 WorkflowRun 并级联取消挂起节点与在途子执行 |
| `POST` | [`/workflow-runs/{runId}/resume`](#post-resumeworkflowrun) | `ateng-job:execution:trigger` | 面向终态 WorkflowRun 执行不可变派生式断点续跑 |
| `GET` | [`/workflows`](#get-listworkflows) | `ateng-job:read` | 分页检索 WorkflowDefinition（按 allowedWorkerGroups 全包含过滤） |
| `POST` | [`/workflows`](#post-createworkflow) | `ateng-job:definition:write` | 新建 WorkflowDefinition 并同事务记录 CREATE 修订 |
| `POST` | [`/workflows/validate`](#post-validateworkflowdag) | `ateng-job:read` | 静态预校验工作流 DAG 结构、Kahn 防环、条件引擎与同租户引用 |
| `GET` | [`/workflows/{key}`](#get-getworkflow) | `ateng-job:read` | 查询单个 WorkflowDefinition 详情（含拓扑与涉及工作组） |
| `PUT` | [`/workflows/{key}`](#put-updateworkflow) | `ateng-job:definition:write` | 基于乐观锁更新 WorkflowDefinition 并追加 UPDATE 修订 |
| `DELETE` | [`/workflows/{key}`](#delete-deleteworkflow) | `ateng-job:definition:write` | 原子删除无活跃运行实例的 WorkflowDefinition |
| `POST` | [`/workflows/{key}/disable`](#post-disableworkflow) | `ateng-job:definition:write` | 停用 WorkflowDefinition 并追加 DISABLE 修订 |
| `POST` | [`/workflows/{key}/enable`](#post-enableworkflow) | `ateng-job:definition:write` | 启用 WorkflowDefinition、重算下次触发时刻并追加 ENABLE 修订 |
| `GET` | [`/workflows/{key}/revisions`](#get-listworkflowrevisions) | `ateng-job:read` | 分页查询 WorkflowDefinition 变更修订历史与字段/DAG 联合 Diff |
| `GET` | [`/workflows/{key}/revisions/{revisionNo}`](#get-getworkflowrevision) | `ateng-job:read` | 查询单条 WorkflowRevision 完整受管配置与拓扑快照及联合 Diff |
| `POST` | [`/workflows/{key}/revisions/{revisionNo}/rollback`](#post-rollbackworkflow) | `ateng-job:definition:write` | 基于乐观锁一键追加式回滚 WorkflowDefinition 至历史版本 |
| `POST` | [`/workflows/{key}/trigger`](#post-triggerworkflow) | `ateng-job:execution:trigger` | 手动触发一次 WorkflowRun 并固化瞬时 DAG 快照 |

## 系统引导与运行大盘

运行时引导配置（含能力发现标志）、大盘聚合 KPI/趋势桶与在线节点处理器清单。

### `GET /bootstrap` {#get-bootstrap}

**获取运行时引导配置、主体权限与租户域** · 所需权限：`authenticated` · Operation ID：`bootstrap`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `embed` | `query` | 否 | boolean | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [BootstrapResponse](#schema-bootstrapresponse) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/bootstrap"
```

### `GET /handlers` {#get-listhandlers}

**列出本地与在线节点注册的 JobHandler** · 所需权限：`ateng-job:read` · Operation ID：`listHandlers`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → array&lt;[HandlerSummaryResponse](#schema-handlersummaryresponse)&gt; |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/handlers"
```

### `GET /overview/metrics` {#get-overviewmetrics}

**查询大盘聚合 KPI 与时序桶趋势** · 所需权限：`ateng-job:read` · Operation ID：`overviewMetrics`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `from` | `query` | 否 | string | - |
| `to` | `query` | 否 | string | - |
| `buckets` | `query` | 否 | integer | - |
| `workerGroup` | `query` | 否 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [OverviewMetricsResponse](#schema-overviewmetricsresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/overview/metrics"
```

## 任务定义与 Cron 预演

JobDefinition 全套 CRUD（乐观锁）、批量启停、手动触发、变更审计回滚、入参 JSON Schema 与 6 位 Cron 时区/排除日历预演。

### `POST /cron/preview` {#post-previewcron}

**按指定时区与可选排除日历预演 6 位 Cron 未来 N 次触发时刻** · 所需权限：`ateng-job:read` · Operation ID：`previewCron`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[CronPreviewRequest](#schema-cronpreviewrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [CronPreviewResponse](#schema-cronpreviewresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/cron/preview"
```

### `GET /definitions` {#get-listdefinitions}

**分页查询 JobDefinition** · 所需权限：`ateng-job:read` · Operation ID：`listDefinitions`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `workerGroup` | `query` | 否 | string | - |
| `keyword` | `query` | 否 | string | - |
| `triggerType` | `query` | 否 | string | - |
| `enabled` | `query` | 否 | boolean | - |
| `page` | `query` | 否 | integer | - |
| `size` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → object |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/definitions"
```

### `POST /definitions` {#post-createdefinition}

**新建 JobDefinition** · 所需权限：`ateng-job:definition:write` · Operation ID：`createDefinition`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[CreateDefinitionRequest](#schema-createdefinitionrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `201` | 操作成功 | `application/json` → [JobDefinitionResponse](#schema-jobdefinitionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/definitions"
```

### `POST /definitions/batch-disable` {#post-batchdisabledefinitions}

**批量停用 JobDefinition（返回逐项成功与失败明细）** · 所需权限：`ateng-job:definition:write` · Operation ID：`batchDisableDefinitions`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[BatchToggleDefinitionsRequest](#schema-batchtoggledefinitionsrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [BatchToggleDefinitionsResponse](#schema-batchtoggledefinitionsresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/definitions/batch-disable"
```

### `POST /definitions/batch-enable` {#post-batchenabledefinitions}

**批量启用 JobDefinition（返回逐项成功与失败明细）** · 所需权限：`ateng-job:definition:write` · Operation ID：`batchEnableDefinitions`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[BatchToggleDefinitionsRequest](#schema-batchtoggledefinitionsrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [BatchToggleDefinitionsResponse](#schema-batchtoggledefinitionsresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/definitions/batch-enable"
```

### `GET /definitions/{key}` {#get-getdefinition}

**查询单个 JobDefinition** · 所需权限：`ateng-job:read` · Operation ID：`getDefinition`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [JobDefinitionResponse](#schema-jobdefinitionresponse) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-report"
```

### `PUT /definitions/{key}` {#put-updatedefinition}

**乐观锁更新 JobDefinition** · 所需权限：`ateng-job:definition:write` · Operation ID：`updateDefinition`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[UpdateDefinitionRequest](#schema-updatedefinitionrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [JobDefinitionResponse](#schema-jobdefinitionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X PUT \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-report"
```

### `DELETE /definitions/{key}` {#delete-deletedefinition}

**删除无活跃执行且未被工作流引用的 JobDefinition** · 所需权限：`ateng-job:definition:write` · Operation ID：`deleteDefinition`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `204` | 操作成功 | - |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X DELETE \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-report"
```

### `POST /definitions/{key}/disable` {#post-disabledefinition}

**停用 JobDefinition** · 所需权限：`ateng-job:definition:write` · Operation ID：`disableDefinition`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [JobDefinitionResponse](#schema-jobdefinitionresponse) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-report/disable"
```

### `POST /definitions/{key}/enable` {#post-enabledefinition}

**启用 JobDefinition 并重算下次触发时刻** · 所需权限：`ateng-job:definition:write` · Operation ID：`enableDefinition`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [JobDefinitionResponse](#schema-jobdefinitionresponse) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-report/enable"
```

### `GET /definitions/{key}/revisions` {#get-listdefinitionrevisions}

**分页查询 JobDefinition 变更修订历史与字段级 Diff** · 所需权限：`ateng-job:read` · Operation ID：`listDefinitionRevisions`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `action` | `query` | 否 | string（`CREATE` / `UPDATE` / `ENABLE` / `DISABLE` / `ROLLBACK`） | - |
| `page` | `query` | 否 | integer | - |
| `size` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → object |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-report/revisions"
```

### `GET /definitions/{key}/revisions/{revisionNo}` {#get-getdefinitionrevision}

**查询单条 DefinitionRevision 完整配置快照与字段 Diff** · 所需权限：`ateng-job:read` · Operation ID：`getDefinitionRevision`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `revisionNo` | `path` | 是 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [DefinitionRevisionDetailResponse](#schema-definitionrevisiondetailresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-report/revisions/1"
```

### `POST /definitions/{key}/revisions/{revisionNo}/rollback` {#post-rollbackdefinition}

**基于乐观锁一键追加式回滚 JobDefinition 至历史版本** · 所需权限：`ateng-job:definition:write` · Operation ID：`rollbackDefinition`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `revisionNo` | `path` | 是 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[RollbackDefinitionRequest](#schema-rollbackdefinitionrequest)（可选）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [RollbackDefinitionResponse](#schema-rollbackdefinitionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-report/revisions/1/rollback"
```

### `GET /definitions/{key}/schema` {#get-getdefinitionschema}

**获取定义入参 JSON Schema** · 所需权限：`ateng-job:read` · Operation ID：`getDefinitionSchema`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [DefinitionSchemaResponse](#schema-definitionschemaresponse) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-report/schema"
```

### `POST /definitions/{key}/trigger` {#post-triggerdefinition}

**手动触发一次 JobExecution** · 所需权限：`ateng-job:execution:trigger` · Operation ID：`triggerDefinition`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[TriggerDefinitionRequest](#schema-triggerdefinitionrequest)（可选）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `201` | 操作成功 | `application/json` → [JobExecutionResponse](#schema-jobexecutionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-report/trigger"
```

## 业务排除日历（ExclusionCalendar）

排除日历 CRUD、租户与 global 公共域复用以及年度节假日批量 JSON 导入导出。

### `GET /calendars` {#get-listcalendars}

**分页查询当前租户及可选平台公共 ExclusionCalendar** · 所需权限：`ateng-job:read` · Operation ID：`listCalendars`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `includeGlobal` | `query` | 否 | boolean | - |
| `keyword` | `query` | 否 | string | - |
| `page` | `query` | 否 | integer | - |
| `size` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → object |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/calendars"
```

### `POST /calendars` {#post-createcalendar}

**新建 ExclusionCalendar（写 global 域须 TENANT_ADMIN）** · 所需权限：`ateng-job:definition:write` · Operation ID：`createCalendar`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[CreateCalendarRequest](#schema-createcalendarrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `201` | 操作成功 | `application/json` → [ExclusionCalendarResponse](#schema-exclusioncalendarresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/calendars"
```

### `GET /calendars/export` {#get-exportcalendars}

**导出 ExclusionCalendar 年度节假日批量 JSON** · 所需权限：`ateng-job:read` · Operation ID：`exportCalendars`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `includeGlobal` | `query` | 否 | boolean | - |
| `keys` | `query` | 否 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [CalendarExportResponse](#schema-calendarexportresponse) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/calendars/export"
```

### `POST /calendars/import` {#post-importcalendars}

**批量导入 ExclusionCalendar JSON（写 global 域须 TENANT_ADMIN）** · 所需权限：`ateng-job:definition:write` · Operation ID：`importCalendars`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[ImportCalendarsRequest](#schema-importcalendarsrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [ImportCalendarsResponse](#schema-importcalendarsresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/calendars/import"
```

### `GET /calendars/{key}` {#get-getcalendar}

**查询单个 ExclusionCalendar（默认租户优先回落 global）** · 所需权限：`ateng-job:read` · Operation ID：`getCalendar`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `scope` | `query` | 否 | string（`resolved` / `tenant` / `global`） | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [ExclusionCalendarResponse](#schema-exclusioncalendarresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/calendars/daily-report"
```

### `PUT /calendars/{key}` {#put-updatecalendar}

**乐观锁更新 ExclusionCalendar 并联动重算受影响启用定义** · 所需权限：`ateng-job:definition:write` · Operation ID：`updateCalendar`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[UpdateCalendarRequest](#schema-updatecalendarrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [ExclusionCalendarResponse](#schema-exclusioncalendarresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X PUT \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/calendars/daily-report"
```

### `DELETE /calendars/{key}` {#delete-deletecalendar}

**删除未被任意 JobDefinition 或 WorkflowDefinition 引用的 ExclusionCalendar** · 所需权限：`ateng-job:definition:write` · Operation ID：`deleteCalendar`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `scope` | `query` | 否 | string（`tenant` / `global`） | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `204` | 操作成功 | - |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X DELETE \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/calendars/daily-report"
```

## 执行历史、动态分片与实时/全局日志

多维精确时间窗执行检索、协作式取消、广播子执行与动态分片查询、失败分片不可变续跑、人工重跑、原生鉴权 SSE 日志流及跨执行全文检索。

### `GET /executions` {#get-listexecutions}

**按多维条件与精确到秒时间窗分页查询执行历史** · 所需权限：`ateng-job:read` · Operation ID：`listExecutions`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `definitionKey` | `query` | 否 | string | - |
| `workerGroup` | `query` | 否 | string | - |
| `status` | `query` | 否 | string | - |
| `triggerSource` | `query` | 否 | string | - |
| `bizKey` | `query` | 否 | string | - |
| `traceParent` | `query` | 否 | string | - |
| `from` | `query` | 否 | string | - |
| `to` | `query` | 否 | string | - |
| `executionKind` | `query` | 否 | string（`STANDARD` / `BROADCAST_PARENT` / `BROADCAST_CHILD` / `SHARD_PARENT` / `SHARD_MAP` / `SHARD_TASK` / `SHARD_REDUCE` / `WORKFLOW_NODE`） | - |
| `topLevelOnly` | `query` | 否 | boolean | - |
| `leaseOwner` | `query` | 否 | string | - |
| `page` | `query` | 否 | integer | - |
| `size` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → object |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/executions"
```

### `POST /executions/cancel-by-biz-key` {#post-cancelexecutionbybizkey}

**按业务幂等键 (definitionKey + bizKey) 原子取消活跃 JobExecution** · 所需权限：`ateng-job:execution:cancel` · Operation ID：`cancelExecutionByBizKey`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[CancelByBizKeyRequest](#schema-cancelbybizkeyrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [CancelByBizKeyResponse](#schema-cancelbybizkeyresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/executions/cancel-by-biz-key"
```

### `GET /executions/{id}` {#get-getexecution}

**查询单个 JobExecution 详情** · 所需权限：`ateng-job:read` · Operation ID：`getExecution`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `id` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [JobExecutionResponse](#schema-jobexecutionresponse) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001"
```

### `POST /executions/{id}/cancel` {#post-cancelexecution}

**取消活跃 JobExecution** · 所需权限：`ateng-job:execution:cancel` · Operation ID：`cancelExecution`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `id` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [CancelExecutionResponse](#schema-cancelexecutionresponse) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001/cancel"
```

### `GET /executions/{id}/children` {#get-listexecutionchildren}

**查询广播父执行实例下的子执行明细与聚合进度统计** · 所需权限：`ateng-job:read` · Operation ID：`listExecutionChildren`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `id` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [ExecutionChildrenResponse](#schema-executionchildrenresponse) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001/children"
```

### `GET /executions/{id}/logs` {#get-listexecutionlogs}

**按 (attempt, seq) 游标分页查询执行结构化日志** · 所需权限：`ateng-job:log:read` · Operation ID：`listExecutionLogs`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `id` | `path` | 是 | string | - |
| `attempt` | `query` | 否 | integer | - |
| `afterSeq` | `query` | 否 | integer | - |
| `limit` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [ExecutionLogPageResponse](#schema-executionlogpageresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001/logs"
```

### `GET /executions/{id}/logs/stream` {#get-streamexecutionlogs}

**原生鉴权 SSE 实时执行日志流（支持 Last-Event-ID 断点续传与终态收口）** · 所需权限：`ateng-job:log:read` · Operation ID：`streamExecutionLogs`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `id` | `path` | 是 | string | - |
| `Last-Event-ID` | `header` | 否 | string | 断点游标，格式为 &lt;attempt&gt;:&lt;seq&gt; |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `text/event-stream` → string |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `501` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `503` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -N \
  -H "Accept: text/event-stream" \
  -H "Last-Event-ID: 1:0" \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001/logs/stream"
```

### `POST /executions/{id}/rerun` {#post-rerunexecution}

**人工重跑并派生全新不可变 JobExecution** · 所需权限：`ateng-job:execution:trigger` · Operation ID：`rerunExecution`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `id` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[RerunExecutionRequest](#schema-rerunexecutionrequest)（可选）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `201` | 操作成功 | `application/json` → [RerunExecutionResponse](#schema-rerunexecutionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001/rerun"
```

### `POST /executions/{id}/resume-failed-shards` {#post-resumefailedshards}

**面向终态动态切片父实例派生全新不可变实例续跑失败/取消分片** · 所需权限：`ateng-job:execution:trigger` · Operation ID：`resumeFailedShards`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `id` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[ResumeShardingExecutionRequest](#schema-resumeshardingexecutionrequest)（可选）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `201` | 操作成功 | `application/json` → [ResumeShardingExecutionResponse](#schema-resumeshardingexecutionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001/resume-failed-shards"
```

### `GET /executions/{id}/shards` {#get-listexecutionshards}

**分页筛选查询动态切片父执行实例的实时进度、聚合统计与子分片明细** · 所需权限：`ateng-job:read` · Operation ID：`listExecutionShards`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `id` | `path` | 是 | string | - |
| `status` | `query` | 否 | string（`PENDING` / `RUNNING` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `DISCARDED`） | - |
| `page` | `query` | 否 | integer | - |
| `size` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [ExecutionShardsResponse](#schema-executionshardsresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001/shards"
```

### `GET /logs/search` {#get-searchlogs}

**跨 JobExecution 全局全文日志检索（需装配 ES/ClickHouse SearchableJobLogStore，强收口租户与 allowedWorkerGroups）** · 所需权限：`ateng-job:log:read` · Operation ID：`searchLogs`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `keyword` | `query` | 否 | string | - |
| `definitionKey` | `query` | 否 | string | - |
| `workerGroup` | `query` | 否 | string | - |
| `level` | `query` | 否 | string（`INFO` / `WARN` / `ERROR` / `SYSTEM`） | - |
| `from` | `query` | 否 | string | - |
| `to` | `query` | 否 | string | - |
| `page` | `query` | 否 | integer | - |
| `size` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → object |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `501` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `503` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/logs/search"
```

## 工作流 DAG 编排、修订审计与断点续跑

WorkflowDefinition 乐观锁 CRUD、Kahn 拓扑与条件引擎预校验、WorkflowRevision 审计回滚，以及 WorkflowRun 触发、取消与不可变断点续跑。

### `GET /workflow-runs` {#get-listworkflowruns}

**分页倒序查询 WorkflowRun 历史（按 allowedWorkerGroups 全包含过滤）** · 所需权限：`ateng-job:read` · Operation ID：`listWorkflowRuns`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `workflowKey` | `query` | 否 | string | - |
| `status` | `query` | 否 | string（`PENDING` / `RUNNING` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `DISCARDED`） | - |
| `bizKey` | `query` | 否 | string | - |
| `page` | `query` | 否 | integer | - |
| `size` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → object |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/workflow-runs"
```

### `POST /workflow-runs/cancel-by-biz-key` {#post-cancelworkflowrunbybizkey}

**按活跃业务幂等键 (workflowKey + bizKey) 原子取消 WorkflowRun** · 所需权限：`ateng-job:execution:cancel` · Operation ID：`cancelWorkflowRunByBizKey`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[CancelWorkflowRunByBizKeyRequest](#schema-cancelworkflowrunbybizkeyrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [CancelWorkflowRunByBizKeyResponse](#schema-cancelworkflowrunbybizkeyresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/workflow-runs/cancel-by-biz-key"
```

### `GET /workflow-runs/{runId}` {#get-getworkflowrundetail}

**查询单次 WorkflowRun 及全量 WorkflowNodeRun 节点状态详情** · 所需权限：`ateng-job:read` · Operation ID：`getWorkflowRunDetail`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `runId` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [WorkflowRunDetailResponse](#schema-workflowrundetailresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/workflow-runs/01940000-0000-7000-8000-000000000002"
```

### `POST /workflow-runs/{runId}/cancel` {#post-cancelworkflowrun}

**人工中止指定 WorkflowRun 并级联取消挂起节点与在途子执行** · 所需权限：`ateng-job:execution:cancel` · Operation ID：`cancelWorkflowRun`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `runId` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [CancelWorkflowRunResponse](#schema-cancelworkflowrunresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/workflow-runs/01940000-0000-7000-8000-000000000002/cancel"
```

### `POST /workflow-runs/{runId}/resume` {#post-resumeworkflowrun}

**面向终态 WorkflowRun 执行不可变派生式断点续跑** · 所需权限：`ateng-job:execution:trigger` · Operation ID：`resumeWorkflowRun`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `runId` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[ResumeWorkflowRunRequest](#schema-resumeworkflowrunrequest)（可选）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `201` | 操作成功 | `application/json` → [ResumeWorkflowRunResponse](#schema-resumeworkflowrunresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/workflow-runs/01940000-0000-7000-8000-000000000002/resume"
```

### `GET /workflows` {#get-listworkflows}

**分页检索 WorkflowDefinition（按 allowedWorkerGroups 全包含过滤）** · 所需权限：`ateng-job:read` · Operation ID：`listWorkflows`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `keyword` | `query` | 否 | string | - |
| `triggerType` | `query` | 否 | string（`CRON` / `MANUAL`） | - |
| `enabled` | `query` | 否 | boolean | - |
| `page` | `query` | 否 | integer | - |
| `size` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → object |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/workflows"
```

### `POST /workflows` {#post-createworkflow}

**新建 WorkflowDefinition 并同事务记录 CREATE 修订** · 所需权限：`ateng-job:definition:write` · Operation ID：`createWorkflow`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[CreateWorkflowRequest](#schema-createworkflowrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `201` | 操作成功 | `application/json` → [WorkflowDefinitionResponse](#schema-workflowdefinitionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/workflows"
```

### `POST /workflows/validate` {#post-validateworkflowdag}

**静态预校验工作流 DAG 结构、Kahn 防环、条件引擎与同租户引用** · 所需权限：`ateng-job:read` · Operation ID：`validateWorkflowDag`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[ValidateWorkflowDagRequest](#schema-validateworkflowdagrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [ValidateWorkflowDagResponse](#schema-validateworkflowdagresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/workflows/validate"
```

### `GET /workflows/{key}` {#get-getworkflow}

**查询单个 WorkflowDefinition 详情（含拓扑与涉及工作组）** · 所需权限：`ateng-job:read` · Operation ID：`getWorkflow`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [WorkflowDefinitionResponse](#schema-workflowdefinitionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/workflows/daily-report"
```

### `PUT /workflows/{key}` {#put-updateworkflow}

**基于乐观锁更新 WorkflowDefinition 并追加 UPDATE 修订** · 所需权限：`ateng-job:definition:write` · Operation ID：`updateWorkflow`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[UpdateWorkflowRequest](#schema-updateworkflowrequest)（必填）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [WorkflowDefinitionResponse](#schema-workflowdefinitionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X PUT \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/workflows/daily-report"
```

### `DELETE /workflows/{key}` {#delete-deleteworkflow}

**原子删除无活跃运行实例的 WorkflowDefinition** · 所需权限：`ateng-job:definition:write` · Operation ID：`deleteWorkflow`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `204` | 操作成功 | - |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X DELETE \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/workflows/daily-report"
```

### `POST /workflows/{key}/disable` {#post-disableworkflow}

**停用 WorkflowDefinition 并追加 DISABLE 修订** · 所需权限：`ateng-job:definition:write` · Operation ID：`disableWorkflow`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[ToggleWorkflowRequest](#schema-toggleworkflowrequest)（可选）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [WorkflowDefinitionResponse](#schema-workflowdefinitionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/workflows/daily-report/disable"
```

### `POST /workflows/{key}/enable` {#post-enableworkflow}

**启用 WorkflowDefinition、重算下次触发时刻并追加 ENABLE 修订** · 所需权限：`ateng-job:definition:write` · Operation ID：`enableWorkflow`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[ToggleWorkflowRequest](#schema-toggleworkflowrequest)（可选）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [WorkflowDefinitionResponse](#schema-workflowdefinitionresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/workflows/daily-report/enable"
```

### `GET /workflows/{key}/revisions` {#get-listworkflowrevisions}

**分页查询 WorkflowDefinition 变更修订历史与字段/DAG 联合 Diff** · 所需权限：`ateng-job:read` · Operation ID：`listWorkflowRevisions`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `action` | `query` | 否 | string（`CREATE` / `UPDATE` / `ENABLE` / `DISABLE` / `ROLLBACK`） | - |
| `page` | `query` | 否 | integer | - |
| `size` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → object |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/workflows/daily-report/revisions"
```

### `GET /workflows/{key}/revisions/{revisionNo}` {#get-getworkflowrevision}

**查询单条 WorkflowRevision 完整受管配置与拓扑快照及联合 Diff** · 所需权限：`ateng-job:read` · Operation ID：`getWorkflowRevision`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `revisionNo` | `path` | 是 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [WorkflowRevisionDetailResponse](#schema-workflowrevisiondetailresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/workflows/daily-report/revisions/1"
```

### `POST /workflows/{key}/revisions/{revisionNo}/rollback` {#post-rollbackworkflow}

**基于乐观锁一键追加式回滚 WorkflowDefinition 至历史版本** · 所需权限：`ateng-job:definition:write` · Operation ID：`rollbackWorkflow`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `revisionNo` | `path` | 是 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[RollbackWorkflowRequest](#schema-rollbackworkflowrequest)（可选）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [RollbackWorkflowResponse](#schema-rollbackworkflowresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/workflows/daily-report/revisions/1/rollback"
```

### `POST /workflows/{key}/trigger` {#post-triggerworkflow}

**手动触发一次 WorkflowRun 并固化瞬时 DAG 快照** · 所需权限：`ateng-job:execution:trigger` · Operation ID：`triggerWorkflow`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `key` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**请求体**

- `application/json`：[TriggerWorkflowApiRequest](#schema-triggerworkflowapirequest)（可选）

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `201` | 操作成功 | `application/json` → [WorkflowRunResponse](#schema-workflowrunresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{}' \
  "http://localhost:8080/ateng-job/api/v1/workflows/daily-report/trigger"
```

## 集群节点观测

集群 WorkerNode 心跳存活、接入模式（DIRECT_JDBC / HTTP_PULL）、角色掩码与实时并发槽位容量。

### `GET /nodes` {#get-listnodes}

**分页查询集群 WorkerNode 存活、环境元数据与容量（ONLINE 置顶）** · 所需权限：`ateng-job:read` · Operation ID：`listNodes`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `workerGroup` | `query` | 否 | string | - |
| `status` | `query` | 否 | string | - |
| `page` | `query` | 否 | integer | - |
| `size` | `query` | 否 | integer | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → object |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/nodes"
```

### `DELETE /nodes/offline` {#delete-cleanupofflinenodes}

**批量清理主体数据域内处于 OFFLINE 状态的历史 WorkerNode** · 所需权限：`ateng-job:definition:write` · Operation ID：`cleanupOfflineNodes`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `workerGroup` | `query` | 否 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [CleanupOfflineNodesResponse](#schema-cleanupofflinenodesresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X DELETE \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/nodes/offline"
```

### `GET /nodes/{nodeId}` {#get-nodedetail}

**查询单个 WorkerNode 详情、在途执行与近期执行历史** · 所需权限：`ateng-job:read` · Operation ID：`nodeDetail`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `nodeId` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → [WorkerNodeDetailResponse](#schema-workernodedetailresponse) |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/nodes/{nodeId}"
```

### `DELETE /nodes/{nodeId}` {#delete-deleteofflinenode}

**手动删除单个处于 OFFLINE 状态的 WorkerNode（禁止删除 ONLINE 节点）** · 所需权限：`ateng-job:definition:write` · Operation ID：`deleteOfflineNode`

**请求参数**

| 名称 | 位置 | 必填 | 类型 | 说明 |
| :--- | :--- | :---: | :--- | :--- |
| `nodeId` | `path` | 是 | string | - |
| `X-Tenant-Id` | `header` | 否 | string | 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） |

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `204` | 操作成功 | - |
| `400` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `409` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X DELETE \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/nodes/{nodeId}"
```

## 契约导出

运行时导出 OpenAPI 3.1.0 JSON 文档（零 springdoc 依赖）。

### `GET /openapi.json` {#get-openapi}

**导出 OpenAPI 3.1.0 文档** · 所需权限：`ateng-job:read` · Operation ID：`openApi`

**响应状态**

| 状态码 | 说明 | Content-Type / Schema |
| :---: | :--- | :--- |
| `200` | 操作成功 | `application/json` → object |
| `401` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `403` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |
| `404` | RFC 9457 Problem Details | `application/problem+json` → [ProblemDetail](#schema-problemdetail) |

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/openapi.json"
```

## 核心数据模型（Components / Schemas）

以下 Schema 均由后端 `VictoolsJobSchemaGenerator`（JSON Schema Draft 2020-12）自动导出，与运行时控制面逐字段一致。

### BatchToggleDefinitionsRequest {#schema-batchtoggledefinitionsrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `definitionKeys` | array&lt;string&gt; | 否 | - |

### BatchToggleDefinitionsResponse {#schema-batchtoggledefinitionsresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `enabled` | boolean | 否 | - |
| `failed` | array&lt;object&gt; | 否 | - |
| `failedCount` | integer | 否 | - |
| `succeededCount` | integer | 否 | - |
| `succeededKeys` | array&lt;string&gt; | 否 | - |
| `total` | integer | 否 | - |

### BootstrapResponse {#schema-bootstrapresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `apiPrefix` | string | 否 | - |
| `authMode` | string | 否 | - |
| `basePath` | string | 否 | - |
| `capabilities` | object | 否 | - |
| `embedMode` | boolean | 否 | - |
| `principal` | object | 否 | - |
| `roles` | object | 否 | - |
| `serverTimeMs` | integer | 否 | - |
| `tenantScope` | object | 否 | - |
| `version` | string | 否 | - |

### CalendarExportResponse {#schema-calendarexportresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `calendars` | array&lt;object&gt; | 否 | - |
| `exportedAt` | integer | 否 | - |
| `formatVersion` | string | 否 | - |
| `tenantId` | string | 否 | - |

### CancelByBizKeyRequest {#schema-cancelbybizkeyrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `bizKey` | string | 否 | - |
| `definitionKey` | string | 否 | - |

### CancelByBizKeyResponse {#schema-cancelbybizkeyresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `bizKey` | string | 否 | - |
| `cancelledBy` | string | 否 | - |
| `definitionKey` | string | 否 | - |
| `result` | string（`NOT_FOUND` / `CANCELLED_IMMEDIATELY` / `CANCEL_REQUESTED`） | 否 | - |
| `tenantId` | string | 否 | - |

### CancelExecutionResponse {#schema-cancelexecutionresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `cancelledBy` | string | 否 | - |
| `executionId` | string | 否 | - |
| `result` | string（`NOT_FOUND` / `CANCELLED_IMMEDIATELY` / `CANCEL_REQUESTED`） | 否 | - |

### CancelWorkflowRunByBizKeyRequest {#schema-cancelworkflowrunbybizkeyrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `bizKey` | string | 否 | - |
| `workflowKey` | string | 否 | - |

### CancelWorkflowRunByBizKeyResponse {#schema-cancelworkflowrunbybizkeyresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `bizKey` | string | 否 | - |
| `operator` | string | 否 | - |
| `result` | string（`NOT_FOUND` / `CANCELLED_IMMEDIATELY` / `CANCEL_REQUESTED`） | 否 | - |
| `tenantId` | string | 否 | - |
| `workflowKey` | string | 否 | - |

### CancelWorkflowRunResponse {#schema-cancelworkflowrunresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `operator` | string | 否 | - |
| `result` | string（`NOT_FOUND` / `CANCELLED_IMMEDIATELY` / `CANCEL_REQUESTED`） | 否 | - |
| `runId` | string | 否 | - |

### CleanupOfflineNodesResponse {#schema-cleanupofflinenodesresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `deletedCount` | integer | 否 | - |
| `serverTimeMs` | integer | 否 | - |
| `workerGroup` | string | 否 | - |

### CreateCalendarRequest {#schema-createcalendarrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `calendarKey` | string | 否 | - |
| `description` | string | 否 | - |
| `displayName` | string | 否 | - |
| `global` | boolean | 否 | - |
| `rules` | object | 否 | - |
| `rulesJson` | string | 否 | - |
| `zoneId` | string | 否 | - |

### CreateDefinitionRequest {#schema-createdefinitionrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `alertCooldownMs` | integer | 否 | - |
| `alertFailureThreshold` | integer | 否 | - |
| `calendarKey` | string | 否 | - |
| `defaultParams` | string | 否 | - |
| `definitionKey` | string | 否 | - |
| `description` | string | 否 | - |
| `displayName` | string | 否 | - |
| `enabled` | boolean | 否 | - |
| `executionMode` | string（`CLUSTER` / `BROADCAST` / `SHARDING`） | 否 | - |
| `failoverMaxRetries` | integer | 否 | - |
| `handlerName` | string | 否 | - |
| `maxConcurrency` | integer | 否 | - |
| `maxQueueSize` | integer | 否 | - |
| `maxRetries` | integer | 否 | - |
| `misfirePolicy` | string（`IGNORE` / `FIRE_ONCE`） | 否 | - |
| `misfireThresholdMs` | integer | 否 | - |
| `overlappingPolicy` | string（`SKIP` / `QUEUE` / `CONCURRENT` / `CANCEL_PREVIOUS`） | 否 | - |
| `paramsSchema` | string | 否 | - |
| `reason` | string | 否 | - |
| `retryBackoffMs` | integer | 否 | - |
| `shardFailFast` | boolean | 否 | - |
| `shardMaxConcurrency` | integer | 否 | - |
| `shardReduceOnPartialFailure` | boolean | 否 | - |
| `timeoutMs` | integer | 否 | - |
| `triggerConfig` | string | 否 | - |
| `triggerType` | string（`CRON` / `FIXED_RATE` / `FIXED_DELAY` / `MANUAL` / `ONE_SHOT`） | 否 | - |
| `workerGroup` | string | 否 | - |

### CreateWorkflowRequest {#schema-createworkflowrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `alertCooldownMs` | integer | 否 | - |
| `alertFailureThreshold` | integer | 否 | - |
| `calendarKey` | string | 否 | - |
| `dag` | object | 否 | - |
| `dagJson` | string | 否 | - |
| `defaultInput` | string | 否 | - |
| `description` | string | 否 | - |
| `displayName` | string | 否 | - |
| `enabled` | boolean | 否 | - |
| `failurePolicy` | string（`FAIL_FAST` / `WAIT_ACTIVE`） | 否 | - |
| `maxConcurrency` | integer | 否 | - |
| `maxQueueSize` | integer | 否 | - |
| `misfirePolicy` | string（`IGNORE` / `FIRE_ONCE`） | 否 | - |
| `misfireThresholdMs` | integer | 否 | - |
| `overlappingPolicy` | string（`SKIP` / `QUEUE` / `CONCURRENT` / `CANCEL_PREVIOUS`） | 否 | - |
| `reason` | string | 否 | - |
| `triggerConfig` | string | 否 | - |
| `triggerType` | string（`CRON` / `FIXED_RATE` / `FIXED_DELAY` / `MANUAL` / `ONE_SHOT`） | 否 | - |
| `workflowKey` | string | 否 | - |

### CronPreviewRequest {#schema-cronpreviewrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `calendarKey` | string | 否 | - |
| `count` | integer | 否 | - |
| `expression` | string | 否 | - |
| `fromMs` | integer | 否 | - |
| `zoneId` | string | 否 | - |

### CronPreviewResponse {#schema-cronpreviewresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `calendarKey` | string | 否 | - |
| `expression` | string | 否 | - |
| `nextTimes` | array&lt;object&gt; | 否 | - |
| `truncated` | boolean | 否 | - |
| `zoneId` | string | 否 | - |

### DefinitionRevisionDetailResponse {#schema-definitionrevisiondetailresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `action` | string（`CREATE` / `UPDATE` / `ENABLE` / `DISABLE` / `ROLLBACK`） | 否 | - |
| `createdAt` | integer | 否 | - |
| `definitionId` | string | 否 | - |
| `definitionKey` | string | 否 | - |
| `diff` | array&lt;object&gt; | 否 | - |
| `id` | string | 否 | - |
| `operator` | string | 否 | - |
| `reason` | string | 否 | - |
| `revisionNo` | integer | 否 | - |
| `rollbackFromRevision` | integer | 否 | - |
| `snapshot` | object | 否 | - |
| `tenantId` | string | 否 | - |

### DefinitionRevisionSummaryResponse {#schema-definitionrevisionsummaryresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `action` | string（`CREATE` / `UPDATE` / `ENABLE` / `DISABLE` / `ROLLBACK`） | 否 | - |
| `createdAt` | integer | 否 | - |
| `definitionId` | string | 否 | - |
| `definitionKey` | string | 否 | - |
| `diff` | array&lt;object&gt; | 否 | - |
| `id` | string | 否 | - |
| `operator` | string | 否 | - |
| `reason` | string | 否 | - |
| `revisionNo` | integer | 否 | - |
| `rollbackFromRevision` | integer | 否 | - |
| `tenantId` | string | 否 | - |

### DefinitionSchemaResponse {#schema-definitionschemaresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `defaultParams` | string | 否 | - |
| `definitionKey` | string | 否 | - |
| `handlerName` | string | 否 | - |
| `paramsSchema` | string | 否 | - |

### ExclusionCalendarResponse {#schema-exclusioncalendarresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `calendarKey` | string | 否 | - |
| `createdAt` | integer | 否 | - |
| `description` | string | 否 | - |
| `displayName` | string | 否 | - |
| `id` | string | 否 | - |
| `readOnly` | boolean | 否 | - |
| `referencingDefinitionCount` | integer | 否 | - |
| `rules` | object | 否 | - |
| `rulesJson` | string | 否 | - |
| `tenantId` | string | 否 | - |
| `updatedAt` | integer | 否 | - |
| `updatedBy` | string | 否 | - |
| `version` | integer | 否 | - |
| `zoneId` | string | 否 | - |

### ExecutionChildrenResponse {#schema-executionchildrenresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `cancelled` | integer | 否 | - |
| `discarded` | integer | 否 | - |
| `failed` | integer | 否 | - |
| `items` | array&lt;object&gt; | 否 | - |
| `parentExecutionId` | string | 否 | - |
| `parentExecutionKind` | string（`STANDARD` / `BROADCAST_PARENT` / `BROADCAST_CHILD` / `SHARD_PARENT` / `SHARD_MAP` / `SHARD_TASK` / `SHARD_REDUCE` / `WORKFLOW_NODE`） | 否 | - |
| `parentStatus` | string（`PENDING` / `RUNNING` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `DISCARDED`） | 否 | - |
| `pending` | integer | 否 | - |
| `running` | integer | 否 | - |
| `succeeded` | integer | 否 | - |
| `total` | integer | 否 | - |

### ExecutionLogEndEvent {#schema-executionlogendevent}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `executionId` | string | 否 | - |
| `lastAttempt` | integer | 否 | - |
| `lastSeq` | integer | 否 | - |
| `status` | string（`PENDING` / `RUNNING` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `DISCARDED`） | 否 | - |

### ExecutionLogHeartbeatEvent {#schema-executionlogheartbeatevent}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `ts` | integer | 否 | - |

### ExecutionLogItemResponse {#schema-executionlogitemresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `attempt` | integer | 否 | - |
| `level` | string（`INFO` / `WARN` / `ERROR` / `SYSTEM`） | 否 | - |
| `message` | string | 否 | - |
| `seq` | integer | 否 | - |
| `ts` | integer | 否 | - |

### ExecutionLogPageResponse {#schema-executionlogpageresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `afterSeq` | integer | 否 | - |
| `attempt` | integer | 否 | - |
| `executionId` | string | 否 | - |
| `executionStatus` | string（`PENDING` / `RUNNING` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `DISCARDED`） | 否 | - |
| `hasMore` | boolean | 否 | - |
| `items` | array&lt;object&gt; | 否 | - |
| `latestAttempt` | integer | 否 | - |
| `limit` | integer | 否 | - |
| `nextAfterSeq` | integer | 否 | - |
| `truncated` | boolean | 否 | - |

### ExecutionShardsResponse {#schema-executionshardsresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `cancelled` | integer | 否 | - |
| `completed` | integer | 否 | - |
| `discarded` | integer | 否 | - |
| `failed` | integer | 否 | - |
| `items` | array&lt;object&gt; | 否 | - |
| `page` | integer | 否 | - |
| `parentExecutionId` | string | 否 | - |
| `parentExecutionKind` | string（`STANDARD` / `BROADCAST_PARENT` / `BROADCAST_CHILD` / `SHARD_PARENT` / `SHARD_MAP` / `SHARD_TASK` / `SHARD_REDUCE` / `WORKFLOW_NODE`） | 否 | - |
| `parentStatus` | string（`PENDING` / `RUNNING` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `DISCARDED`） | 否 | - |
| `pending` | integer | 否 | - |
| `progressPercent` | number | 否 | - |
| `resumedFromExecutionId` | string | 否 | - |
| `running` | integer | 否 | - |
| `size` | integer | 否 | - |
| `succeeded` | integer | 否 | - |
| `total` | integer | 否 | - |
| `totalShards` | integer | 否 | - |

### HandlerSummaryResponse {#schema-handlersummaryresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `description` | string | 否 | - |
| `displayName` | string | 否 | - |
| `handlerName` | string | 否 | - |
| `onlineNodeIds` | array&lt;string&gt; | 否 | - |
| `paramsSchema` | string | 否 | - |
| `registeredLocally` | boolean | 否 | - |
| `workerGroup` | string | 否 | - |

### ImportCalendarsRequest {#schema-importcalendarsrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `calendars` | array&lt;object&gt; | 否 | - |
| `global` | boolean | 否 | - |
| `overwrite` | boolean | 否 | - |

### ImportCalendarsResponse {#schema-importcalendarsresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `created` | integer | 否 | - |
| `items` | array&lt;object&gt; | 否 | - |
| `skipped` | integer | 否 | - |
| `tenantId` | string | 否 | - |
| `total` | integer | 否 | - |
| `updated` | integer | 否 | - |

### JobDefinitionResponse {#schema-jobdefinitionresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `alertCooldownMs` | integer | 否 | - |
| `alertFailureThreshold` | integer | 否 | - |
| `calendarKey` | string | 否 | - |
| `consecutiveFailures` | integer | 否 | - |
| `createdAt` | integer | 否 | - |
| `defaultParams` | string | 否 | - |
| `definitionKey` | string | 否 | - |
| `description` | string | 否 | - |
| `displayName` | string | 否 | - |
| `enabled` | boolean | 否 | - |
| `executionMode` | string（`CLUSTER` / `BROADCAST` / `SHARDING`） | 否 | - |
| `failoverMaxRetries` | integer | 否 | - |
| `groupOnlineWorkerCount` | integer | 否 | - |
| `handlerName` | string | 否 | - |
| `handlerRegistered` | boolean | 否 | - |
| `id` | string | 否 | - |
| `lastAlertAt` | integer | 否 | - |
| `lastFireAt` | integer | 否 | - |
| `maxConcurrency` | integer | 否 | - |
| `maxQueueSize` | integer | 否 | - |
| `maxRetries` | integer | 否 | - |
| `misfirePolicy` | string（`IGNORE` / `FIRE_ONCE`） | 否 | - |
| `misfireThresholdMs` | integer | 否 | - |
| `nextFireAt` | integer | 否 | - |
| `onlineWorkerCount` | integer | 否 | - |
| `overlappingPolicy` | string（`SKIP` / `QUEUE` / `CONCURRENT` / `CANCEL_PREVIOUS`） | 否 | - |
| `paramsSchema` | string | 否 | - |
| `retryBackoffMs` | integer | 否 | - |
| `runningCount` | integer | 否 | - |
| `shardFailFast` | boolean | 否 | - |
| `shardMaxConcurrency` | integer | 否 | - |
| `shardReduceOnPartialFailure` | boolean | 否 | - |
| `source` | string（`CODE` / `CONSOLE` / `API`） | 否 | - |
| `suppressedAlertCount` | integer | 否 | - |
| `tenantId` | string | 否 | - |
| `timeoutMs` | integer | 否 | - |
| `triggerConfig` | string | 否 | - |
| `triggerType` | string（`CRON` / `FIXED_RATE` / `FIXED_DELAY` / `MANUAL` / `ONE_SHOT`） | 否 | - |
| `updatedAt` | integer | 否 | - |
| `updatedBy` | string | 否 | - |
| `version` | integer | 否 | - |
| `workerGroup` | string | 否 | - |

### JobExecutionResponse {#schema-jobexecutionresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `active` | boolean | 否 | - |
| `attempt` | integer | 否 | - |
| `bizKey` | string | 否 | - |
| `cancelRequested` | boolean | 否 | - |
| `createdAt` | integer | 否 | - |
| `definitionId` | string | 否 | - |
| `definitionKey` | string | 否 | - |
| `errorCode` | string | 否 | - |
| `errorMessage` | string | 否 | - |
| `errorStack` | string | 否 | - |
| `executionKind` | string（`STANDARD` / `BROADCAST_PARENT` / `BROADCAST_CHILD` / `SHARD_PARENT` / `SHARD_MAP` / `SHARD_TASK` / `SHARD_REDUCE` / `WORKFLOW_NODE`） | 否 | - |
| `failoverAttempts` | integer | 否 | - |
| `finishedAt` | integer | 否 | - |
| `handlerName` | string | 否 | - |
| `id` | string | 否 | - |
| `leaseOwner` | string | 否 | - |
| `maxRetries` | integer | 否 | - |
| `outputJson` | string | 否 | - |
| `paramsSnapshot` | string | 否 | - |
| `parentExecutionId` | string | 否 | - |
| `resultSummary` | string | 否 | - |
| `resumedFromExecutionId` | string | 否 | - |
| `reusedSnapshot` | boolean | 否 | - |
| `rootExecutionId` | string | 否 | - |
| `scheduledAt` | integer | 否 | - |
| `shardIndex` | integer | 否 | - |
| `shardTotal` | integer | 否 | - |
| `startedAt` | integer | 否 | - |
| `status` | string（`PENDING` / `RUNNING` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `DISCARDED`） | 否 | - |
| `targetNodeId` | string | 否 | - |
| `tenantId` | string | 否 | - |
| `traceParent` | string | 否 | - |
| `triggerSource` | string（`SCHEDULED` / `MANUAL` / `ONE_SHOT` / `RERUN`） | 否 | - |
| `triggeredBy` | string | 否 | - |
| `updatedAt` | integer | 否 | - |
| `workerGroup` | string | 否 | - |
| `workflowNodeId` | string | 否 | - |

### LogSearchHitResponse {#schema-logsearchhitresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `attempt` | integer | 否 | - |
| `definitionKey` | string | 否 | - |
| `executionId` | string | 否 | - |
| `level` | string（`INFO` / `WARN` / `ERROR` / `SYSTEM`） | 否 | - |
| `loggedAt` | integer | 否 | - |
| `message` | string | 否 | - |
| `seq` | integer | 否 | - |
| `tenantId` | string | 否 | - |
| `workerGroup` | string | 否 | - |

### OverviewMetricsResponse {#schema-overviewmetricsresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `avgDurationMs` | number | 否 | - |
| `cancelledInWindow` | integer | 否 | - |
| `disabledDefinitions` | integer | 否 | - |
| `discardedInWindow` | integer | 否 | - |
| `enabledDefinitions` | integer | 否 | - |
| `failedInWindow` | integer | 否 | - |
| `fromMs` | integer | 否 | - |
| `offlineNodes` | integer | 否 | - |
| `onlineNodes` | integer | 否 | - |
| `pendingActive` | integer | 否 | - |
| `runningActive` | integer | 否 | - |
| `succeededInWindow` | integer | 否 | - |
| `successRate` | number | 否 | 有效执行成功率（0.0-1.0）：SUCCEEDED / (SUCCEEDED + FAILED)，不含 CANCELLED 与 DISCARDED；无有效执行样本时返回 1.0 |
| `toMs` | integer | 否 | - |
| `totalDefinitions` | integer | 否 | - |
| `totalInWindow` | integer | 否 | - |
| `totalNodeActiveCount` | integer | 否 | - |
| `totalNodeCapacity` | integer | 否 | - |
| `trend` | array&lt;object&gt; | 否 | - |
| `unregisteredDefinitions` | integer | 否 | - |

### ProblemDetail {#schema-problemdetail}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `code` | string | 否 | - |
| `detail` | string | 否 | - |
| `instance` | string | 否 | - |
| `requiredPermission` | string | 否 | - |
| `status` | integer | 否 | - |
| `title` | string | 否 | - |
| `type` | string | 否 | - |
| `workerGroup` | string | 否 | - |

### RerunExecutionRequest {#schema-rerunexecutionrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `bizKey` | string | 否 | - |
| `delayMs` | integer | 否 | - |
| `params` | object | 否 | - |
| `scheduledAt` | integer | 否 | - |

### RerunExecutionResponse {#schema-rerunexecutionresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `execution` | object | 否 | - |
| `sourceExecutionId` | string | 否 | - |

### ResumeShardingExecutionRequest {#schema-resumeshardingexecutionrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `bizKey` | string | 否 | - |
| `delayMs` | integer | 否 | - |
| `scheduledAt` | integer | 否 | - |

### ResumeShardingExecutionResponse {#schema-resumeshardingexecutionresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `execution` | object | 否 | - |
| `sourceExecutionId` | string | 否 | - |

### ResumeWorkflowRunRequest {#schema-resumeworkflowrunrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `bizKey` | string | 否 | - |
| `delayMs` | integer | 否 | - |
| `fromNodeIds` | array&lt;string&gt; | 否 | - |
| `input` | object | 否 | - |
| `overrideInput` | boolean | 否 | - |
| `scheduledAt` | integer | 否 | - |

### ResumeWorkflowRunResponse {#schema-resumeworkflowrunresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `run` | object | 否 | - |
| `sourceRunId` | string | 否 | - |

### RollbackDefinitionRequest {#schema-rollbackdefinitionrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `reason` | string | 否 | - |
| `version` | integer | 否 | - |

### RollbackDefinitionResponse {#schema-rollbackdefinitionresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `definition` | object | 否 | - |
| `revision` | object | 否 | - |
| `rollbackFromRevision` | integer | 否 | - |

### RollbackWorkflowRequest {#schema-rollbackworkflowrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `reason` | string | 否 | - |
| `version` | integer | 否 | - |

### RollbackWorkflowResponse {#schema-rollbackworkflowresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `revision` | object | 否 | - |
| `rollbackFromRevision` | integer | 否 | - |
| `workflow` | object | 否 | - |

### ToggleWorkflowRequest {#schema-toggleworkflowrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `reason` | string | 否 | - |

### TriggerDefinitionRequest {#schema-triggerdefinitionrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `bizKey` | string | 否 | - |
| `conflictPolicy` | string（`IGNORE_EXISTING` / `RESCHEDULE_IF_PENDING`） | 否 | - |
| `delayMs` | integer | 否 | - |
| `params` | object | 否 | - |
| `scheduledAt` | integer | 否 | - |

### TriggerWorkflowApiRequest {#schema-triggerworkflowapirequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `bizKey` | string | 否 | - |
| `conflictPolicy` | string（`IGNORE_EXISTING` / `RESCHEDULE_IF_PENDING`） | 否 | - |
| `delayMs` | integer | 否 | - |
| `input` | object | 否 | - |
| `scheduledAt` | integer | 否 | - |

### UpdateCalendarRequest {#schema-updatecalendarrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `description` | string | 否 | - |
| `displayName` | string | 否 | - |
| `global` | boolean | 否 | - |
| `rules` | object | 否 | - |
| `rulesJson` | string | 否 | - |
| `version` | integer | 否 | - |
| `zoneId` | string | 否 | - |

### UpdateDefinitionRequest {#schema-updatedefinitionrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `alertCooldownMs` | integer | 否 | - |
| `alertFailureThreshold` | integer | 否 | - |
| `calendarKey` | string | 否 | - |
| `defaultParams` | string | 否 | - |
| `description` | string | 否 | - |
| `displayName` | string | 否 | - |
| `enabled` | boolean | 否 | - |
| `executionMode` | string（`CLUSTER` / `BROADCAST` / `SHARDING`） | 否 | - |
| `failoverMaxRetries` | integer | 否 | - |
| `handlerName` | string | 否 | - |
| `maxConcurrency` | integer | 否 | - |
| `maxQueueSize` | integer | 否 | - |
| `maxRetries` | integer | 否 | - |
| `misfirePolicy` | string（`IGNORE` / `FIRE_ONCE`） | 否 | - |
| `misfireThresholdMs` | integer | 否 | - |
| `overlappingPolicy` | string（`SKIP` / `QUEUE` / `CONCURRENT` / `CANCEL_PREVIOUS`） | 否 | - |
| `paramsSchema` | string | 否 | - |
| `reason` | string | 否 | - |
| `retryBackoffMs` | integer | 否 | - |
| `shardFailFast` | boolean | 否 | - |
| `shardMaxConcurrency` | integer | 否 | - |
| `shardReduceOnPartialFailure` | boolean | 否 | - |
| `timeoutMs` | integer | 否 | - |
| `triggerConfig` | string | 否 | - |
| `triggerType` | string（`CRON` / `FIXED_RATE` / `FIXED_DELAY` / `MANUAL` / `ONE_SHOT`） | 否 | - |
| `version` | integer | 否 | - |
| `workerGroup` | string | 否 | - |

### UpdateWorkflowRequest {#schema-updateworkflowrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `alertCooldownMs` | integer | 否 | - |
| `alertFailureThreshold` | integer | 否 | - |
| `calendarKey` | string | 否 | - |
| `dag` | object | 否 | - |
| `dagJson` | string | 否 | - |
| `defaultInput` | string | 否 | - |
| `description` | string | 否 | - |
| `displayName` | string | 否 | - |
| `enabled` | boolean | 否 | - |
| `failurePolicy` | string（`FAIL_FAST` / `WAIT_ACTIVE`） | 否 | - |
| `maxConcurrency` | integer | 否 | - |
| `maxQueueSize` | integer | 否 | - |
| `misfirePolicy` | string（`IGNORE` / `FIRE_ONCE`） | 否 | - |
| `misfireThresholdMs` | integer | 否 | - |
| `overlappingPolicy` | string（`SKIP` / `QUEUE` / `CONCURRENT` / `CANCEL_PREVIOUS`） | 否 | - |
| `reason` | string | 否 | - |
| `triggerConfig` | string | 否 | - |
| `triggerType` | string（`CRON` / `FIXED_RATE` / `FIXED_DELAY` / `MANUAL` / `ONE_SHOT`） | 否 | - |
| `version` | integer | 否 | - |

### ValidateWorkflowDagRequest {#schema-validateworkflowdagrequest}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `dag` | object | 否 | - |
| `dagJson` | string | 否 | - |

### ValidateWorkflowDagResponse {#schema-validateworkflowdagresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `dag` | object | 否 | - |
| `dagJson` | string | 否 | - |
| `referencedDefinitionKeys` | array&lt;string&gt; | 否 | - |
| `referencedWorkerGroups` | array&lt;string&gt; | 否 | - |
| `topologicalOrder` | array&lt;string&gt; | 否 | - |
| `valid` | boolean | 否 | - |

### WorkerNodeDetailResponse {#schema-workernodedetailresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `activeExecutions` | array&lt;object&gt; | 否 | - |
| `node` | object | 否 | - |
| `recentExecutions` | array&lt;object&gt; | 否 | - |
| `serverTimeMs` | integer | 否 | - |

### WorkerNodeResponse {#schema-workernoderesponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `activeCount` | integer | 否 | - |
| `hostName` | string | 否 | - |
| `ipAddress` | string | 否 | - |
| `lastHeartbeatAt` | integer | 否 | - |
| `maxConcurrency` | integer | 否 | - |
| `nodeId` | string | 否 | - |
| `offlineReason` | string（`GRACEFUL_SHUTDOWN` / `HEARTBEAT_TIMEOUT`） | 否 | - |
| `registeredHandlers` | array&lt;string&gt; | 否 | - |
| `roles` | array&lt;string&gt; | 否 | - |
| `rolesMask` | integer | 否 | - |
| `runtimeMetadata` | string | 否 | - |
| `serverTimeMs` | integer | 否 | - |
| `startedAt` | integer | 否 | - |
| `status` | string（`ONLINE` / `OFFLINE`） | 否 | - |
| `transportMode` | string（`DIRECT_JDBC` / `HTTP_PULL`） | 否 | - |
| `workerGroup` | string | 否 | - |

### WorkflowDefinitionResponse {#schema-workflowdefinitionresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `alertCooldownMs` | integer | 否 | - |
| `alertFailureThreshold` | integer | 否 | - |
| `calendarKey` | string | 否 | - |
| `consecutiveFailures` | integer | 否 | - |
| `createdAt` | integer | 否 | - |
| `dag` | object | 否 | - |
| `dagJson` | string | 否 | - |
| `defaultInput` | string | 否 | - |
| `description` | string | 否 | - |
| `displayName` | string | 否 | - |
| `enabled` | boolean | 否 | - |
| `failurePolicy` | string（`FAIL_FAST` / `WAIT_ACTIVE`） | 否 | - |
| `id` | string | 否 | - |
| `lastAlertAt` | integer | 否 | - |
| `lastFireAt` | integer | 否 | - |
| `maxConcurrency` | integer | 否 | - |
| `maxQueueSize` | integer | 否 | - |
| `misfirePolicy` | string（`IGNORE` / `FIRE_ONCE`） | 否 | - |
| `misfireThresholdMs` | integer | 否 | - |
| `nextFireAt` | integer | 否 | - |
| `overlappingPolicy` | string（`SKIP` / `QUEUE` / `CONCURRENT` / `CANCEL_PREVIOUS`） | 否 | - |
| `referencedWorkerGroups` | array&lt;string&gt; | 否 | - |
| `runningCount` | integer | 否 | - |
| `source` | string（`CODE` / `CONSOLE` / `API`） | 否 | - |
| `suppressedAlertCount` | integer | 否 | - |
| `tenantId` | string | 否 | - |
| `triggerConfig` | string | 否 | - |
| `triggerType` | string（`CRON` / `FIXED_RATE` / `FIXED_DELAY` / `MANUAL` / `ONE_SHOT`） | 否 | - |
| `updatedAt` | integer | 否 | - |
| `updatedBy` | string | 否 | - |
| `version` | integer | 否 | - |
| `workflowKey` | string | 否 | - |

### WorkflowNodeRunResponse {#schema-workflownoderunresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `createdAt` | integer | 否 | - |
| `definitionKey` | string | 否 | - |
| `errorCode` | string | 否 | - |
| `errorMessage` | string | 否 | - |
| `executionId` | string | 否 | - |
| `finishedAt` | integer | 否 | - |
| `id` | string | 否 | - |
| `nodeId` | string | 否 | - |
| `nodeType` | string（`TASK` / `CONDITION` / `DELAY`） | 否 | - |
| `outputJson` | string | 否 | - |
| `resumeAt` | integer | 否 | - |
| `reusedFromExecutionId` | string | 否 | - |
| `runId` | string | 否 | - |
| `startedAt` | integer | 否 | - |
| `status` | string（`PENDING` / `RUNNING` / `WAITING_DELAY` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `SKIPPED`） | 否 | - |
| `tenantId` | string | 否 | - |
| `updatedAt` | integer | 否 | - |
| `version` | integer | 否 | - |
| `workerGroup` | string | 否 | - |

### WorkflowRevisionDetailResponse {#schema-workflowrevisiondetailresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `action` | string（`CREATE` / `UPDATE` / `ENABLE` / `DISABLE` / `ROLLBACK`） | 否 | - |
| `createdAt` | integer | 否 | - |
| `diff` | object | 否 | - |
| `id` | string | 否 | - |
| `operator` | string | 否 | - |
| `reason` | string | 否 | - |
| `revisionNo` | integer | 否 | - |
| `rollbackFromRevision` | integer | 否 | - |
| `snapshot` | object | 否 | - |
| `tenantId` | string | 否 | - |
| `workflowId` | string | 否 | - |
| `workflowKey` | string | 否 | - |

### WorkflowRevisionSummaryResponse {#schema-workflowrevisionsummaryresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `action` | string（`CREATE` / `UPDATE` / `ENABLE` / `DISABLE` / `ROLLBACK`） | 否 | - |
| `createdAt` | integer | 否 | - |
| `diff` | object | 否 | - |
| `id` | string | 否 | - |
| `operator` | string | 否 | - |
| `reason` | string | 否 | - |
| `revisionNo` | integer | 否 | - |
| `rollbackFromRevision` | integer | 否 | - |
| `tenantId` | string | 否 | - |
| `workflowId` | string | 否 | - |
| `workflowKey` | string | 否 | - |

### WorkflowRunDetailResponse {#schema-workflowrundetailresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `dag` | object | 否 | - |
| `nodes` | array&lt;object&gt; | 否 | - |
| `run` | object | 否 | - |

### WorkflowRunResponse {#schema-workflowrunresponse}

| 字段 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `active` | boolean | 否 | - |
| `bizKey` | string | 否 | - |
| `cancelRequested` | boolean | 否 | - |
| `createdAt` | integer | 否 | - |
| `dagSnapshotJson` | string | 否 | - |
| `errorCode` | string | 否 | - |
| `errorMessage` | string | 否 | - |
| `failurePolicy` | string（`FAIL_FAST` / `WAIT_ACTIVE`） | 否 | - |
| `finishedAt` | integer | 否 | - |
| `id` | string | 否 | - |
| `inputJson` | string | 否 | - |
| `referencedWorkerGroups` | array&lt;string&gt; | 否 | - |
| `resultSummary` | string | 否 | - |
| `resumedFromRunId` | string | 否 | - |
| `scheduledAt` | integer | 否 | - |
| `startedAt` | integer | 否 | - |
| `status` | string（`PENDING` / `RUNNING` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `DISCARDED`） | 否 | - |
| `tenantId` | string | 否 | - |
| `triggerSource` | string（`SCHEDULED` / `MANUAL` / `ONE_SHOT` / `RERUN`） | 否 | - |
| `triggeredBy` | string | 否 | - |
| `updatedAt` | integer | 否 | - |
| `version` | integer | 否 | - |
| `workflowId` | string | 否 | - |
| `workflowKey` | string | 否 | - |

## 独立服务端 `ACCESS_TOKEN` 专属端点（5 个） {#server-access-token-endpoints}

> **物理隔离边界（ADR-0014）**：以下 5 个端点物理隔离于独立服务端 `ateng-job-server`（依赖专属单表 `ateng_job_access_token` / `SERVER_AUTH_V001`），仅在 `ATENG_JOB_SERVER_AUTH_MODE=ACCESS_TOKEN` 且 `ateng.job.console.enabled=true` 时挂载，**不纳入上方通用 55 端点 OpenAPI 契约**。嵌入式 `ateng-job-spring-boot-starter` 及独立态其余模式调用均返回 `404`。

- **前置鉴权**：调用方必须使用环境变量引导根令牌（`ATENG_JOB_SERVER_STATIC_TOKEN`）或 `canManageTokens=true` 的全局全权托管令牌；普通托管令牌调用返回 `403 ACCESS_TOKEN_MANAGE_FORBIDDEN`。
- **操作护栏**：禁止对引导根令牌执行改/删/吊销（`403 BOOTSTRAP_ROOT_PROTECTED`）；非根管理员禁止吊销当前会话令牌（`403 SELF_REVOKE_FORBIDDEN`）或锁定自身管理权（`403 SELF_MANAGEMENT_LOCKED`）；`principalId` 创建后不可变（`400 PRINCIPAL_ID_IMMUTABLE`）。

| 方法 | 路径 | 关键参数 / 请求体 | 响应与语义 |
| :--- | :--- | :--- | :--- |
| `GET` | `/access-tokens` | Query：`status`（`ACTIVE`/`EXPIRED`/`REVOKED`）、`keyword`、`page`（默认 `1`）、`size`（默认 `20`） | `200` 分页返回托管令牌列表、引导根令牌元信息及 `currentIsBootstrapRoot` / `currentTokenId`（绝不返回哈希或明文） |
| `GET` | `/access-tokens/{id}` | Path：`id`（UUIDv7） | `200` 返回单条托管令牌元数据与审计字段；不存在返回 `404 NOT_FOUND` |
| `POST` | `/access-tokens` | JSON：`principalId`、`displayName`、`permissions`（6 项权限子集）、`allowedWorkerGroups`、`canManageTokens`、`expiresAt`、`description` | `201` 签发并返回**唯一一次可见**的 `plainTextToken`（`ajk_` 前缀 256-bit 高熵串），库表仅落盘 `token_prefix` 与 `UNIQUE(token_hash)` SHA-256 哈希 |
| `PUT` | `/access-tokens/{id}` | Path：`id`；JSON：`displayName`、`permissions`、`allowedWorkerGroups`、`canManageTokens`、`expiresAt`、`description` | `200` 在线调整元数据与权限/有效期（不改变 `principalId` 与密钥值）；已吊销令牌返回 `409 ACCESS_TOKEN_REVOKED` |
| `POST` | `/access-tokens/{id}/revoke` | Path：`id` | `200` 永久吊销托管令牌（多副本 0 秒全局生效，保留 `revokedAt` / `revokedBy` 审计留痕） |

```bash
# 签发限定 demo 工作组的只读体验令牌（引导根令牌或令牌管理员调用）
curl -X POST \
  -H "Authorization: Bearer YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \
  -H "Content-Type: application/json" \
  -d '{"principalId":"demo-viewer","displayName":"公网只读体验凭据","permissions":["ateng-job:read","ateng-job:log:read"],"allowedWorkerGroups":["demo"],"canManageTokens":false}' \
  "http://localhost:8080/ateng-job/api/v1/access-tokens"
```

完整五态轻鉴权部署步骤与 `SERVER_AUTH_V001` 导出命令见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)，10 项专属 RFC 9457 错误码见 [错误码与 FAQ](../reference/error-codes-and-faq.md)。
