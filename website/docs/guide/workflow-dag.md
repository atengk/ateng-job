# 轻量工作流 DAG 与断点续跑（`WorkflowDag`）

> **场景痛点**：结算对账、风控复核、数据加工等批处理链路往往横跨多个任务甚至多个微服务，需要在前序任务产出的结构化指标上做条件路由、延迟等待、菱形汇聚，并在下游某步偶发失败时从断点直接续跑而不重复执行已成功的昂贵上游步骤；但引入重型外部工作流引擎会带来高昂的运维成本与概念分裂。AtengJob 在 M3 原生内置基于 JSON DAG 的轻量工作流编排（`WorkflowDefinition` / `WorkflowRevision` / `WorkflowRun` / `WorkflowNodeRun`），直接复用既有 `JobDefinition`、排除日历与执行引擎，默认零脚本依赖即可落地。

---

## 1. 定位边界与三类编排节点

AtengJob 聚焦**任务级技术编排**，严格守住两条边界：
- **不涉足人工审批流 / BPMN / 会签加签**；
- **不引入在线热编译脚本或含反射 RCE 风险的动态脚本引擎**（默认内置纯确定性零反射 `RULE_TREE`，复杂算术与集合推导通过独立隔离插件 `ateng-job-plugin-expr-cel` 沙箱按需开启）。

一张 `WorkflowDag`（单图默认上限 `200` 节点，支持 `ateng.job.workflow.max-nodes` 调优）由以下 **3 类核心节点** 与有向无环边（保存期强制经 Kahn 拓扑排序防环）构成：

| 节点类型 | 职责 | 关键配置字段 |
| :--- | :--- | :--- |
| **`TASK`** | 引用同租户已有 `JobDefinition`（支持普通 `CLUSTER`、`BROADCAST` 与 `SHARDING` 作业） | `definitionKey`、`paramsTemplate`（`${workflow.input.*}` / `${nodes.<id>.output.*}`）、`joinPolicy` |
| **`CONDITION`** | 纯内存零执行器占用的条件路由网关（支持 `FIRST_MATCH` 单路排他与 `ALL_MATCH` 多路并发） | `matchMode`、`branches`（`RULE_TREE` 或 `CEL`）、`defaultTargetNodeId` |
| **`DELAY`** | 持久化的非阻塞定时等待节点（不占用任何 Worker 并发槽位与线程） | `delayMs`（正整数，上限 366 天；运行至此时进入 `WAITING_DELAY` 按 `resume_at` 唤醒） |

典型跨 3 微服务菱形条件工作流集中状态机、条件双引擎与零重算断点续跑全景（对应官方示例 `sample-m3-orchestration`）：

<DocDiagram
  src="/images/diagrams/workflow-dag-orchestration.svg"
  alt="AtengJob M3 WorkflowDag 数据库集中状态机、条件双引擎与断点续跑架构图"
  caption="图 1：跨 3 个 WorkerGroup 的菱形条件工作流集中状态机、RULE_TREE + CEL 双条件引擎、ALL_ACTIVE_SUCCESS 汇聚与零重算断点续跑架构"
/>

---

## 2. 汇聚策略（`WorkflowJoinPolicy`）与失败策略（`WorkflowFailurePolicy`）

### 2.1 多上游汇聚策略（`WorkflowJoinPolicy`）

在菱形条件分支场景下，未被 `CONDITION` 命中的互斥分支及其仅依赖该分支的下游节点会自动级联标记为 `SKIPPED`。合流节点按 `joinPolicy` 裁决激活条件：

| `joinPolicy` | 激活条件 | 典型场景 |
| :--- | :--- | :--- |
| **`ALL_SUCCESS`**（默认） | 全部直接上游节点均须 `SUCCEEDED`；任一上游为 `FAILED` / `CANCELLED` / `SKIPPED` 时，当前节点自动跳过 | 并行子任务全量强依赖汇聚 |
| **`ALL_ACTIVE_SUCCESS`** | 至少有 1 条未跳过上游且所有未跳过上游均 `SUCCEEDED`（允许其余互斥条件分支为 `SKIPPED`）；若全部上游均 `SKIPPED` 则自身同步 `SKIPPED` | **菱形条件分支后的汇总/通知节点** |
| **`ALL_DONE`** | 全部直接上游均已到达终态（无论 `SUCCEEDED` / `FAILED` / `CANCELLED` / `SKIPPED`）即触发执行 | 兜底清理、资源回收或汇总告警节点 |

