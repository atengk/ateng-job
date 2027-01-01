# 广播执行、排除日历、审计回滚与零代码 `HttpJob`

> **场景痛点**：进入生产深度运维阶段后，团队很快会遇到四类高频刚需——如何让全部在线实例同时刷新本地缓存？如何让账务定时任务自动跳过法定节假日与发布维护窗口？有人误改了线上 Cron 表达式如何查看字段 Diff 并一键回滚？以及如何免写 Java 代码、安全无 SSRF 风险地定时回调内部微服务接口并断言返回 JSON？本页作为 M2 四大高阶治理能力的唯一详述文档，一站式覆盖架构契约、最小代码、控制台实景与落库形态。

<DocDiagram
  src="/images/diagrams/m2-governance-architecture.svg"
  alt="AtengJob M2 高阶治理全景架构图"
  caption="图：M2 四大高阶治理引擎（BROADCAST 父子轻聚合、ExclusionCalendar 排除日历、DefinitionRevision 追加审计回滚、零代码 HttpJob 防 SSRF）与数据契约全景"
/>

---

## 1. `BROADCAST` 广播执行模式（父子轻聚合）

### 场景痛点
普通 `CLUSTER` 模式下，每次触发仅由工作组内某一台节点抢占执行；当需要**全集群每个在线节点同步刷新本地内存缓存、重加载规则引擎或巡检本机磁盘**时，若简单平铺为 N 条互不关联的任务，会导致控制台刷屏、看不到整体进度，且多节点同故障会引爆告警风暴。`BROADCAST` 模式通过父子轻聚合实现全节点定向广播、单节点防漂移与聚合告警。

### 最小代码与运行机制

1. **通过 `@AtengJob` 声明首次建档即为广播模式**（或通过 `JobClient` / 控制面 `POST/PUT /definitions` 指定 `executionMode = BROADCAST`）：

```java
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.springframework.stereotype.Component;

@Component
public class LocalCacheBroadcastJob {

    @AtengJob(
        name = "orders-cache-broadcast",
        displayName = "订单节点本地缓存全量刷新",
        workerGroup = "orders",
        executionMode = ExecutionMode.BROADCAST,
        cron = "0 0/30 * * * *",
        zoneId = "Asia/Shanghai",
        description = "每 30 分钟向全部在线 orders 节点广播刷新本地商品价格缓存"
    )
    public JobResult refreshLocalCache(JobContext ctx) {
        ctx.log().info("开始刷新当前节点本地商品价格缓存: executionId={}", ctx.executionId());
        return JobResult.ok("refreshed");
    }
}
```

2. **通过 `JobClient` 触发广播、查询父子明细与父/子重跑**：

```java
// 手动触发一次全节点广播，返回父汇总 JobExecution（executionKind = BROADCAST_PARENT）
JobExecution parent = jobClient.triggerDefinition("orders-cache-broadcast");

// 查询该轮广播下全部定向子执行（executionKind = BROADCAST_CHILD）
List<JobExecution> children = jobClient.findChildExecutions(parent.id());

// 重跑父实例：按当前最新在线节点快照重新扇出；
// 单独重跑子实例：沿用原 targetNodeId（节点离线时抛 409 TARGET_NODE_OFFLINE）
JobExecution rerunParent = jobClient.rerunExecution(parent.id());
```

### 预期落库、聚合响应与四项硬边界

通过 `GET /ateng-job/api/v1/executions/{parentId}/children` 可直接拉取聚合进度与各目标节点明细：

```json
{
  "parentExecutionId": "019b7f99-0001-7000-8000-000000000101",
  "parentStatus": "FAILED",
  "parentExecutionKind": "BROADCAST_PARENT",
  "total": 4,
  "pending": 0,
  "running": 0,
  "succeeded": 3,
  "failed": 1,
  "cancelled": 0,
  "discarded": 0,
  "items": [
    {
      "id": "019b7f99-0001-7000-8000-000000000111",
      "executionKind": "BROADCAST_CHILD",
      "targetNodeId": "order-svc-pod-1",
      "parentExecutionId": "019b7f99-0001-7000-8000-000000000101",
      "status": "SUCCEEDED",
      "resultSummary": "refreshed 14,820 SKU prices @ order-svc-pod-1 (670ms)"
    }
  ]
}
```

