# RFC 9457 错误码速查与 FAQ

> **场景痛点**：控制面 API 返回非 2xx 错误、免登 `iframe` 握手超时、反向代理下 SSE 日志流卡顿或重启后在线修改貌似“没生效”时，需要一眼定位根因与标准解药。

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
| `400` | `INVALID_ARGUMENT` | 参数格式非法、Cron 表达式错误或时间窗越界 | 检查请求参数与时区名称（如 `Asia/Shanghai`） |
| `400` | `INVALID_JSON` | 请求体 JSON 语法错误 | 检查 `Content-Type: application/json` 与载荷结构 |
| `400` | `VALIDATION_FAILED` | Jakarta Bean Validation 校验失败 | 根据 `detail` 提示修正字段取值 |
| `400` | `VERSION_REQUIRED` | `PUT /definitions/{key}` 缺失乐观锁 `version` | 先 `GET` 最新定义携带当前 `version` 提交 |
| `400` | `INVALID_LAST_EVENT_ID` | SSE 请求头 `Last-Event-ID` 不是 `<attempt>:<seq>` 格式 | 确保格式形如 `1:42`，首连可省略或传 `1:0` |
| `401` | `UNAUTHORIZED` | 未携带或令牌无效/已过期 | 确认 `Authorization: Bearer` 或宿主 `AUTH_REFRESH_REQUEST` 续期 |
| `403` | `PERMISSION_DENIED` | 缺少目标操作所需的 6 项语义权限原子之一 | 检查响应扩展字段 `requiredPermission` 并核对宿主角色映射 |
| `403` | `WORKER_GROUP_FORBIDDEN` | 越权访问不在 `allowedWorkerGroups` 范围内的任务/执行 | 为主体补充对应 `ateng-job:group:<name>` 授权 |
| `404` | `NOT_FOUND` | 定义、执行实例不存在或属于其他租户域 | 核对 `X-Tenant-Id` 与目标标识 |
| `409` | `EXECUTION_ALREADY_RUNNING` | 对 `RUNNING` 状态活跃 `bizKey` 发起 `RESCHEDULE_IF_PENDING` | 改为先取消或换用 `IGNORE_EXISTING` 策略 |
| `409` | `CONFLICT` | 乐观锁版本冲突或删除仍含活跃执行的定义 | 重新拉取最新 `version` 重试，或先等待/取消活跃执行 |
| `405` | `METHOD_NOT_ALLOWED` | HTTP 方法与端点不匹配 | 对照 [OpenAPI 3.1.0 契约](../api/index.md) 修正方法 |
| `415` | `UNSUPPORTED_MEDIA_TYPE` | 请求体 `Content-Type` 不受支持 | 使用 `application/json` |
| `503` | `STREAM_TIMEOUT` | SSE 异步日志流在响应提交前发生超时 | 检查网关/服务端 `sse-stream-timeout` 配置 |

## 高频踩坑 FAQ

### 1. 免登 `iframe` 提示被浏览器拒绝嵌入或一直“等待宿主 INIT 握手超时（5s）”？

- **Spring Security 默认输出 `X-Frame-Options: DENY`**：请在宿主 `SecurityFilterChain` 中显式禁用：
  ```java
  http.headers(h -> h.frameOptions(f -> f.disable()));
  ```
- **检查 `frame-ancestors` 白名单**：`ateng.job.console.frame-ancestors` 必须精确匹配宿主的 `(scheme, host, port)`，严禁填写 `*` 或导致 `"null"` 起源的 `sandbox` 属性；
- **检查 SDK 调用**：确认宿主已引入 `/ateng-job/embed-sdk.js` 并调用 `window.AtengJobEmbed.mount(...)`。

### 2. Nginx 代理下 SSE 实时日志迟迟不输出或每分钟断连？

确保 Nginx 为 `/ateng-job/api/v1/` 显式关闭代理缓冲并调高读超时（仓库 [deploy/docker/nginx.cluster.conf](https://github.com/atengk/ateng-job/blob/main/deploy/docker/nginx.cluster.conf) 已内置正确样板）：

```nginx
proxy_http_version 1.1;
proxy_set_header Connection "";
proxy_buffering off;
proxy_cache off;
proxy_read_timeout 3600s;
```

### 3. 为什么改了 `@AtengJob(cron = "...")` 重启后，控制台里还是旧的 Cron？

这是符合预期的 **DB-Wins（数据库为运行态真源）** 设计：首次发现会自动建档入库，此后重启**不会**覆盖运维在线修改过的计划或启停状态。如需更新已存在任务计划，请在控制台编辑保存或通过 `PUT /definitions/{key}` 携带最新 `version` 更新。

### 4. `@AtengJob` 注解打在带 `@Transactional` / AOP 代理的 Bean 上没被扫描到？

若项目强制使用 JDK 动态代理（`spring.aop.proxy-target-class=false`），请确保将 `@AtengJob` 声明在接口方法上，或启用 CGLIB 代理（Spring Boot 默认 `true`）。

### 5. PostgreSQL 开启 `postgres-listen-enabled: true` 后经过 PgBouncer 会丢任务吗？

不会。PostgreSQL 原生 `LISTEN/NOTIFY` 需要直连会话或 Session Pooling；处于 PgBouncer Transaction Pooling（事务池）下时，`PostgresListenWakeupNotifier` 会自动降级回自适应退避轮询（`200ms → 2s`），任务触发零丢失。

### 6. 默认 `./mvnw verify` 为什么访问 `/ateng-job/` 返回 404？

为了保证纯 Java 后端开发与单测**零 Node/pnpm 依赖**，Maven 默认跳过前端编译。打包内置控制台静态 SPA 时，请显式激活 `-Pbuild-ui`：

```bash
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server -am package -DskipTests
```
