# 广播执行、排除日历、审计回滚与零代码 `HttpJob`

> **场景痛点**：进入生产深度运维阶段后，团队很快会遇到四类高频刚需——如何让全部在线实例同时刷新本地缓存？如何让账务定时任务自动跳过法定节假日与发布维护窗口？有人误改了线上 Cron 表达式如何查看 Diff 并一键回滚？以及如何免写 Java 代码、安全无 SSRF 风险地定时回调内部微服务接口并断言返回 JSON？本页一站式覆盖 M2 交付的四大高阶治理能力。

---

## 1. `BROADCAST` 广播执行模式（父子轻聚合）

### 场景痛点
普通 `CLUSTER` 模式下，每次触发仅由工作组内某一台节点抢占执行；当需要**全集群每个在线节点同步刷新本地内存缓存、重加载规则引擎或巡检本机磁盘**时，需要定向广播至全部在线 `WorkerNode` 并聚合观测各节点执行成败。

### 最小代码与运行机制

```java
import io.github.atengk.job.core.annotation.AtengJob;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobResult;
import org.springframework.stereotype.Component;

@Component
public class LocalCacheBroadcastJob {

    @AtengJob(
        name = "orders-cache-broadcast",
        displayName = "订单节点本地缓存全量刷新",
        workerGroup = "orders",
        executionMode = ExecutionMode.BROADCAST,
        cron = "0 0/30 * * * *",
        zoneId = "Asia/Shanghai"
    )
    public JobResult refreshLocalCache(JobContext ctx) {
        ctx.logInfo("已刷新本节点本地商品价格缓存: nodeId=" + ctx.nodeId());
        return JobResult.ok("refreshed@" + ctx.nodeId());
    }
}
```

**核心状态机与防漂移保障**：
1. 触发时生成 1 条 `BROADCAST_PARENT` 父汇总实例驻留热表（天然复用 `OverlappingPolicy` 并发防重叠与三阶防风暴聚合告警），并按当前在线且声明了该处理器的 `WorkerNode` 快照扇出 N 条携带 `target_node_id` 的 `BROADCAST_CHILD` 子执行；
2. 每个节点仅认领 `target_node_id = 自身 nodeId` 的子执行；若某目标节点中途宕机下线，租约巡检自动将其子执行标记为 `FAILED`（错误码 `TARGET_NODE_OFFLINE`）而不跨节点漂移，确保父汇总不会永久悬挂；
3. 支持在控制台或通过 `JobClient.rerunExecution(childId)` 对失败的单个子节点发起**单节点定向重跑**（目标节点离线时精确返回 `409 TARGET_NODE_OFFLINE`）。

### 预期落库与聚合响应

父执行（`GET /ateng-job/api/v1/executions/{parentId}`）返回收敛终态与汇总摘要，子执行进度与单节点明细通过 `GET /ateng-job/api/v1/executions/{parentId}/children` 查询：

```json
{
  "id": "01a2c456-dc4d-7281-be1e-00a5fc8374ee",
  "definitionKey": "orders-cache-broadcast",
  "executionKind": "BROADCAST_PARENT",
  "status": "SUCCEEDED",
  "resultSummary": "total=2, succeeded=2, failed=0, cancelled=0"
}
```

---

## 2. `ExclusionCalendar` 业务排除日历

### 场景痛点
Cron 表达式无法表达中国法定节假日、临时调休或每周例行发布维护窗口，以往只能在业务代码里硬编码 `if (isHoliday()) return;` 导致大量“假成功”执行记录污染统计大盘。

### 最小 API / 控制台配置（4 类结构化 JSON 规则）

通过控制台「排除日历」页面或 `POST /ateng-job/api/v1/calendars` 创建日历（支持多租户 `TenantScope` 及 `tenantId = "global"` 跨租户只读共享复用）：