**父子轻聚合落库与四项极端边界保障**：
- **父子槽位记账与延迟排队**：触发瞬间生成 1 条 `BROADCAST_PARENT` 父汇总驻留 `ateng_job_execution_active`（保持 `lease_owner = NULL`、`lease_until = NULL`，不被 `WorkerNode` 认领也不被租约巡检误回收）；若为延迟触发或定义级槽位已被前序占满（`QUEUE` / `CANCEL_PREVIOUS` / `CONCURRENT` 满额），父实例先以 `PENDING` 驻留热表（支持 `RESCHEDULE_IF_PENDING` 改期），待到期且获槽后按最新在线节点快照原子扇出 N 条 `BROADCAST_CHILD` 子执行（填写 `target_node_id`、`parent_execution_id`、`root_execution_id`）；`ateng_job_definition.running_count` **仅对父实例增减（1 轮广播占 1 槽位）**；
- **0 在线节点直败不悬挂**：触发瞬间无在线可执行节点时，父执行直接落盘终态 `FAILED`（`errorCode = NO_ONLINE_WORKERS`）并纳入定义级防风暴告警，`FIXED_DELAY` 自动回填下次触发时刻不停摆；
- **子执行严禁跨节点漂移**：每个节点仅认领 `target_node_id = 自身 nodeId` 的子执行；若目标节点变为 `OFFLINE`，滞留 `PENDING` 或租约过期的子执行绝不被其他节点认领，巡检自动收口为 `FAILED`（`errorCode = TARGET_NODE_OFFLINE`）并驱动父汇总原子收敛（全成功 → `SUCCEEDED`，任一失败 → `FAILED`，全取消 → `CANCELLED`）；
- **按父汇总聚合告警与级联取消**：子执行终态绝不单独触发 `ALERT_TRIGGERED`，仅在父实例收口时按三阶防风暴规则评估一次；取消活跃父实例原子级联取消全部活跃子实例；对失败子节点可发起单节点定向重跑（目标节点离线时返回 RFC 9457 `409 TARGET_NODE_OFFLINE`）。

<DocShot
  src="/images/screenshots/execution-broadcast-children.png"
  alt="广播子执行明细与离线节点定向重跑界面"
  caption="图：BROADCAST_PARENT 详情抽屉中的广播子执行进度条（成功 3 / 失败 1）、TARGET_NODE_OFFLINE 告警与单节点「定向重跑」入口"
/>

---

## 2. `ExclusionCalendar` 业务排除日历

### 场景痛点
Cron 表达式无法表达中国法定节假日、临时调休或跨午夜发布维护窗口；以往在业务代码里硬编码 `if (isHoliday()) return;` 会产生大量“假成功”执行记录污染大盘，临时停用又常忘记恢复。通过 `ExclusionCalendar`，可将 4 类结构化排除规则与 `JobDefinition` 解耦复用，并支持平台级 `global` 公共节假日日历与租户专属覆盖。

### 最小代码与 REST 配置（4 类结构化规则）

1. **通过 `JobClient` 创建平台级 `global` 日历并绑定至周期定义**：

```java
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.ExclusionCalendarRules;

import java.time.ZoneId;
import java.util.List;

// 1. 创建平台级 global 公共日历（覆盖 4 类可组合规则：固定日期、精确区间、星期、跨午夜每日时段）
jobClient.createCalendar(
        CreateExclusionCalendarRequest.builder("cn-statutory-holidays-2026")
                .global()
                .displayName("2026 中国法定节假日与深夜封窗")
                .zoneId("Asia/Shanghai")
                .rules(new ExclusionCalendarRules(
                        List.of("2026-05-01", "2026-10-01", "2026-10-02", "2027-01-01"),
                        List.of(new ExclusionCalendarRules.DateTimeRange(
                                "2026-02-16T00:00:00", "2026-02-23T00:00:00")),
                        List.of("SATURDAY", "SUNDAY"),
                        List.of(new ExclusionCalendarRules.DailyTimeWindow("22:00:00", "06:00:00"))
                ))
                .build()
);

// 2. 创建周期定义并绑定 calendarKey（CRON / FIXED_RATE / FIXED_DELAY 均自动生效）
jobClient.createDefinition(
        CreateJobDefinitionRequest.builder("billing-daily-settlement", "billing-daily-settlement")
                .workerGroup("billing")
                .cron("0 0 9 * * MON-FRI", ZoneId.of("Asia/Shanghai"))
                .calendarKey("cn-statutory-holidays-2026")
                .build()
);
```

