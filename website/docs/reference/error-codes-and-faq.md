# RFC 9457 错误码速查与 FAQ

> **场景痛点**：控制面 API 返回非 2xx 错误、未知数据库启动报错、独立控制台弹出令牌解锁页、免登 `iframe` 握手超时、反向代理下 SSE 日志流卡顿或重启后在线修改貌似“没生效”时，需要一眼定位根因与标准解药。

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
| `400` | `INVALID_TIME_RANGE` | 查询起止时间倒挂或大盘时间窗超过 31 天 | 确保 `from <= to` 且指标查询区间 `<= 31d` |
| `400` | `VALIDATION_FAILED` | Jakarta Bean Validation 校验失败 | 根据 `detail` 提示修正字段取值 |
| `400` | `VERSION_REQUIRED` | `PUT /definitions/{key}` 缺失乐观锁 `version` | 先 `GET` 最新定义携带当前 `version` 提交 |
| `400` | `INVALID_LAST_EVENT_ID` | SSE 请求头 `Last-Event-ID` 不是 `<attempt>:<seq>` 格式 | 确保格式形如 `1:42`，首连可省略或传 `1:0` |
| `401` | `UNAUTHORIZED` | 未携带令牌、令牌无效/过期或 `TRUSTED_HEADER` 共享密钥不匹配 | 确认 `Authorization: Bearer`、独立解锁令牌或网关 `X-Ateng-Job-Proxy-Secret` |
| `403` | `PERMISSION_DENIED` | 缺少目标操作所需的 6 项语义权限原子之一 | 检查响应扩展字段 `requiredPermission` 并核对宿主角色映射 |
| `403` | `WORKER_GROUP_FORBIDDEN` | 越权访问不在 `allowedWorkerGroups` 范围内的任务/执行 | 为主体补充对应 `ateng-job:group:<name>` 或网关工作组头授权 |
| `404` | `NOT_FOUND` | 定义、执行实例不存在或属于其他租户域 | 核对 `X-Tenant-Id` 与目标标识 |
| `405` | `METHOD_NOT_ALLOWED` | HTTP 方法与端点不匹配 | 对照 [OpenAPI 3.1.0 契约](../api/index.md) 修正方法 |
| `409` | `DEFINITION_ALREADY_EXISTS` | 新建的 `(tenantId, definitionKey)` 已存在 | 改用 `PUT /definitions/{key}` 或 Java `saveOrUpdateDefinition` |
| `409` | `VERSION_CONFLICT` | 更新 `JobDefinition` 时传入的乐观锁 `version` 已过期 | 重新拉取最新定义获取最新 `version` 后重试 |
| `409` | `ACTIVE_EXECUTIONS_EXIST` | 尝试删除仍存在活跃 `PENDING`/`RUNNING` 执行的定义 | 先取消或等待活跃执行进入终态后再删除 |
| `409` | `EXECUTION_ALREADY_RUNNING` | 对 `RUNNING` 状态活跃 `bizKey` 发起 `RESCHEDULE_IF_PENDING` | 改为先取消或换用 `IGNORE_EXISTING` 策略 |
| `409` | `BIZ_KEY_CONFLICT` | 重跑或触发指定的 `bizKey` 与既有活跃实例冲突 | 更换新 `bizKey` 或先取消既有活跃执行 |
| `409` | `CONFLICT` | 其他领域状态冲突 | 根据响应 `detail` 排查当前实体状态 |
| `415` | `UNSUPPORTED_MEDIA_TYPE` | 请求体 `Content-Type` 不受支持 | 使用 `application/json` |
| `500` | `INTERNAL_ERROR` | 服务器发生未预期内部异常 | 查看服务端日志堆栈并核对数据库连接与配置 |
| `501` | `NOT_IMPLEMENTED` | 当前引擎或客户端未启用对应可选能力（如实时日志尾随） | 检查 `JobClient` / `JobLogStore` 装配配置 |
| `503` | `SSE_CAPACITY_EXCEEDED` | 单节点活跃 SSE 实时日志流数达到 `sse-max-active-streams` 上限 | 关闭多余日志标签页，或按容量评估调高 `ateng.job.console.sse-max-active-streams` |
| `503` | `STREAM_TIMEOUT` | SSE 异步日志流在响应提交前发生超时 | 检查网关/服务端 `sse-stream-timeout` 配置 |

## 高频踩坑 FAQ

### 1. 启动时报“未能识别目标数据库方言”怎么办？