```bash
curl -fsS -X POST "http://127.0.0.1:8080/ateng-job/api/v1/calendars" \
  -H "Authorization: Bearer YOUR_CONSOLE_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "calendarKey": "cn-trading-holidays",
    "displayName": "2026 法定节假日与周二发布窗",
    "zoneId": "Asia/Shanghai",
    "rulesJson": "{\"excludedDates\":[\"2026-10-01\",\"2026-10-02\"],\"excludedRanges\":[{\"start\":\"2026-02-16T00:00:00\",\"end\":\"2026-02-23T00:00:00\"}],\"excludedDaysOfWeek\":[\"SATURDAY\",\"SUNDAY\"],\"excludedDailyWindows\":[{\"start\":\"02:00\",\"end\":\"02:30\"}]}"
  }'
```

随后在 `JobDefinition` 上绑定 `calendarKey = "cn-trading-holidays"`：
- **Cron 预演联动**：`POST /ateng-job/api/v1/cron/preview` 传入 `calendarKey` 自动跳过被排除窗口并给出真实未来 5 次触发时刻；
- **引用删除保护**：凡仍被任一 `JobDefinition` 引用的日历，删除请求将被硬拦截并返回 RFC 9457 `409 CALENDAR_IN_USE`（附引用计数明细）；
- **安全步进上限**：若规则极端密集导致连续搜索达到安全步进上限仍找不到可执行时刻，调度器自动记录告警并保护线程不死循环。

### 预期响应形态

```json
{
  "calendarKey": "cn-trading-holidays",
  "tenantId": "default",
  "zoneId": "Asia/Shanghai",
  "version": 1,
  "referencingDefinitionCount": 3
}
```

---

## 3. `DefinitionRevision` 配置变更审计与一键追加式回滚

### 场景痛点
运维或业务同学通过控制台或 API 调整了线上定时任务 Cron、超时时长或默认参数后出现异常，急需追查「谁在什么时候改了哪几个字段」并一键回退到上一个稳定版本，同时绝不能擦除历史审计轨迹。

### 最小代码与 REST 操作

每次通过控制台或 `JobClient` 对 `JobDefinition` 执行 `CREATE`、`UPDATE`、`ENABLE`、`DISABLE`、`ROLLBACK` 变更，都会在同一数据库事务内原子追加一条不可变的 `DefinitionRevision` 快照至 `ateng_job_definition_revision` 表（旧版本受 `ateng.job.retention.definition-revision-max-count` 默认保留最新 `100` 条）：

```java
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;

// 1. 分页查询配置变更历史（倒序）
PageResult<DefinitionRevision> revisions = jobClient.queryDefinitionRevisions("daily-settlement", 1, 20);

// 2. 基于乐观锁 expectedVersion 一键追加式回滚至修订号 #3
RollbackDefinitionResult result = jobClient.rollbackDefinition(
        RollbackJobDefinitionRequest.builder("daily-settlement", 3L)
                .expectedVersion(currentDef.version())
                .updatedBy("ops-alice")
                .reason("恢复至大促前超时与重试配置")
                .build());
```

### 预期回滚结果与安全约束

- 回滚不会删除或修改修订 `#4..#N`，而是在版本链末尾**追加**一条 `action = "ROLLBACK"`、`rollbackFromRevision = 3` 的新审计记录；
- 若期间已有他人并发修改该定义，`expectedVersion` 校验直接返回 `409 VERSION_CONFLICT` 阻止盲目覆盖；
- 若回滚后的定义处于启用态，自动叠加当前绑定 `ExclusionCalendar` 重算 `next_fire_at`；
- 权限复用既有最小权限模型：查询历史需 `ateng-job:read`，执行回滚需 `ateng-job:definition:write`，无需任何新增权限表。

---

## 4. 零代码 `HttpJob`（`ateng.http`）与防 SSRF 纵深护栏

### 场景痛点
大量轻量运维或跨语言回调任务（触发内部 Python/Go 微服务报表接口、定时健康检查、Webhook 触发器）并不值得单独写一个 Java `JobHandler`；但若直接放开任意 URL 请求，极易被滥用为 SSRF 跳板探测云元数据 `169.254.169.254` 或内网敏感端口，且认证头明文落库存在凭据泄漏风险。

