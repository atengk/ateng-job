package io.github.atengk.job.core.http;

import java.util.Locale;

/**
 * 确定性 JSONPath 断言支持的操作符枚举。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public enum JsonPathOperator {

    EQ("=="),
    NE("!="),
    GT(">"),
    GTE(">="),
    LT("<"),
    LTE("<="),
    CONTAINS("contains"),
    REGEX("regex"),
    EXISTS("exists"),
    NOT_NULL("notNull");

    private final String symbol;

    JsonPathOperator(String symbol) {
        this.symbol = symbol;
    }

    /**
     * 获取标准断言操作符符号。
     *
     * @return 操作符符号
     */
    public String symbol() {
        return symbol;
    }

    /**
     * 将符号或枚举名解析为 {@link JsonPathOperator}（大小写不敏感）。
     *
     * @param raw 符号（如 {@code ==}、{@code notNull}）或枚举名（如 {@code EQ}、{@code NOT_NULL}）
     * @return 对应的操作符枚举
     * @throws IllegalArgumentException 操作符为空或不支持时抛出
     */
    public static JsonPathOperator parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("JSONPath 断言操作符不能为空");
        }
        String trimmed = raw.trim();
        for (JsonPathOperator op : values()) {
            if (op.symbol.equalsIgnoreCase(trimmed) || op.name().equalsIgnoreCase(trimmed)) {
                return op;
            }
        }
        String normalized = trimmed.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "not_null", "notnull" -> NOT_NULL;
            case "equals", "eq" -> EQ;
            case "ne", "neq" -> NE;
            default -> throw new IllegalArgumentException(
                    "不支持的 JSONPath 断言操作符: " + raw
                            + "（仅支持 ==, !=, >, >=, <, <=, contains, regex, exists, notNull）");
        };
    }
}