在默认的 `ateng.job.storage.dialect: auto` 模式下，为防止将未知数据库误判为不兼容方言造成运行时 SQL 报错，引擎会**快速失败**并输出探测到的 JDBC 产品名与 URL。请按三步选择：
1. 若为协议兼容库（如 OceanBase MySQL/Oracle、TiDB、PolarDB、GaussDB、CockroachDB），直接将 `ateng.job.storage.dialect` 显式设为 `mysql` / `postgresql` / `oracle`；
2. 若为其他标准 ANSI SQL 数据库，显式设为 `ansi` 并使用 `bash scripts/export-ddl.sh --dialect ansi` 导出校验建表 SQL；
3. 若存在专有语法差异，继承 `AbstractAnsiSqlDialect` 并通过 `@Bean SqlDialect` 或 `SqlDialectProvider` SPI 扩展（详见 [多库方言、扩展与 DBA 运维](../guide/databases-and-dba.md)）。

### 2. 独立部署开启 `STATIC_TOKEN` 后，浏览器打开控制台出现令牌解锁页是正常的吗？

完全正常。这是独立部署（非 `?embed=1` 嵌入模式）下的专用安全解锁体验：
- 控制台绝不把 Bearer 令牌存入 `localStorage` 或 URL 参数；
- 输入令牌解锁后默认仅驻留页面内存闭包，若希望刷新当前标签页不重复输入可勾选「仅在当前标签页记住（使用 `sessionStorage`）」；
- 若希望对接企业 SSO 实现浏览器完全免登，请切换为 `TRUSTED_HEADER` 模式并前置 Nginx / OAuth2 Proxy（详见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)）。

### 3. 为什么 AtengJob 没有 `Namespace` 概念？多环境和多应用怎么隔离？

AtengJob 有意避免把环境、租户和应用分组塞进同一个 `Namespace` 字段：
- **开发/测试/生产环境**：强隔离在**不同物理数据库或独立 Schema**；
- **多租户归属**：使用 **`TenantScope`**（默认 `default`，多租户按租户 ID，平台共用 `global`）；
- **不同微服务/业务线**：使用 **`WorkerGroup`**（并可直接叠加 `allowedWorkerGroups` 做数据域权限裁剪）。

详见 [核心概念与架构原理](../guide/concepts.md) 中的竞品概念对照表与 [ADR-0009](https://github.com/atengk/ateng-job/blob/main/docs/adr/0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md)。

### 4. 免登 `iframe` 提示被浏览器拒绝嵌入或一直“等待宿主 INIT 握手超时（5s）”？

- **Spring Security 默认输出 `X-Frame-Options: DENY`**：请在宿主 `SecurityFilterChain` 中显式禁用：
  ```java
  http.headers(h -> h.frameOptions(f -> f.disable()));
  ```
- **检查 `frame-ancestors` 白名单**：`ateng.job.console.frame-ancestors` 必须精确匹配宿主的 `(scheme, host, port)`，严禁填写 `*` 或导致 `"null"` 起源的 `sandbox` 属性；
- **检查 SDK 调用**：确认宿主已引入 `/ateng-job/embed-sdk.js` 并调用 `window.AtengJobEmbed.mount(...)`。

### 5. Nginx 代理下 SSE 实时日志迟迟不输出或每分钟断连？

确保 Nginx 为 `/ateng-job/api/v1/` 显式关闭代理缓冲并调高读超时（仓库 [deploy/docker/nginx.cluster.conf](https://github.com/atengk/ateng-job/blob/main/deploy/docker/nginx.cluster.conf) 已内置正确样板）：

```nginx
proxy_http_version 1.1;
proxy_set_header Connection "";
proxy_buffering off;
proxy_cache off;
proxy_read_timeout 3600s;
```

### 6. 为什么改了 `@AtengJob(cron = "...")` 重启后，控制台里还是旧的 Cron？

这是符合预期的 **DB-Wins（数据库为运行态真源）** 设计：首次发现会自动建档入库，此后重启**不会**覆盖运维在线修改过的计划或启停状态。如需更新已存在任务计划，请在控制台编辑保存、通过 `PUT /definitions/{key}` 或 Java `jobClient.updateDefinition(...)` 携带最新 `version` 更新。

### 7. `@AtengJob` 注解打在带 `@Transactional` / AOP 代理的 Bean 上没被扫描到？

若项目强制使用 JDK 动态代理（`spring.aop.proxy-target-class=false`），请确保将 `@AtengJob` 声明在接口方法上，或启用 CGLIB 代理（Spring Boot 默认 `true`）。

### 8. PostgreSQL 开启 `postgres-listen-enabled: true` 后经过 PgBouncer 会丢任务吗？

不会。PostgreSQL 原生 `LISTEN/NOTIFY` 需要直连会话或 Session Pooling；处于 PgBouncer Transaction Pooling（事务池）下时，`PostgresListenWakeupNotifier` 会自动降级回自适应退避轮询（`200ms → 2s`），任务触发零丢失。

### 9. 默认 `./mvnw verify` 为什么访问 `/ateng-job/` 返回 404？

为了保证纯 Java 后端开发与单测**零 Node/pnpm 依赖**，Maven 默认跳过前端编译。打包内置控制台静态 SPA 时，请显式激活 `-Pbuild-ui`：

```bash
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server -am package -DskipTests
```