### 2.2 失败策略（`WorkflowFailurePolicy`）

| 策略 | 行为语义 |
| :--- | :--- |
| **`FAIL_FAST`**（默认） | 任一 `TASK` 或 `CONDITION` 失败后，立即停止后续未触发节点、取消在途 `DELAY` 节点并向其余活跃子执行下发协作取消信号，全部收敛后工作流收口为 `FAILED` |
| **`WAIT_ACTIVE`** | 不取消其他正在执行的并行分支，等待所有在途并行分支自然收口完毕后再将工作流整体定格为 `FAILED` |

---

## 3. 条件表达式双引擎与 `${...}` 声明式参数传递

### 3.1 参数模板传递（`paramsTemplate`）

`TASK` 节点可通过 `paramsTemplate` 引用工作流全局入参（`${workflow.input.*}`）及任意直接或间接上游节点的受控 `output_json`（`${nodes.<nodeId>.output.*}`）：

- **整值类型保持**：当 JSON 值仅为单个占位符（如 `"amount": "${nodes.extract.output.amount}"`）且占位符求值为数值、布尔、数组或对象时，保持原始 JSON 类型不变；
- **字符串插值**：当占位符嵌入文本（如 `"summary": "batch-${workflow.input.batchId}"`）时，自动拼接为字符串；
- **严格静态校验**：保存前校验所有占位符闭合与确定性 JSONPath 语法（禁止 `..` 深度通配扫描），违规返回 `400 WORKFLOW_PARAM_TEMPLATE_ERROR`。

### 3.2 内核零反射 `RULE_TREE` vs 可选 `ateng-job-plugin-expr-cel` 沙箱

| 引擎模式 | 依赖要求 | 支持能力与安全护栏 |
| :--- | :--- | :--- |
| **`RULE_TREE`**（默认内置） | **零额外依赖**（纯 JDK 17） | 结构化 JSON 布尔树（`all` / `any` / `not` + `==` / `!=` / `>` / `>=` / `<` / `<=` / `in` / `not_in` / `contains` / `starts_with` / `exists` 共 11 种确定性算子），零反射、零脚本注入 |
| **`CEL`**（可选插件） | 装配并开启 `ateng-job-plugin-expr-cel`（`ateng.job.expr.cel.enabled=true`） | Apache-2.0 `dev.cel:cel` 沙箱，支持跨字段算术、集合推导（`all`/`exists`/`filter`/`map`）与 RE2 线性正则；强制 AST 深度/节点数/推导迭代/步数预算，仅暴露只读 `workflow` 与 `nodes`；未启用时保存与执行均快速失败返回 `EXPRESSION_ENGINE_UNAVAILABLE` |

> 同一 `CONDITION` 节点的不同分支支持 `RULE_TREE` 与 `CEL` 自由混排；独立服务端 `ateng-job-server` 已内置 `ateng-job-plugin-expr-cel`（默认关闭），通过环境变量 `ATENG_JOB_EXPR_CEL_ENABLED=true` 即可零重打包激活。

<DocShot
  src="/images/screenshots/workflow-editor-light.png"
  dark-src="/images/screenshots/workflow-editor-dark.png"
  alt="AtengJob 控制台 @xyflow/react 工作流编排画布（亮/暗双主题）"
  caption="图 2：按需懒加载的 @xyflow/react 工作流可视化编排画布——支持 9 节点菱形自动排版、服务端预检与右侧 RULE_TREE / CEL 双引擎条件检查器（亮/暗双主题）"
/>

---

## 4. 复制即用最小代码（`WorkflowClient` 创建、触发与断点续跑）

`WorkflowClient` 与 `JobClient` 平级，嵌入式同库模式自动注入 `DefaultWorkflowClient`，零 DB 跨库微服务自动注入 `HttpWorkflowClient`：

