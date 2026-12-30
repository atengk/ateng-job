package io.github.atengk.job.core.workflow;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.model.ConditionMatchMode;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobDefinitionDefaults;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkflowConditionBranch;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowEvaluationContext;
import io.github.atengk.job.core.model.WorkflowJoinPolicy;
import io.github.atengk.job.core.model.WorkflowNodeSnapshot;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.core.store.JobDefinitionStore;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link WorkflowDagValidator} 与 {@link RuleTreeConditionEvaluator} 单元测试，覆盖工单 #122 全部 DAG 校验错误码与规则树算子。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class WorkflowDagValidatorTest {

    private final DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();
    private final WorkflowDagValidator validator = new WorkflowDagValidator(jsonCodec);

    @Test
    void validatesComplexDiamondDagWithTaskConditionDelayAndExtractsTopologicalOrder() {
        InMemoryDefinitionStore defs = new InMemoryDefinitionStore()
                .add("tenant-a", "orders-extract")
                .add("tenant-a", "risk-audit")
                .add("tenant-a", "merchant-notify");

        WorkflowDag dag = WorkflowDag.builder()
                .addNode(WorkflowDagNode.taskBuilder("extract", "orders-extract")
                        .paramsTemplate("{\"bizDate\":\"${workflow.input.date}\"}")
                        .timeoutMs(30_000L)
                        .maxRetries(2)
                        .build())
                .addNode(WorkflowDagNode.conditionBuilder("route")
                        .matchMode(ConditionMatchMode.FIRST_MATCH)
                        .addBranch(WorkflowConditionBranch.ruleTree(
                                "high-risk",
                                "{\"all\":[{\"path\":\"$.nodes.extract.output.amount\",\"op\":\">=\",\"value\":10000}]}",
                                "audit"))
                        .defaultTargetNodeId("cooldown")
                        .build())
                .addNode(WorkflowDagNode.task("audit", "risk-audit"))
                .addNode(WorkflowDagNode.delay("cooldown", 5_000L))
                .addNode(WorkflowDagNode.taskBuilder("notify", "merchant-notify")
                        .joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS)
                        .continueOnFailure(true)
                        .build())
                .addEdge("extract", "route")
                .addEdge("route", "audit")
                .addEdge("route", "cooldown")
                .addEdge("audit", "notify")
                .addEdge("cooldown", "notify")
                .build();

        WorkflowDagValidator.ValidatedWorkflowDag validated = validator.validate("tenant-a", dag, defs);

        assertThat(validated.topologicalOrder()).containsExactly("extract", "route", "audit", "cooldown", "notify");
        assertThat(validated.referencedDefinitionKeys())
                .containsExactly("orders-extract", "risk-audit", "merchant-notify");
        assertThat(WorkflowDagValidator.extractReferencedDefinitionKeys(validated.canonicalDagJson(), jsonCodec))
                .containsExactly("orders-extract", "risk-audit", "merchant-notify");
    }

    @Test
    void rejectsDirectIndirectAndSelfLoopCyclesViaKahnTopologicalSort() {
        InMemoryDefinitionStore defs = new InMemoryDefinitionStore()
                .add("default", "job-a")
                .add("default", "job-b")
                .add("default", "job-c");

        // 1. 自环边
        WorkflowDag selfLoop = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("n1", "job-a"))
                .addEdge("n1", "n1")
                .build();
        assertValidationError(() -> validator.validate("default", selfLoop, defs),
                JobValidationException.CODE_WORKFLOW_DAG_CYCLE);

        // 2. 两节点互环
        WorkflowDag twoCycle = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("a", "job-a"))
                .addNode(WorkflowDagNode.task("b", "job-b"))
                .addEdge("a", "b")
                .addEdge("b", "a")
                .build();
        assertValidationError(() -> validator.validate("default", twoCycle, defs),
                JobValidationException.CODE_WORKFLOW_DAG_CYCLE);

        // 3. 三节点间接环（带入度为 0 的前驱节点，检验 Kahn 仅淘汰非环节点后精准报出涉环节点）
        WorkflowDag indirectCycle = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("entry", "job-a"))
                .addNode(WorkflowDagNode.task("a", "job-a"))
                .addNode(WorkflowDagNode.task("b", "job-b"))
                .addNode(WorkflowDagNode.task("c", "job-c"))
                .addEdge("entry", "a")
                .addEdge("a", "b")
                .addEdge("b", "c")
                .addEdge("c", "a")
                .build();
        assertValidationError(() -> validator.validate("default", indirectCycle, defs),
                JobValidationException.CODE_WORKFLOW_DAG_CYCLE);
    }

    @Test
    void enforces200NodeUpperLimitPrecisely() {
        InMemoryDefinitionStore defs = new InMemoryDefinitionStore().add("default", "job-a");

        WorkflowDag.Builder atLimit = WorkflowDag.builder();
        for (int i = 0; i < 200; i++) {
            atLimit.addNode(WorkflowDagNode.task("n" + i, "job-a"));
        }
        assertThat(validator.validate("default", atLimit.build(), defs).topologicalOrder()).hasSize(200);

        WorkflowDag.Builder overLimit = WorkflowDag.builder();
        for (int i = 0; i < 201; i++) {
            overLimit.addNode(WorkflowDagNode.task("n" + i, "job-a"));
        }
        assertValidationError(() -> validator.validate("default", overLimit.build(), defs),
                JobValidationException.CODE_WORKFLOW_NODE_LIMIT_EXCEEDED);
    }

    @Test
    void rejectsUnknownNodeTypesAndCrossTenantOrMissingJobDefinitionReferences() {
        InMemoryDefinitionStore defs = new InMemoryDefinitionStore()
                .add("tenant-a", "job-a")
                .add("tenant-b", "job-only-in-b");

        // 1. 未知节点类型（审批/脚本/子流程等一律拒绝）
        String unknownTypeJson = """
                {
                  "nodes": [
                    { "id": "approve-1", "type": "APPROVAL" }
                  ],
                  "edges": []
                }
                """;
        assertValidationError(() -> validator.parseAndValidate("tenant-a", unknownTypeJson, defs),
                JobValidationException.CODE_UNKNOWN_WORKFLOW_NODE_TYPE);

        // 2. 引用不存在的 JobDefinition
        WorkflowDag missingDef = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("step1", "non-existent-job"))
                .build();
        assertValidationError(() -> validator.validate("tenant-a", missingDef, defs),
                JobValidationException.CODE_WORKFLOW_DEFINITION_REF_NOT_FOUND);

        // 3. 引用仅存在于其他租户的 JobDefinition（跨租户拒绝）
        WorkflowDag crossTenantDef = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("step1", "job-only-in-b"))
                .build();
        assertValidationError(() -> validator.validate("tenant-a", crossTenantDef, defs),
                JobValidationException.CODE_WORKFLOW_DEFINITION_REF_NOT_FOUND);

        // 4. 原始 JSON 显式声明跨租户 tenantId 同样直接拒绝
        String explicitCrossTenantJson = """
                {
                  "nodes": [
                    { "id": "step1", "type": "TASK", "tenantId": "tenant-b", "definitionKey": "job-only-in-b" }
                  ],
                  "edges": []
                }
                """;
        assertValidationError(() -> validator.parseAndValidate("tenant-a", explicitCrossTenantJson, defs),
                JobValidationException.CODE_WORKFLOW_DEFINITION_REF_NOT_FOUND);
    }

    @Test
    void rejectsDanglingConditionBranchEdgesUnboundOutgoingEdgesAndUnavailableCelEngine() {
        InMemoryDefinitionStore defs = new InMemoryDefinitionStore()
                .add("default", "job-a")
                .add("default", "job-b");

        String validRule = "{\"path\":\"$.workflow.input.flag\",\"op\":\"==\",\"value\":true}";

        // 1. 条件分支指向不存在节点
        WorkflowDag danglingTarget = WorkflowDag.builder()
                .addNode(WorkflowDagNode.conditionBuilder("cond")
                        .addBranch(WorkflowConditionBranch.ruleTree("b1", validRule, "ghost-node"))
                        .build())
                .build();
        assertValidationError(() -> validator.validate("default", danglingTarget, defs),
                JobValidationException.CODE_WORKFLOW_INVALID_EDGE);

        // 2. 条件分支目标节点存在但未在 edges 中声明有向边
        WorkflowDag missingDeclaredEdge = WorkflowDag.builder()
                .addNode(WorkflowDagNode.conditionBuilder("cond")
                        .addBranch(WorkflowConditionBranch.ruleTree("b1", validRule, "a"))
                        .build())
                .addNode(WorkflowDagNode.task("a", "job-a"))
                .build();
        assertValidationError(() -> validator.validate("default", missingDeclaredEdge, defs),
                JobValidationException.CODE_WORKFLOW_INVALID_EDGE);

        // 3. 条件节点存在未绑定任何分支或默认分支的悬空出边
        WorkflowDag unboundOutgoingEdge = WorkflowDag.builder()
                .addNode(WorkflowDagNode.conditionBuilder("cond")
                        .addBranch(WorkflowConditionBranch.ruleTree("b1", validRule, "a"))
                        .build())
                .addNode(WorkflowDagNode.task("a", "job-a"))
                .addNode(WorkflowDagNode.task("b", "job-b"))
                .addEdge("cond", "a")
                .addEdge("cond", "b")
                .build();
        assertValidationError(() -> validator.validate("default", unboundOutgoingEdge, defs),
                JobValidationException.CODE_WORKFLOW_INVALID_EDGE);

        // 4. 默认分支目标未声明边
        WorkflowDag missingDefaultEdge = WorkflowDag.builder()
                .addNode(WorkflowDagNode.conditionBuilder("cond")
                        .addBranch(WorkflowConditionBranch.ruleTree("b1", validRule, "a"))
                        .defaultTargetNodeId("b")
                        .build())
                .addNode(WorkflowDagNode.task("a", "job-a"))
                .addNode(WorkflowDagNode.task("b", "job-b"))
                .addEdge("cond", "a")
                .build();
        assertValidationError(() -> validator.validate("default", missingDefaultEdge, defs),
                JobValidationException.CODE_WORKFLOW_INVALID_EDGE);

        // 5. 未装配 CEL 插件时使用 CEL 条件立即返回 EXPRESSION_ENGINE_UNAVAILABLE
        WorkflowDag celDag = WorkflowDag.builder()
                .addNode(WorkflowDagNode.conditionBuilder("cond")
                        .addBranch(WorkflowConditionBranch.cel("cel-b", "workflow.input.amount > 10", "a"))
                        .build())
                .addNode(WorkflowDagNode.task("a", "job-a"))
                .addEdge("cond", "a")
                .build();
        assertValidationError(() -> validator.validate("default", celDag, defs),
                JobValidationException.CODE_EXPRESSION_ENGINE_UNAVAILABLE);

        // 6. 注入 CEL 求值器后校验通过
        WorkflowConditionEvaluator stubCel = new WorkflowConditionEvaluator() {
            @Override
            public ConditionExpressionType supportedType() {
                return ConditionExpressionType.CEL;
            }

            @Override
            public void validate(String expression) {
                if (!expression.contains("amount")) {
                    throw new JobValidationException(JobValidationException.CODE_WORKFLOW_INVALID_CONDITION, "bad cel");
                }
            }

            @Override
            public boolean evaluate(String expression, WorkflowEvaluationContext context) {
                return true;
            }
        };
        WorkflowDagValidator celEnabledValidator = new WorkflowDagValidator(jsonCodec, 200, List.of(stubCel));
        assertThat(celEnabledValidator.validate("default", celDag, defs).topologicalOrder())
                .containsExactly("cond", "a");
    }

    @Test
    void ruleTreeEvaluatorSupportsAllOperatorsAndRejectsMalformedTrees() {
        RuleTreeConditionEvaluator evaluator = new RuleTreeConditionEvaluator(jsonCodec);
        WorkflowEvaluationContext ctx = new WorkflowEvaluationContext(
                "run-1",
                "wf-1",
                TenantScope.DEFAULT_ID,
                Map.of("region", "cn-east", "amount", 2500, "tags", List.of("vip", "urgent")),
                Map.of("extract", new WorkflowNodeSnapshot(
                        "extract", "SUCCEEDED", Map.of("count", 10, "note", "order-2026-ok", "emptyVal", "x"), null))
        );

        String complexTree = """
                {
                  "all": [
                    { "path": "workflow.input.amount", "op": ">=", "value": 2000 },
                    { "path": "$.workflow.input.region", "op": "in", "value": ["cn-east", "cn-north"] },
                    { "path": "$.workflow.input.tags", "op": "contains", "value": "vip" },
                    { "path": "$.nodes.extract.output.note", "op": "regex", "value": "^order-\\\\d{4}-ok$" },
                    { "path": "$.nodes.extract.output.count", "op": "<", "value": 20 },
                    { "path": "$.nodes.extract.status", "op": "==", "value": "SUCCEEDED" },
                    { "path": "$.nodes.extract.errorCode", "op": "isNull", "value": true },
                    { "path": "$.nodes.extract.output.count", "op": "exists", "value": true },
                    { "not": { "path": "$.workflow.input.region", "op": "==", "value": "us-west" } }
                  ]
                }
                """;
        assertThat(evaluator.evaluate(complexTree, ctx)).isTrue();

        // 不可比较类型做 < / <= 必须返回 false 而非误判
        assertThat(evaluator.evaluate(
                "{\"path\":\"$.workflow.input.region\",\"op\":\"<\",\"value\":100}", ctx)).isFalse();
        assertThat(evaluator.evaluate(
                "{\"path\":\"$.nodes.extract.errorCode\",\"op\":\"<=\",\"value\":0}", ctx)).isFalse();

        // 非法算子直接报错
        assertValidationError(() -> evaluator.validate("{\"path\":\"$.workflow.input.amount\",\"op\":\"eval\",\"value\":1}"),
                JobValidationException.CODE_WORKFLOW_INVALID_CONDITION);
    }

    private static void assertValidationError(Runnable action, String expectedCode) {
        assertThatThrownBy(action::run)
                .isInstanceOf(JobValidationException.class)
                .satisfies(ex -> assertThat(((JobValidationException) ex).errorCode()).isEqualTo(expectedCode));
    }

    private static final class InMemoryDefinitionStore implements JobDefinitionStore {
        private final Map<String, JobDefinition> map = new HashMap<>();

        InMemoryDefinitionStore add(String tenantId, String key) {
            JobDefinition def = new JobDefinition(
                    "def-" + tenantId + "-" + key, tenantId, key, "default", key, key, null,
                    TriggerType.MANUAL, "{}", null, null,
                    JobDefinitionDefaults.DEFAULT_OVERLAPPING_POLICY,
                    JobDefinitionDefaults.DEFAULT_MISFIRE_POLICY,
                    JobDefinitionDefaults.DEFAULT_MISFIRE_THRESHOLD_MS,
                    0, 0, 0, 0, 0L, 0, 0L,
                    true, null, null, 0, 1, 0L, null, 0, null,
                    DefinitionSource.API, "test", 1L, 1_000L, 1_000L, ExecutionMode.CLUSTER
            );
            map.put(tenantId + "::" + key, def);
            return this;
        }

        @Override
        public boolean insertIfAbsent(JobDefinition definition) {
            return map.putIfAbsent(definition.tenantId() + "::" + definition.definitionKey(), definition) == null;
        }

        @Override
        public Optional<JobDefinition> findByKey(String tenantId, String definitionKey) {
            return Optional.ofNullable(map.get(tenantId + "::" + definitionKey));
        }

        @Override
        public List<JobDefinition> findDueDefinitions(long nowMs, int limit) {
            return List.of();
        }

        @Override
        public boolean advanceSchedule(String definitionId, long expectedVersion, Long nextFireAt,
                                       Long lastFireAt, long updatedAt, JobExecution executionToDispatch) {
            return false;
        }
    }
}
