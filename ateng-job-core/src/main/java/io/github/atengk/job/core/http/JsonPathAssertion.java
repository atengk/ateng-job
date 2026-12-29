package io.github.atengk.job.core.http;

/**
 * 单条确定性 JSONPath 断言规则定义。
 *
 * @param path     确定性 JSONPath 表达式（支持 {@code $}、{@code .a.b}、{@code [0]}、{@code [*]}、{@code .length()}）
 * @param operator 断言操作符（{@code ==}、{@code !=}、{@code >}、{@code >=}、{@code <}、{@code <=}、
 *                 {@code contains}、{@code regex}、{@code exists}、{@code notNull}）
 * @param expected 期望值；{@code exists} / {@code notNull} 可留空（{@code null}）
 * @author Ateng
 * @since 2026-12-29
 */
public record JsonPathAssertion(
        String path,
        String operator,
        Object expected
) {

    /**
     * 快捷构造一条带期望值的断言规则。
     *
     * @param path     JSONPath 路径
     * @param operator 操作符
     * @param expected 期望值
     * @return 断言规则实例
     */
    public static JsonPathAssertion of(String path, String operator, Object expected) {
        return new JsonPathAssertion(path, operator, expected);
    }

    /**
     * 快捷构造一条带枚举操作符的断言规则。
     *
     * @param path     JSONPath 路径
     * @param operator 操作符枚举
     * @param expected 期望值
     * @return 断言规则实例
     */
    public static JsonPathAssertion of(String path, JsonPathOperator operator, Object expected) {
        return new JsonPathAssertion(path, operator == null ? null : operator.symbol(), expected);
    }

    /**
     * 快捷构造存在性断言（{@code exists}）。
     *
     * @param path JSONPath 路径
     * @return 断言规则实例
     */
    public static JsonPathAssertion exists(String path) {
        return new JsonPathAssertion(path, JsonPathOperator.EXISTS.symbol(), true);
    }

    /**
     * 快捷构造非空值断言（{@code notNull}）。
     *
     * @param path JSONPath 路径
     * @return 断言规则实例
     */
    public static JsonPathAssertion notNull(String path) {
        return new JsonPathAssertion(path, JsonPathOperator.NOT_NULL.symbol(), null);
    }
}