2. **通过控制面 REST API 创建日历、预演排除后的触发时刻与导入导出年度节假日**：

```bash
# 创建租户日历
curl -fsS -X POST "http://127.0.0.1:8080/ateng-job/api/v1/calendars" \
  -H "Authorization: Bearer YOUR_CONSOLE_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{
    "calendarKey": "billing-month-end-window",
    "displayName": "财务月末结账静默日历",
    "zoneId": "Asia/Shanghai",
    "rulesJson": "{\"excludedDates\":[\"2026-12-31\",\"2027-01-01\"],\"excludedRanges\":[{\"start\":\"2026-12-30T22:00:00\",\"end\":\"2026-12-31T06:00:00\"}],\"excludedDaysOfWeek\":[\"SATURDAY\",\"SUNDAY\"],\"excludedDailyWindows\":[{\"start\":\"22:00:00\",\"end\":\"06:00:00\"}]}"
  }'

# 预演绑定排除日历后的未来 5 次合法触发时刻（自动跳过元旦与周末）
curl -fsS -X POST "http://127.0.0.1:8080/ateng-job/api/v1/cron/preview" \
  -H "Authorization: Bearer YOUR_CONSOLE_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{"expression":"0 0 9 * * MON-FRI","zoneId":"Asia/Shanghai","count":5,"calendarKey":"cn-statutory-holidays-2026"}'

# 批量导出当前租户及 global 公共日历 JSON
curl -fsS -X GET "http://127.0.0.1:8080/ateng-job/api/v1/calendars/export?includeGlobal=true" \
  -H "Authorization: Bearer YOUR_CONSOLE_TOKEN" \
  -H "X-Tenant-Id: default"
```

### 预期响应、落库形态与治理不变量

```json
{
  "calendarKey": "billing-month-end-window",
  "tenantId": "default",
  "zoneId": "Asia/Shanghai",
  "version": 1,
  "referencingDefinitionCount": 1
}
```

- **租户优先于 `global` 复用**：日历持久化在 `ateng_job_calendar`（唯一键 `(tenant_id, calendar_key)`）。调度计算与 `POST /cron/preview` 解析 `calendarKey` 时优先匹配当前 `tenantId`，未命中自动回落平台级 `global` 域；普通租户对 `global` 日历只读（`readOnly = true`），写操作强制要求 `ateng-job:tenant:admin`（否则返回 `403 PERMISSION_DENIED`）；
- **周期跳过、步进上限与人工不阻拦**：仅自动周期调度（`CRON` / `FIXED_RATE` / `FIXED_DELAY`，含 `FIXED_DELAY` 终态回填）命中排除窗口时自动跃迁前推至下一合法时刻，内置 **366 天 / 1000 次**安全探查上限防极端配置死循环（超限则置空 `next_fire_at` 暂停推进并记录 `WARN` 日志）；人工手动触发、人工重跑与业务 `ONE_SHOT` 显式入队不受排除日历阻拦；
- **引用删除保护与联动重算**：凡仍被任一 `JobDefinition.calendar_key` 引用的日历（含跨租户引用 `global`），删除将被硬拦截并返回 RFC 9457 `409 CALENDAR_IN_USE`；更新日历规则后，所有受影响的启用中周期定义立即同步重算 `next_fire_at`。

<DocShot
  src="/images/screenshots/calendars-list.png"
  alt="排除日历管理列表与平台公共只读域"
  caption="图：排除日历页——展示租户专属日历与 global 公共只读日历、4 类规则概览、关联定义引用计数及批量 JSON 导入导出"
/>

<DocShot
  src="/images/screenshots/calendar-form-drawer.png"
  alt="排除日历四类规则可视化编辑抽屉"
  caption="图：排除日历编辑抽屉——统一编排固定排除日期、每周排除星期、跨午夜每日时段与 ISO-8601 精确时间区间"
/>

---

## 3. `DefinitionRevision` 配置变更审计与一键追加式回滚

### 场景痛点
运维或业务同学通过控制台或 API 调整了线上定时任务的 Cron、超时时长、广播模式或排除日历后一旦出现异常，急需追查「谁在什么时候改了哪几个字段」并一键回退到上一个稳态版本，同时绝不能擦除或篡改历史审计轨迹。

### 最小代码与 REST 操作

