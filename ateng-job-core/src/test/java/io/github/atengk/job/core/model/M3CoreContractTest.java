package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.SearchableJobLogStore;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M3 核心契约单元测试：覆盖受控 {@code output_json} 校验边界、新增枚举值、
 * {@link WorkflowEvaluationContext} 只读根映射及 {@link LogSearchQuery}/{@link LogSearchHit} 契约。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class M3CoreContractTest {

    private final JobJsonCodec codec = new DefaultJobJsonCodec();

    @Test
    void validatesOutputJsonSizeLimitAndSyntaxWithoutTruncation() {
        assertThat(JobInputValidator.validateOutputJson(codec, null, JobResult.DEFAULT_MAX_OUTPUT_BYTES)).isNull();
        assertThat(JobInputValidator.validateOutputJson(codec, "   ", JobResult.DEFAULT_MAX_OUTPUT_BYTES)).isNull();

        String valid = "  {\"processed\":128,\"cursor\":\"c-42\"}  ";
        assertThat(JobInputValidator.validateOutputJson(codec, valid, JobResult.DEFAULT_MAX_OUTPUT_BYTES))
                .isEqualTo("{\"processed\":128,\"cursor\":\"c-42\"}");

        // 精确卡在 64 KiB 字节上限放行；超出 1 字节立即拒绝且抛出 OUTPUT_LIMIT_EXCEEDED
        String prefix = "{\"v\":\"";
        String suffix = "\"}";
        int payloadLen = JobResult.DEFAULT_MAX_OUTPUT_BYTES - prefix.length() - suffix.length();
        String exactLimit = prefix + "a".repeat(payloadLen) + suffix;
        assertThat(exactLimit.getBytes(StandardCharsets.UTF_8)).hasSize(JobResult.DEFAULT_MAX_OUTPUT_BYTES);
        assertThat(JobInputValidator.validateOutputJson(codec, exactLimit, JobResult.DEFAULT_MAX_OUTPUT_BYTES))
                .isEqualTo(exactLimit);

        String overByOne = prefix + "a".repeat(payloadLen + 1) + suffix;
        assertThatThrownBy(() -> JobInputValidator.validateOutputJson(codec, overByOne, JobResult.DEFAULT_MAX_OUTPUT_BYTES))
                .isInstanceOf(JobValidationException.class)
                .satisfies(ex -> assertThat(((JobValidationException) ex).errorCode())
                        .isEqualTo(JobResult.ERROR_CODE_OUTPUT_LIMIT_EXCEEDED));

        // 多字节 UTF-8 字符按字节而非字符数判定上限
        String utf8OverLimit = "{\"msg\":\"" + "中".repeat(20) + "\"}";
        assertThatThrownBy(() -> JobInputValidator.validateOutputJson(codec, utf8OverLimit, 50))
                .isInstanceOf(JobValidationException.class)
                .satisfies(ex -> assertThat(((JobValidationException) ex).errorCode())
                        .isEqualTo(JobResult.ERROR_CODE_OUTPUT_LIMIT_EXCEEDED));

        // 非法 JSON 直接拒绝，防止落库残缺结构
        assertThatThrownBy(() -> JobInputValidator.validateOutputJson(codec, "{broken", JobResult.DEFAULT_MAX_OUTPUT_BYTES))
                .isInstanceOf(JobValidationException.class)
                .satisfies(ex -> assertThat(((JobValidationException) ex).errorCode())
                        .isEqualTo(JobValidationException.CODE_INVALID_OUTPUT_JSON));
    }

    @Test
    void exposesM3EnumsAndReadOnlyEvaluationContextAndLogSearchContracts() {
        assertThat(ExecutionMode.values()).contains(ExecutionMode.CLUSTER, ExecutionMode.BROADCAST, ExecutionMode.SHARDING);
        assertThat(ExecutionKind.values()).contains(
                ExecutionKind.STANDARD,
                ExecutionKind.BROADCAST_PARENT,
                ExecutionKind.BROADCAST_CHILD,
                ExecutionKind.SHARD_PARENT,
                ExecutionKind.SHARD_MAP,
                ExecutionKind.SHARD_TASK,
                ExecutionKind.SHARD_REDUCE,
                ExecutionKind.WORKFLOW_NODE
        );
        assertThat(ExecutionEventType.values()).contains(
                ExecutionEventType.WORKFLOW_STARTED,
                ExecutionEventType.WORKFLOW_SUCCEEDED,
                ExecutionEventType.WORKFLOW_FAILED,
                ExecutionEventType.WORKFLOW_CANCELLED,
                ExecutionEventType.WORKFLOW_ALERT_TRIGGERED,
                ExecutionEventType.WORKFLOW_ALERT_RECOVERED
        );
        assertThat(ConditionExpressionType.values())
                .containsExactly(ConditionExpressionType.RULE_TREE, ConditionExpressionType.CEL);
        assertThat(WorkflowConditionEvaluator.ERROR_CODE_ENGINE_UNAVAILABLE)
                .isEqualTo("EXPRESSION_ENGINE_UNAVAILABLE");

        WorkflowEvaluationContext ctx = new WorkflowEvaluationContext(
                "run-1",
                "order-pipeline",
                "tenant-a",
                Map.of("date", "2026-12-30"),
                Map.of("extract", new WorkflowNodeSnapshot("extract", "SUCCEEDED", Map.of("count", 42), null))
        );
        Map<String, Object> root = ctx.toRootMap();
        assertThat(root).containsKeys("workflow", "nodes");
        @SuppressWarnings("unchecked")
        Map<String, Object> workflowMap = (Map<String, Object>) root.get("workflow");
        assertThat(workflowMap)
                .containsEntry("runId", "run-1")
                .containsEntry("key", "order-pipeline")
                .containsEntry("tenantId", "tenant-a");
        @SuppressWarnings("unchecked")
        Map<String, Object> nodesMap = (Map<String, Object>) root.get("nodes");
        @SuppressWarnings("unchecked")
        Map<String, Object> extractNode = (Map<String, Object>) nodesMap.get("extract");
        assertThat(extractNode)
                .containsEntry("status", "SUCCEEDED")
                .containsEntry("output", Map.of("count", 42));

        LogSearchQuery query = LogSearchQuery.builder()
                .tenantId("tenant-a")
                .keyword("timeout")
                .definitionKey("sync-orders")
                .workerGroup("orders")
                .allowedWorkerGroups(Set.of("orders", "billing"))
                .level(LogLevel.ERROR)
                .fromMs(1000L)
                .toMs(2000L)
                .page(1)
                .size(20)
                .build();
        assertThat(query.allowedWorkerGroups()).containsExactlyInAnyOrder("orders", "billing");
        assertThat(SearchableJobLogStore.class.getInterfaces()).containsExactly(io.github.atengk.job.core.spi.JobLogStore.class);

        LogSearchHit hit = new LogSearchHit(
                "exec-1", "tenant-a", "sync-orders", "orders", 1, 7L, LogLevel.ERROR, 1500L, "db timeout");
        assertThat(hit.executionId()).isEqualTo("exec-1");
        assertThat(PageResult.empty(1, 20).items()).isEmpty();
        assertThat(List.of(JobResult.ok("done", "{\"ok\":true}"), JobResult.okWithOutput("{\"n\":1}")))
                .extracting(JobResult::output)
                .containsExactly("{\"ok\":true}", "{\"n\":1}");
    }
}
