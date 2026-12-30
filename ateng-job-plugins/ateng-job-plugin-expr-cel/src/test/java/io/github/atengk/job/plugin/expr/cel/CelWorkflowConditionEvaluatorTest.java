package io.github.atengk.job.plugin.expr.cel;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.model.WorkflowEvaluationContext;
import io.github.atengk.job.core.model.WorkflowNodeSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 工作流条件引擎单元测试（测试金字塔接缝 3）：{@link CelWorkflowConditionEvaluator}
 * 复杂表达式求值、有界 LRU 编译缓存、多线程并发安全与纵深沙箱安全护栏验证。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class CelWorkflowConditionEvaluatorTest {

    private static WorkflowEvaluationContext sampleContext() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("region", "cn-east-1");
        input.put("tier", "VIP");
        input.put("priority", 3);
        input.put("discount", new BigDecimal("0.85"));
        input.put("amount", new BigDecimal("1200"));
        input.put("urgent", true);
        input.put("tags", List.of("finance", "batch-2026", "priority-high"));
        input.put("scores", List.of(82, 91, 95));
        input.put("nullableNote", null);

        Map<String, Object> riskOutput = new LinkedHashMap<>();
        riskOutput.put("riskScore", 18.5d);
        riskOutput.put("approved", true);
        riskOutput.put("failedCount", 0);
        riskOutput.put("items", List.of(
                Map.of("sku", "A-100", "qty", 2, "price", 150.5),
                Map.of("sku", "B-200", "qty", 1, "price", 899.0)
        ));

        Map<String, WorkflowNodeSnapshot> nodes = new LinkedHashMap<>();
        nodes.put("riskCheck", new WorkflowNodeSnapshot("riskCheck", "SUCCEEDED", riskOutput, null));
        nodes.put("audit", new WorkflowNodeSnapshot("audit", "FAILED", null, "DOWNSTREAM_TIMEOUT"));

        return new WorkflowEvaluationContext("run-001", "order-settlement", "tenant-a", input, nodes);
    }

    @Test
    void evaluatesComplexBooleanNumericCollectionAndStringExpressions() {
        CelWorkflowConditionEvaluator evaluator = new CelWorkflowConditionEvaluator();
        WorkflowEvaluationContext ctx = sampleContext();

        assertThat(evaluator.supportedType()).isEqualTo(ConditionExpressionType.CEL);

        // 1. 复杂布尔 + 异构数值比较（int64 vs double）+ 显式类型转换算术
        assertThat(evaluator.evaluate(
                "workflow.tenantId == 'tenant-a' && workflow.input.amount > 1000.5 "
                        + "&& double(workflow.input.amount) * workflow.input.discount >= 1000.0 "
                        + "&& nodes.riskCheck.status == 'SUCCEEDED' && nodes.riskCheck.output.riskScore < 20",
                ctx
        )).isTrue();

        assertThat(evaluator.evaluate(
                "workflow.input.priority + 2 == 5 && nodes.riskCheck.output.failedCount == 0 "
                        + "&& !(nodes.riskCheck.output.riskScore >= 50)",
                ctx
        )).isTrue();

        // 2. 字符串函数与 RE2/J 正则匹配
        assertThat(evaluator.evaluate(
                "workflow.input.region.startsWith('cn-') && workflow.input.region.endsWith('-1') "
                        + "&& workflow.key.contains('settlement') && workflow.runId.matches('^run-[0-9]{3}$')",
                ctx
        )).isTrue();

        // 3. 集合运算与推导宏（in / size / all / exists / filter / map）
        assertThat(evaluator.evaluate(
                "'finance' in workflow.input.tags && size(workflow.input.tags) == 3 "
                        + "&& workflow.input.scores.all(s, s >= 80) "
                        + "&& nodes.riskCheck.output.items.exists(it, it.sku.startsWith('B-') && it.price > 500)",
                ctx
        )).isTrue();

        assertThat(evaluator.evaluate(
                "size(nodes.riskCheck.output.items.filter(it, it.qty >= 2)) == 1 "
                        + "&& nodes.riskCheck.output.items.map(it, it.sku).exists(code, code == 'A-100')",
                ctx
        )).isTrue();

        // 4. 空值与失败节点错误码判断 + 动态布尔路径直出
        assertThat(evaluator.evaluate(
                "nodes.riskCheck.errorCode == null && nodes.audit.errorCode == 'DOWNSTREAM_TIMEOUT' "
                        + "&& workflow.input.nullableNote == null && nodes.riskCheck.output.approved",
                ctx
        )).isTrue();

        // 5. 条件不命中返回 false
        assertThat(evaluator.evaluate(
                "workflow.input.tier == 'FREE' || nodes.riskCheck.output.riskScore > 80",
                ctx
        )).isFalse();
    }

    @Test
    void enforcesBoundedLruCompileCacheAndConcurrentEvaluationSafety() throws Exception {
        CelWorkflowConditionEvaluator evaluator = new CelWorkflowConditionEvaluator(
                CelExpressionConfig.builder().maxCompileCacheSize(16).build());
        WorkflowEvaluationContext ctx = sampleContext();

        // validate 不应污染求值期 LRU 缓存
        evaluator.validate("workflow.input.priority == 3");
        assertThat(evaluator.cachedProgramCount()).isZero();

        // 重复求值同一表达式仅占用 1 个缓存槽位
        for (int i = 0; i < 5; i++) {
            assertThat(evaluator.evaluate("workflow.input.priority == 3", ctx)).isTrue();
        }
        assertThat(evaluator.cachedProgramCount()).isEqualTo(1);

        // 真实灌入 40 条互不相同的表达式，触发 LRU 淘汰并精确封顶在 16
        for (int i = 0; i < 40; i++) {
            assertThat(evaluator.evaluate("workflow.input.priority + " + i + " >= " + i, ctx)).isTrue();
        }
        assertThat(evaluator.cachedProgramCount()).isEqualTo(16);

        // 多线程并发冷编译与求值竞争下缓存容量与结果均保持稳定
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int t = 0; t < 32; t++) {
                int idx = t;
                tasks.add(() -> evaluator.evaluate(
                        "workflow.input.priority + " + (idx % 24) + " == " + (3 + (idx % 24)), ctx));
            }
            for (Future<Boolean> future : pool.invokeAll(tasks)) {
                assertThat(future.get()).isTrue();
            }
            assertThat(evaluator.cachedProgramCount()).isEqualTo(16);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rejectsInvalidSyntaxRe2IncompatibilitiesAstLimitsNonBooleanAndOverlengthAtSaveTime() {
        CelWorkflowConditionEvaluator evaluator = new CelWorkflowConditionEvaluator(
                CelExpressionConfig.builder()
                        .maxExpressionLength(128)
                        .maxAstDepth(6)
                        .maxAstNodeCount(24)
                        .maxRegexProgramSize(64)
                        .build());

        // 空表达式
        assertValidationError(() -> evaluator.validate("   "), "不能为空");

        // 语法残缺
        assertValidationError(() -> evaluator.validate("workflow.input.amount =="), "语法或类型校验失败");

        // 非法正则字面量保存期拦截
        assertValidationError(() -> evaluator.validate("workflow.key.matches('[unclosed')"), "沙箱安全限制");

        // Java 合法但 RE2/J 不支持的回溯/前瞻正则在保存期即被拦截（避免保存通过而运行期才炸）
        assertValidationError(
                () -> evaluator.validate("workflow.key.matches('(?=order).*')"),
                "RE2/J"
        );
        assertValidationError(
                () -> evaluator.validate("matches(workflow.key, '(a)\\\\1')"),
                "RE2/J"
        );

        // 超出 maxRegexProgramSize 的高复杂度正则在保存期拦截
        assertValidationError(
                () -> evaluator.validate("workflow.key.matches('a{80}')"),
                "程序规模超出沙箱上限"
        );

        // 静态返回类型非布尔保存期拦截
        assertValidationError(() -> evaluator.validate("1 + 2"), "布尔类型");
        assertValidationError(() -> evaluator.validate("'plain-string'"), "布尔类型");

        // 超长表达式保存期拦截
        String overlong = "workflow.input.priority == 3 && " + "true && ".repeat(20) + "true";
        assertValidationError(() -> evaluator.validate(overlong), "长度超出上限");

        // 超 AST 深度保存期拦截
        assertValidationError(
                () -> evaluator.validate("(((((((workflow.input.priority == 3))))))) || true || true || true || true || true || true"),
                "沙箱安全限制"
        );

        // 超 AST 节点数保存期拦截
        assertValidationError(
                () -> evaluator.validate("1+1+1+1+1+1+1+1+1+1+1+1+1+1+1+1+1+1+1+1+1+1+1+1+1 > 0"),
                "校验失败"
        );
    }

    @Test
    void rejectsUnregisteredFunctionsReflectionUnsafeMapKeysAndHandlesHugeBigDecimalSafely() {
        CelWorkflowConditionEvaluator evaluator = new CelWorkflowConditionEvaluator();
        WorkflowEvaluationContext ctx = sampleContext();

        // 尝试调用未注册外部函数（命令执行/文件读取/网络访问/脚本求值）
        assertValidationError(() -> evaluator.validate("exec('id') == ''"), "校验失败");
        assertValidationError(() -> evaluator.validate("eval('1 + 1') == 2"), "校验失败");
        assertValidationError(() -> evaluator.validate("readFile('/etc/passwd') != ''"), "校验失败");
        assertValidationError(() -> evaluator.validate("httpGet('http://127.0.0.1') != ''"), "校验失败");

        // 尝试访问未声明的系统/环境/Java 反射根对象
        assertValidationError(() -> evaluator.validate("java.lang.Runtime.getRuntime() != null"), "校验失败");
        assertValidationError(() -> evaluator.validate("system.getenv('PATH') != ''"), "校验失败");
        assertValidationError(() -> evaluator.validate("env.SECRET == 'x'"), "校验失败");

        // 尝试经由上下文对象触发 Java 反射方法调用
        assertValidationError(() -> evaluator.validate("workflow.getClass() != null"), "校验失败");
        assertValidationError(() -> evaluator.validate("workflow.input.getClass().getName() != ''"), "校验失败");
        assertValidationError(() -> evaluator.validate("nodes.getClass() != null"), "校验失败");

        // 尝试把 .class 当成属性读取：Map 上仅作普通键值查找，不存在即报错，绝不暴露 java.lang.Class
        assertValidationError(() -> evaluator.evaluate("workflow.class != null", ctx), "求值失败");

        // 运行期返回非布尔动态值必须被拒斥
        assertValidationError(() -> evaluator.evaluate("workflow.input.region", ctx), "布尔类型");

        // 上下文值若混入非纯数据 POJO 对象必须被拒斥
        WorkflowEvaluationContext unsafeValueCtx = new WorkflowEvaluationContext(
                "run-unsafe-val", "wf", "default", Runtime.getRuntime(), Map.of());
        assertValidationError(() -> evaluator.evaluate("workflow.input != null", unsafeValueCtx), "不受支持的对象类型");

        // Map 键若包含非纯标量 POJO 或 null 键同样必须被拒斥（严禁调用任意 POJO 的 toString）
        Map<Object, Object> pojoKeyMap = new HashMap<>();
        pojoKeyMap.put(Runtime.getRuntime(), "evil");
        WorkflowEvaluationContext unsafeKeyCtx = new WorkflowEvaluationContext(
                "run-unsafe-key", "wf", "default", pojoKeyMap, Map.of());
        assertValidationError(() -> evaluator.evaluate("workflow.input != null", unsafeKeyCtx), "不受支持的键类型");

        Map<Object, Object> nullKeyMap = new HashMap<>();
        nullKeyMap.put(null, "v");
        WorkflowEvaluationContext nullKeyCtx = new WorkflowEvaluationContext(
                "run-null-key", "wf", "default", nullKeyMap, Map.of());
        assertValidationError(() -> evaluator.evaluate("workflow.input != null", nullKeyCtx), "null 键");

        // 巨型指数 BigDecimal（如 1e10000000）必须走 O(1) 位数护栏快速转为 double，严禁展开巨型 BigInteger 引发 DoS
        WorkflowEvaluationContext hugeDecimalCtx = new WorkflowEvaluationContext(
                "run-huge-bd", "wf", "default", Map.of("huge", new BigDecimal("1e10000000")), Map.of());
        assertThat(evaluator.evaluate("workflow.input.huge > 1000.0", hugeDecimalCtx)).isTrue();
    }

    @Test
    void enforcesStaticComprehensionNestingAndNonBypassableRuntimeCostAndIterationLimits() {
        // 1. 静态拦截超过 maxComprehensionNesting=2 的 3 层嵌套推导宏（防止 O(N^3) 组合爆炸）
        CelWorkflowConditionEvaluator defaultEvaluator = new CelWorkflowConditionEvaluator();
        assertValidationError(
                () -> defaultEvaluator.validate(
                        "[1,2].all(a, [1,2].all(b, [1,2].all(c, a + b + c > 0)))"),
                "沙箱安全限制"
        );

        List<Integer> largeList = IntStream.range(0, 120).boxed().toList();
        WorkflowEvaluationContext largeCtx = new WorkflowEvaluationContext(
                "run-cost", "cost-wf", "default", Map.of("items", largeList), Map.of());

        // 2. 运行期推导宏累计迭代超限即时中止，且精确边界（50 放行，51 熔断）不可被 || true / && false 静默吸收
        CelWorkflowConditionEvaluator tightIterEvaluator = new CelWorkflowConditionEvaluator(
                CelExpressionConfig.builder()
                        .maxComprehensionIterations(50)
                        .maxEvaluationSteps(100_000)
                        .build());
        WorkflowEvaluationContext exactLimitCtx = new WorkflowEvaluationContext(
                "run-cost-50", "cost-wf", "default",
                Map.of("items", IntStream.range(0, 50).boxed().toList()), Map.of());
        assertThat(tightIterEvaluator.evaluate("workflow.input.items.all(x, x >= 0)", exactLimitCtx)).isTrue();
        assertValidationError(
                () -> tightIterEvaluator.evaluate("workflow.input.items.all(x, x >= 0)", largeCtx),
                "推导迭代次数超出沙箱上限"
        );
        assertValidationError(
                () -> tightIterEvaluator.evaluate("workflow.input.items.all(x, x >= 0) || true", largeCtx),
                "推导迭代次数超出沙箱上限"
        );
        assertValidationError(
                () -> tightIterEvaluator.evaluate("workflow.input.items.all(x, x >= 0) && false", largeCtx),
                "推导迭代次数超出沙箱上限"
        );

        // 3. 运行期总步数/成本上限即时中止，同样穿透 || true / && false 不可绕过
        CelWorkflowConditionEvaluator tightStepEvaluator = new CelWorkflowConditionEvaluator(
                CelExpressionConfig.builder()
                        .maxComprehensionIterations(10_000)
                        .maxEvaluationSteps(30)
                        .build());
        assertValidationError(
                () -> tightStepEvaluator.evaluate("workflow.input.items.all(x, x >= 0)", largeCtx),
                "求值步数/成本超出沙箱上限"
        );
        assertValidationError(
                () -> tightStepEvaluator.evaluate("workflow.input.items.all(x, x >= 0) || true", largeCtx),
                "求值步数/成本超出沙箱上限"
        );
        assertValidationError(
                () -> tightStepEvaluator.evaluate("workflow.input.items.all(x, x >= 0) && false", largeCtx),
                "求值步数/成本超出沙箱上限"
        );
    }

    private static void assertValidationError(Runnable action, String expectedMessageFragment) {
        assertThatThrownBy(action::run)
                .isInstanceOf(JobValidationException.class)
                .satisfies(ex -> {
                    JobValidationException validationEx = (JobValidationException) ex;
                    assertThat(validationEx.errorCode())
                            .isEqualTo(JobValidationException.CODE_WORKFLOW_INVALID_CONDITION);
                    assertThat(validationEx.getMessage()).contains(expectedMessageFragment);
                });
    }
}