### 步骤 A：按需启用与独立出口工作组隔离

`HttpJob` 遵循最小权限原则**默认关闭**。生产建议在独立出口节点（如 `worker-group: http-egress`）上启用并配置最小化白名单：

```yaml
ateng:
  job:
    http-job:
      enabled: true
      worker-group: http-egress
      connect-timeout: 5s
      read-timeout: 30s
      max-redirects: 5
      max-response-body-bytes: 1048576
      log-body-preview-chars: 512
      ssrf:
        # 仅放行受信任的内网业务回调主机或 CIDR，切勿随意放行 0.0.0.0/0
        allow-hosts: worker-orders,report-svc.internal
        allow-cidrs: 10.20.0.0/16
        # 云元数据地址（169.254.169.254 / fd00:ec2::254 等）始终硬拦截
        block-cloud-metadata: true
```

### 步骤 B：配置受管 HTTP 任务与确定性 JSONPath 断言

创建 `handlerName = "ateng.http"` 的 `JobDefinition`（支持 `${ENV_VAR}` 运行期环境变量占位符替换，绝不明文落库密钥）：

```json
{
  "url": "http://worker-orders:18201/demo/callback",
  "method": "POST",
  "headers": {
    "Authorization": "Bearer ${ORDER_CALLBACK_TOKEN}",
    "X-Demo-Source": "ateng-http-job"
  },
  "body": "{\"job\":\"demo-http-callback\"}",
  "expectedStatusMin": 200,
  "expectedStatusMax": 299,
  "assertions": [
    { "path": "$.code", "operator": "==", "expected": 0 },
    { "path": "$.status", "operator": "==", "expected": "ok" }
  ]
}
```

### 四层防 SSRF 与脱敏安全护栏

1. **禁止高危网段与云元数据**：默认拦截环回（`127.0.0.0/8`、`::1`）、私网（`10/8`、`172.16/12`、`192.168/16`、`fc00::/7`）、链路本地与云厂商元数据 IP，仅明确命中 `allow-hosts` / `allow-cidrs` 才放行，且 `block-cloud-metadata: true` 优先级高于白名单；
2. **防 3xx 重定向绕过与 DNS Rebinding**：关闭底层自动重定向改为受控手动跟随，每一跳均重新解析目标主机全部 IP 并校验合规性，连接期固定绑定已校验 IP 防止 TOCTOU DNS Rebinding；
3. **敏感请求头与 URL 凭据脱敏**：`Authorization`、`Cookie`、`X-Api-Key`、`Token` 等敏感请求头在执行日志与错误摘要中统一掩码为 `***`，`${ENV_VAR}` 在定义表与修订快照中始终保留占位符形态；
4. **纯自研零依赖确定性 JSONPath 断言**：支持 `$.field`、嵌套路径与数组下标，支持 `==`、`!=`、`>`、`>=`、`<`、`<=`、`contains`、`exists`，零第三方脚本引擎与零代码注入面。

### 预期执行日志与终态摘要

```text
INFO  HttpJob 开始执行: method=POST, url=http://worker-orders:18201/demo/callback, headers={Authorization=***, X-Demo-Source=ateng-http-job}
INFO  HttpJob 收到响应: status=200, durationMs=38, bodyBytes=69
INFO  HttpJob JSONPath 断言通过: path=$.code, op===, expected=0, actual=0
INFO  HttpJob JSONPath 断言通过: path=$.status, op===, expected="ok", actual="ok"
INFO  任务执行成功: summary=HTTP 200 (38ms, 2 项断言通过)
```

---

## 下一步

- 了解 M1 存量数据库平滑升级至 `V002` 的完整操作 → [M1（V001）升级至 M2（V002）指南](../migration/v001-to-v002.md)
- 查看控制台中的广播进度、日历管理、历史 Diff 与 `HttpJob` 可视化表单 → [可视化控制台使用指南](./console-guide.md)
