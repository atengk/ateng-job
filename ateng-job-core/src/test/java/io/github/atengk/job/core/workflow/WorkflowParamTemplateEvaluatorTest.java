package io.github.atengk.job.core.workflow;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.WorkflowEvaluationContext;
import io.github.atengk.job.core.model.WorkflowNodeSnapshot;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link WorkflowParamTemplateEvaluator} 双模式求值（单值保留原生复杂类型 + 内嵌文本插值）与异常护栏单元测试。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class WorkflowParamTemplateEvaluatorTest {

    private final DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();
    private final WorkflowParamTemplateEvaluator evaluator = new WorkflowParamTemplateEvaluator(jsonCodec);

    private WorkflowEvaluationContext sampleContext() {
        Map<String, Object> input = Map.of(
                "orderId", "ORD-2026-001",
                "amount", 199.5,
                "dryRun", true,
                "tags", List.of("vip", "cn-east")
        );
        Map<String, Object> fetchOutput = Map.of(
                "count", 42,
                "ids", List.of(101, 102, 103),
                "meta", Map.of("region", "shanghai", "priority", 3),
                "score", 98.5
        );
        return new WorkflowEvaluationContext(
                "run-001",
                "order-pipeline",
                "tenant-a",
                input,
                Map.of(
                        "fetch", new WorkflowNodeSnapshot("fetch", "SUCCEEDED", fetchOutput, null),
                        "step-check", new WorkflowNodeSnapshot("step-check", "FAILED", null, "TIMEOUT")
                )
        );
    }

    @Test
    void preservesNativeJsonTypesForSinglePlaceholderAndInterpolatesEmbeddedStrings() {
        String template = """
                {
                  "ids": "${$.nodes.fetch.output.ids}",
                  "count": "${nodes.fetch.output.count}",
                  "meta": "${$.nodes.fetch.output.meta}",
                  "dryRun": "${workflow.input.dryRun}",
                  "amount": "${workflow.input.amount}",
                  "missingField": "${$.nodes.fetch.output.notExists}",
                  "banner": "run=${$.workflow.runId}/key=${workflow.key}/tenant=${workflow.tenantId}/order=${workflow.input.orderId}",
                  "summary": "count=${nodes.fetch.output.count},err=${$.nodes['step-check'].errorCode},miss=${nodes.none.output.x}",
                  "arrayMix": ["${workflow.input.tags}", "first=${workflow.input.tags[0]}", "${nodes.fetch.output.ids[1]}"],
                  "literal": "plain-text"
                }
                """;

        String renderedJson = evaluator.render(template, sampleContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> rendered = (Map<String, Object>) jsonCodec.fromJson(renderedJson, Object.class);

        // 1. 单一占位符精确保留数组、整数、对象、布尔、浮点与 null 原生 JSON 类型
        assertThat(rendered.get("ids")).isInstanceOf(List.class);
        assertThat((List<?>) rendered.get("ids")).hasSize(3);
        assertThat(((Number) ((List<?>) rendered.get("ids")).get(0)).intValue()).isEqualTo(101);
        assertThat(((Number) rendered.get("count")).intValue()).isEqualTo(42);
        assertThat(rendered.get("meta")).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) rendered.get("meta")).get("region")).isEqualTo("shanghai");
        assertThat(rendered.get("dryRun")).isEqualTo(true);
        assertThat(((Number) rendered.get("amount")).doubleValue()).isEqualTo(199.5);
        assertThat(rendered.containsKey("missingField")).isTrue();
        assertThat(rendered.get("missingField")).isNull();

        // 2. 内嵌占位符按文本插值，缺失值变为空串
        assertThat(rendered.get("banner")).isEqualTo("run=run-001/key=order-pipeline/tenant=tenant-a/order=ORD-2026-001");
        assertThat(rendered.get("summary")).isEqualTo("count=42,err=TIMEOUT,miss=");
        assertThat(rendered.get("literal")).isEqualTo("plain-text");

        // 3. 数组内混合单值占位符与内嵌插值
        @SuppressWarnings("unchecked")
        List<Object> arrayMix = (List<Object>) rendered.get("arrayMix");
        assertThat(arrayMix.get(0)).isEqualTo(List.of("vip", "cn-east"));
        assertThat(arrayMix.get(1)).isEqualTo("first=vip");
        assertThat(((Number) arrayMix.get(2)).intValue()).isEqualTo(102);
    }

    @Test
    void rejectsMalformedPlaceholdersAndInvalidPaths() {
        WorkflowEvaluationContext ctx = sampleContext();

        assertThatThrownBy(() -> evaluator.render("{\"a\":\"${workflow.input.unclosed\"}", ctx))
                .isInstanceOf(JobValidationException.class)
                .extracting(ex -> ((JobValidationException) ex).errorCode())
                .isEqualTo(JobValidationException.CODE_WORKFLOW_PARAM_TEMPLATE_ERROR);

        assertThatThrownBy(() -> evaluator.render("{\"a\":\"${   }\"}", ctx))
                .isInstanceOf(JobValidationException.class)
                .extracting(ex -> ((JobValidationException) ex).errorCode())
                .isEqualTo(JobValidationException.CODE_WORKFLOW_PARAM_TEMPLATE_ERROR);

        assertThatThrownBy(() -> evaluator.render("{\"a\":\"${$..recursive}\"}", ctx))
                .isInstanceOf(JobValidationException.class)
                .extracting(ex -> ((JobValidationException) ex).errorCode())
                .isEqualTo(JobValidationException.CODE_WORKFLOW_PARAM_TEMPLATE_ERROR);

        assertThatThrownBy(() -> evaluator.validateTemplate("{not-valid-json"))
                .isInstanceOf(JobValidationException.class)
                .extracting(ex -> ((JobValidationException) ex).errorCode())
                .isEqualTo(JobValidationException.CODE_WORKFLOW_PARAM_TEMPLATE_ERROR);
    }
}