每次通过代码建档、控制台或 `JobClient` 对 `JobDefinition` 执行 `CREATE`、`UPDATE`、`ENABLE`、`DISABLE`、`ROLLBACK` 变更，均在同一数据库事务内原子追加 1 条不可变的 `DefinitionRevision` 快照至 `ateng_job_definition_revision` 表：

```java
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;

// 1. 分页倒序查询配置变更历史（含字段级 diffSummary）
PageResult<DefinitionRevision> revisions = jobClient.queryDefinitionRevisions("billing-daily-settlement", 1, 20);

// 2. 基于乐观锁 expectedVersion 一键追加式回滚至历史修订号 #2
RollbackDefinitionResult result = jobClient.rollbackDefinition(
        RollbackJobDefinitionRequest.builder("billing-daily-settlement", 2L)
                .expectedVersion(currentDef.version())
                .updatedBy("sre-alice")
                .reason("一键追加式回滚至稳态版本 #2（恢复工作日 Cron、节假日日历与 180s 超时）")
                .build());
```

等价的控制面 REST 操作：

```bash
# 分页查询定义变更历史（按 revisionNo 倒序，可选 action 过滤）
curl -fsS -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://127.0.0.1:8080/ateng-job/api/v1/definitions/billing-daily-settlement/revisions?page=1&size=20"

# 一键回滚至版本 #2（复用 ateng-job:definition:write，零新增权限码）
curl -fsS -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{"version":4,"reason":"恢复工作日 Cron、节假日日历与 180s 超时"}' \
  "http://127.0.0.1:8080/ateng-job/api/v1/definitions/billing-daily-settlement/revisions/2/rollback"
```

### 预期落库与安全治理不变量

- **22 项受管快照与运行态零污染**：同事务追加 1-based 单调递增 `revision_no`，完整快照含 `executionMode`、`calendarKey` 在内的 22 项受管字段；高频调度扫描刷新的 `next_fire_at`、`last_fire_at`、`running_count`、`consecutive_failures` 等运行态列绝不写入审计表；
- **追加式回滚与乐观锁护栏**：回滚不删除或修改 `#3..#N`，而是在版本链末尾追加一条 `action = "ROLLBACK"`、`rollbackFromRevision = 2` 的新记录；若期间存在并发修改，`expectedVersion` 校验直接返回 `409 VERSION_CONFLICT`；回滚后若定义处于启用态，自动叠加当前生效 `ExclusionCalendar` 重算 `next_fire_at`；
- **零新增权限原子与自动 Retention 裁剪**：查看历史复用 `ateng-job:read`，执行回滚复用 `ateng-job:definition:write`，并双检当前定义与目标快照的 `workerGroup` 均处于主体 `allowedWorkerGroups` 范围内防跨组越权；Retention 清理按 `ateng.job.retention.definition-revision-max-count`（默认保留最新 `100` 条）小批量最旧优先裁剪。

<DocShot
  src="/images/screenshots/definition-revisions-diff.png"
  alt="任务定义变更历史、字段 Diff 与一键追加式回滚抽屉"
  caption="图：任务定义「变更历史」抽屉——展示 5 次修订时间轴、红/绿字段级 Diff 高亮（triggerConfig / calendarKey / maxRetries / timeoutMs / enabled）与「回滚至此版本」操作"
/>

---

## 4. 零代码 `HttpJob`（`ateng.http`）与防 SSRF 纵深护栏

### 场景痛点
大量跨语言微服务接口（Go / Python / Node.js）、第三方 Webhook 探活或定时运维回调并不值得单独手写 Java `JobHandler`；但若直接放开任意 URL 请求，极易被滥用为 SSRF 跳板探测云元数据 `169.254.169.254` 或内网敏感端口，且认证头明文落库存在凭据泄漏、HTTP `200 OK` 但业务码失败被误判成功等隐患。

### 第一步：按需启用与独立零密钥远程 Worker 出口隔离

`HttpJob` 遵循最小权限原则**默认关闭（`enabled: false`）**。由于 `ateng-job-server` 同进程内通常持有 `SPRING_DATASOURCE_PASSWORD`、`ATENG_JOB_SERVER_STATIC_TOKEN`、`ATENG_JOB_S3_SECRET_KEY` 等高敏系统环境变量，**生产环境推荐部署独立的零 DB 远程 Worker（引入 `ateng-job-worker-spring-boot-starter`）承载 `ateng.http`（配置键与主 Starter 100% 同构）**，并最小化配置 SSRF 与环境变量前缀白名单：