```java
package com.example.orchestration;

import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.model.ConditionMatchMode;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.ResumeWorkflowRequest;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.WorkflowConditionBranch;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowJoinPolicy;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import org.springframework.stereotype.Service;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;

@Service
public class SettlementWorkflowService {

    private final WorkflowClient workflowClient;

    public SettlementWorkflowService(WorkflowClient workflowClient) {
        this.workflowClient = workflowClient;
    }

    /** 1. 幂等创建含 RULE_TREE 条件路由、DELAY 延迟与菱形汇聚的受管工作流。 */
    public void registerWorkflow() {
        String largeAmountRule = "{\"path\":\"$.nodes.extract.output.amount\",\"op\":\">=\",\"value\":100000}";

        WorkflowDag dag = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("extract", "batch-extract"))
                .addNode(WorkflowDagNode.conditionBuilder("route")
                        .matchMode(ConditionMatchMode.FIRST_MATCH)
                        .addBranch(WorkflowConditionBranch.ruleTree("large-amount", largeAmountRule, "risk_check"))
                        .defaultTargetNodeId("auto_settle")
                        .build())
                .addNode(WorkflowDagNode.taskBuilder("risk_check", "risk-score-eval")
                        .paramsTemplate("{\"batchNo\":\"${workflow.input.batchNo}\",\"amount\":\"${nodes.extract.output.amount}\"}")
                        .build())
                .addNode(WorkflowDagNode.delay("cool_down", 5_000L))
                .addNode(WorkflowDagNode.taskBuilder("manual_payout", "settle-payout")
                        .paramsTemplate("{\"batchNo\":\"${workflow.input.batchNo}\",\"riskScore\":\"${nodes.risk_check.output.score}\"}")
                        .build())
                .addNode(WorkflowDagNode.task("auto_settle", "small-auto-settle"))
                .addNode(WorkflowDagNode.taskBuilder("final_report", "settlement-final-report")
                        .joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS)
                        .build())
                .addEdge("extract", "route")
                .addEdge("route", "risk_check")
                .addEdge("route", "auto_settle")
                .addEdge("risk_check", "cool_down")
                .addEdge("cool_down", "manual_payout")
                .addEdge("manual_payout", "final_report")
                .addEdge("auto_settle", "final_report")
                .build();

        workflowClient.saveOrUpdateWorkflow(CreateWorkflowDefinitionRequest.builder("daily-settlement-flow")
                .displayName("日终条件结算工作流")
                .cron("0 0 2 * * *", ZoneId.of("Asia/Shanghai"))
                .calendarKey("cn-statutory-holidays-2026")
                .dag(dag)
                .failurePolicy(WorkflowFailurePolicy.FAIL_FAST)
                .build());
    }

    /** 2. 携带全局入参与活跃 bizKey 幂等触发运行（触发瞬间固化 dag_snapshot_json）。 */
    public String triggerBatch(String batchNo) {
        return workflowClient.triggerWorkflow(TriggerWorkflowRequest.builder("daily-settlement-flow")
                .input(Map.of("batchNo", batchNo, "operator", "finance-system"))
                .bizKey("settle-flow:" + batchNo)
                .triggeredBy("finance-api")
                .build());
    }

    /** 3. 故障修复后发起不可变断点续跑：默认仅重跑失败/未达节点，已成功上游直接复用快照。 */
    public WorkflowRun resumeAfterFix(String failedRunId) {
        return workflowClient.resumeWorkflowRun(ResumeWorkflowRequest.builder(failedRunId)
                // 可选：留空自动从原失败/未达节点续跑；也可显式指定起始节点及其下游子图
                .fromNodeIds(List.of("manual_payout"))
                .triggeredBy("ops-alice")
                .build());
    }

    public WorkflowRunDetail inspectRun(String runId) {
        return workflowClient.findWorkflowRunDetail(runId).orElseThrow();
    }
}
```

---

## 5. 不可变「断点续跑」、审计回滚与跨组安全边界

### 5.1 断点续跑（`POST /workflow-runs/{runId}/resume`）预期形态

```bash
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{"overrideInput":false}' \
  "http://localhost:8080/ateng-job/api/v1/workflow-runs/01940000-0000-7000-8000-000000000002/resume"
```

预期返回 HTTP `201 Created` 与新派生 `WorkflowRun` 响应（`ResumeWorkflowRunResponse`）：

```json
{
  "sourceRunId": "01940000-0000-7000-8000-000000000002",
  "run": {
    "id": "01940000-0000-7000-8000-000000000009",
    "workflowKey": "daily-settlement-flow",
    "status": "RUNNING",
    "resumedFromRunId": "01940000-0000-7000-8000-000000000002",
    "active": true
  }
}
```

随后调用 `GET /ateng-job/api/v1/workflow-runs/01940000-0000-7000-8000-000000000009`（`WorkflowRunDetailResponse`），可在 `nodes` 数组中清晰看到已成功上游节点直接复用历史快照、仅待续跑节点处于待推进态：

