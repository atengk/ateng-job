package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.model.WorkflowEvaluationContext;

/**
 * {@code WorkflowDag} 中 {@code CONDITION} 节点的条件表达式求值 SPI。
 *
 * <p>内核默认提供零反射结构化 JSON 条件树（{@link ConditionExpressionType#RULE_TREE}）实现；
 * 独立插件 {@code ateng-job-plugin-expr-cel} 通过实现本接口并声明 {@link ConditionExpressionType#CEL}
 * 提供沙箱化高级表达式求值能力，绝不向核心层或业务宿主传递引入第三方表达式引擎依赖。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public interface WorkflowConditionEvaluator {

    /**
     * 缺失对应表达式求值插件时的统一结构化错误码。
     */
    String ERROR_CODE_ENGINE_UNAVAILABLE = "EXPRESSION_ENGINE_UNAVAILABLE";

    /**
     * 声明本求值器支持的表达式类型。
     *
     * @return 表达式类型（不能为空）
     */
    ConditionExpressionType supportedType();

    /**
     * 在保存或更新 {@code WorkflowDefinition} 时对条件表达式执行静态语法与结构预校验。
     *
     * @param expression 条件表达式原始文本（{@code RULE_TREE} 为 JSON 文本，{@code CEL} 为表达式源码）
     * @throws io.github.atengk.job.core.exception.JobValidationException 语法、结构或安全规则非法时抛出
     */
    void validate(String expression);

    /**
     * 基于当前 {@code WorkflowRun} 只读上下文执行纯确定性布尔条件求值。
     *
     * <p>实现方严禁执行任何外部网络/磁盘 I/O 或反射调用，并须对表达式求值成本施加严格上限。</p>
     *
     * @param expression 条件表达式原始文本
     * @param context    工作流运行态只读求值上下文
     * @return 命中条件返回 {@code true}，否则返回 {@code false}
     */
    boolean evaluate(String expression, WorkflowEvaluationContext context);
}