```yaml
ateng:
  job:
    http-job:
      enabled: true
      worker-group: http-egress          # 仅部署了该出口组的节点认领 HttpJob
      connect-timeout: 5s
      read-timeout: 30s
      max-redirects: 5
      max-response-body-bytes: 1048576   # 默认 1 MiB 上限防大响应体 OOM
      log-body-preview-chars: 512
      env:
        # 环境变量占位符白名单前缀（大小写敏感，默认仅放行 ATENG_JOB_HTTP_SECRET_，严禁 *；设 [] 彻底禁用替换）
        allowed-prefixes:
          - "ATENG_JOB_HTTP_SECRET_"
      ssrf:
        # 仅放行受信任的内网业务回调主机或 CIDR，切勿放行 0.0.0.0/0 或纯 "*"
        allow-hosts:
          - "*.svc.cluster.local"
          - "worker-orders"
        allow-cidrs:
          - "10.20.0.0/16"
        # 云元数据地址（169.254.169.254 / fd00:ec2::254 等）始终硬拦截，优先级高于白名单
        block-cloud-metadata: true
```

> **升级迁移提示**：自 `v0.3.1` 起，`HttpJob` 默认开启环境变量白名单前缀（仅放行 `ATENG_JOB_HTTP_SECRET_`）。若存量定义使用了旧命名（例如 `${ERP_REPORT_API_TOKEN}`），请将目标环境变量重命名为 `ATENG_JOB_HTTP_SECRET_*`，或在 `ateng.job.http-job.env.allowed-prefixes` 中显式追加对应的业务命名空间前缀（例如 `ERP_REPORT_`）；未命中白名单的变量会在查环境变量前短路抛出不可重试错误 `HTTP_ENV_VAR_NOT_ALLOWED`。

### 第二步：配置受管 HTTP 任务与确定性 JSONPath 断言

通过控制台（处理器选择 `ateng.http` 自动切换结构化 HTTP 表单）或 Java `JobClient` 创建定义（URL、Query、Header 均支持命中白名单前缀的 `${ENV_VAR}` 运行期环境变量占位符，绝不明文落库密钥）：

```java
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.http.HttpJobParams;
import io.github.atengk.job.core.http.JsonPathAssertion;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;

HttpJobParams params = HttpJobParams.builder("https://erp-api.svc.cluster.local/v2/reports/daily")
        .method("POST")
        .queryParams(Map.of("region", "cn-east", "format", "summary"))
        .headers(Map.of(
                "Authorization", "Bearer ${ATENG_JOB_HTTP_SECRET_ERP_TOKEN}",
                "X-Api-Key", "${ATENG_JOB_HTTP_SECRET_ERP_SIGN_KEY}",
                "X-Source", "ateng-job-scheduler"
        ))
        .body("{\"bizDate\":\"T-1\",\"includeSettlement\":true,\"currency\":\"CNY\"}")
        .expectedStatusRange(200, 299)
        .assertions(List.of(
                JsonPathAssertion.of("$.code", "==", 0),
                JsonPathAssertion.of("$.status", "==", "ok"),
                JsonPathAssertion.of("$.items.length()", ">=", 1),
                JsonPathAssertion.notNull("$.traceId")
        ))
        .build();

jobClient.createDefinition(
        CreateJobDefinitionRequest.builder("erp-daily-report-http", HttpJobHandler.HANDLER_NAME)
                .workerGroup("http-egress")
                .cron("0 0 8 * * MON-FRI", ZoneId.of("Asia/Shanghai"))
                .calendarKey("cn-statutory-holidays-2026")
                .defaultParams(jobJsonCodec.toJson(params))
                .maxRetries(2)
                .build()
);
```

### 五层防 SSRF、凭据白名单脱敏、防覆写外带与 10 类确定性 JSONPath 断言