```json
{
  "run": {
    "id": "01940000-0000-7000-8000-000000000009",
    "status": "RUNNING",
    "resumedFromRunId": "01940000-0000-7000-8000-000000000002"
  },
  "nodes": [
    {
      "nodeId": "extract",
      "nodeType": "TASK",
      "status": "SUCCEEDED",
      "reusedFromExecutionId": "01940000-0000-7000-8000-000000000011",
      "outputJson": "{\"amount\":150000}"
    },
    {
      "nodeId": "manual_payout",
      "nodeType": "TASK",
      "status": "PENDING",
      "reusedFromExecutionId": null
    }
  ]
}
```

关键语义保障：
- **拓扑快照不可变**：`WorkflowRun` 创建瞬间即将当前 `dag_json` 固化到 `ateng_job_workflow_run.dag_snapshot_json`，即使运维在运行中途修改或回滚了 `WorkflowDefinition`，在途实例与基于它派生的断点续跑均严格遵循原固化快照；
- **原失败实例永不覆写**：续跑始终派生全新 `WorkflowRun`（记录 `resumed_from_run_id`），上游已 `SUCCEEDED` 节点原样复制 `output_json` 并标注 `reused_from_execution_id`，**零重复派发 `JobExecution`**；
- **变更审计与一键回滚**：`WorkflowDefinition` 的每次 `CREATE` / `UPDATE` / `ENABLE` / `DISABLE` / `ROLLBACK` 均同事务追加 `ateng_job_workflow_revision`（含字段与拓扑节点/边级 `dagDiff`），支持携带乐观锁 `version` 一键追加式回滚至任意历史修订版本；
- **引用完整性保护**：仍被任意 `WorkflowDefinition` `TASK` 节点引用的 `JobDefinition` 禁止删除（返回 `409 DEFINITION_IN_USE_BY_WORKFLOW`）；仍被工作流绑定的 `ExclusionCalendar` 同样禁止删除（返回 `409 CALENDAR_IN_USE`）；存在活跃运行实例的 `WorkflowDefinition` 禁止删除（返回 `409 ACTIVE_WORKFLOW_RUNS_EXIST`）。

### 5.2 控制台 7 态运行追踪与「断点续跑」实景

<DocShot
  src="/images/screenshots/workflow-run-resumed-light.png"
  alt="浅色模式断点续跑成功的 WorkflowRun 运行追踪抽屉"
  caption="图 3：断点续跑成功的 WorkflowRun 追踪——顶部「溯源原运行」胶囊、画布内紫色「复用快照」徽标、节点结构化 output_json 面板与底部 DAG 拓扑序明细表"
/>

<DocShot
  src="/images/screenshots/workflow-run-failed-dark.png"
  alt="深色模式首轮失败的 WorkflowRun 追踪画布"
  caption="图 4：深色模式下首轮失败 WorkflowRun 追踪——清晰高亮 FAILED 节点错误码、SKIPPED 互斥条件支与右上角一键「断点续跑」按钮"
/>

### 5.3 跨 `WorkerGroup` 全包含权限裁决

当工作流 `TASK` 节点横跨多个 `WorkerGroup`（例如 `etl`、`risk`、`settlement`）时：
- **控制面 RBAC（`allowedWorkerGroups`）**：若当前操作主体的 `allowedWorkerGroups` 非空，必须**全包含**该工作流中全部 `TASK` 节点关联的 `WorkerGroup` 集合，方可执行查看、编辑、触发、取消或断点续跑；任一工作组不在授权集合内即拦截返回 `403 WORKER_GROUP_FORBIDDEN`；
- **远程 `HttpWorkflowClient` 鉴权边界**：在 `HMAC_SHA256` 单组强绑定模式下，单组密钥仅能操作全部 `TASK` 节点均属于本组的工作流；跨多组远程编排请改用控制面 API 或内网隔离的 `STATIC_TOKEN` 机器凭证。

---

## 下一步

- 了解工作流控制台按需懒加载 `@xyflow/react` 拖拽画布与 7 态运行追踪 → [可视化控制台使用指南](./console-guide.md#_1-5-工作流编排与断点续跑-workflows)
- 按需激活 `ateng-job-plugin-expr-cel` 沙箱与 ES/ClickHouse 跨执行检索 → [官方云原生中间件插件指南](./cloud-native-plugins.md)
- 一键体验跨 3 微服务菱形条件工作流 + 断点续跑完整示例 → [M3 编排与全局检索集群实战](../deploy/m3-orchestration.md)