1. **零脏定义建档与高危网段硬阻断**：`ateng.http` 作为通用模板处理器启动期不会在 `ateng_job_definition` 中写入空白同名定义，但会在 `GET /ateng-job/api/v1/handlers` 自动暴露标准 Draft 2020-12 Schema；默认拦截环回（`127.0.0.0/8`、`::1`）、私有内网（`10/8`、`172.16/12`、`192.168/16`、`fc00::/7`）、链路本地、云厂商元数据及保留网段，仅明确命中 `allow-hosts` / `allow-cidrs` 才放行，命中拦截后抛出不可重试的 `SSRF_BLOCKED` 短路进入终态 `FAILED`；
2. **防 3xx 重定向绕过与 DNS Rebinding**：关闭底层自动重定向改为受控手动跟随，每一跳建连前均实时全量解析目标主机全部 IP 并复核合规性，跨域重定向自动剥离 `Authorization`/`Cookie` 等敏感头；
3. **环境变量白名单前缀与执行日志全脱敏**：`default_params`、`params_snapshot` 与 `DefinitionRevision` 永久保留 `${ENV_VAR}` 占位符，仅在 Worker 执行期内存替换，且默认仅允许命中 `ATENG_JOB_HTTP_SECRET_` 前缀的受控环境变量（禁止 `*` 放通全部系统变量；未命中在查询环境变量前即短路返回 `HTTP_ENV_VAR_NOT_ALLOWED`，不探测变量存在性）；执行日志自动将 `Authorization`、`Cookie`、`X-Api-Key`、`*Secret*`/`*Token*` 请求头及敏感查询参数脱敏为 `***`，并擦除响应预览与异常消息中的已解析明文；
4. **低权触发/重跑防篡改与工作流二阶注入阻断**：控制面针对 `ateng.http` 任务强制要求——仅持 `ateng-job:execution:trigger` 而缺少 `ateng-job:definition:write` 权限的操作主体，允许原样触发或原样重跑既有快照（控制台同步以只读态展示并自动省略 `params`），但禁止任何偏离基准快照的 `params` 覆写（返回 `403 PERMISSION_DENIED`），彻底封堵借覆写 `url` 外带白名单密钥或借内网 SSRF 白名单横向探测；在 `WorkflowDag` 中，绑定 `ateng.http` 的 `TASK` 节点若声明 `paramsTemplate` 且渲染产物在 URL / Query / Header 中夹带任意 `${ENV_VAR}`，派发前即硬阻断为 `WORKFLOW_PARAM_TEMPLATE_ERROR`（未声明 `paramsTemplate` 时继续安全继承 `JobDefinition.defaultParams`）；
5. **纯自研零依赖确定性 JSONPath 断言**：支持 `$`、`.a.b`、`['a.b']`、`[0]`、`[*]`、`.length()` 以及 **`==`、`!=`、`>`、`>=`、`<`、`<=`、`contains`、`regex`、`exists`、`notNull` 共 10 类操作符**，零第三方脚本引擎、零代码注入面；断言失败时清晰输出失败路径、期望值与实际值并按 `maxRetries` 退避重试。

<DocShot
  src="/images/screenshots/definition-http-job-form.png"
  alt="零代码 HttpJob 结构化参数与 JSONPath 断言编辑器"
  caption="图：HttpJob（ateng.http）专属结构化配置抽屉——展示 ${ENV_VAR} 安全提示、URL/Header/Query 表单、逐跳 SSRF 重定向选项与确定性 JSONPath 断言编排"
/>

### 预期执行日志与终态摘要

```text
INFO  HttpJob 开始执行: method=POST, url=https://erp-api.svc.cluster.local/v2/reports/daily?region=cn-east&format=summary, headers={Authorization=***, X-Api-Key=***, X-Source=ateng-job-scheduler}
INFO  HttpJob 收到响应: status=200, durationMs=188, bodyBytes=214
INFO  HttpJob JSONPath 断言通过: path=$.code, op===, expected=0, actual=0
INFO  HttpJob JSONPath 断言通过: path=$.status, op===, expected="ok", actual="ok"
INFO  HttpJob JSONPath 断言通过: path=$.items.length(), op=>=, expected=1, actual=12
INFO  HttpJob JSONPath 断言通过: path=$.traceId, op=notNull
INFO  任务执行成功: summary=HTTP 200 (188ms, 4 项断言通过)
```

---

## 下一步

- 了解 M1 存量数据库平滑升级至 `V002` 的完整操作 → [M1（V001）升级至 M2（V002）指南](../migration/v001-to-v002.md)
- 查看 `JobClient` 全量编程式接口与同事务延迟入队 → [动态管控与同事务延迟](./handlers-and-enqueue.md)
- 查看控制台中的广播进度、日历管理、历史 Diff 与 `HttpJob` 可视化表单 → [可视化控制台使用指南](./console-guide.md)
