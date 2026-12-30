package io.github.atengk.job.core.workflow;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.http.DeterministicJsonPath;
import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.WorkflowEvaluationContext;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * {@code WorkflowDag} 内置零反射、零外部依赖的结构化 JSON 条件树求值器（{@link ConditionExpressionType#RULE_TREE}）。
 *
 * <p>支持的语法契约：</p>
 * <ul>
 *   <li>逻辑组合节点：{@code {"all": [...]}}（全部为真）、{@code {"any": [...]}}（任一为真）、
 *       {@code {"not": {...}}}（取反）；</li>
 *   <li>叶子断言节点：{@code {"path": "$.nodes.step1.output.code", "op": "==", "value": 200}}
 *       （路径省略 {@code $.} 前缀时自动按 {@code $.} 归一化，基于 {@link DeterministicJsonPath} 安全求值）；</li>
 *   <li>算子全集：{@code ==}、{@code !=}、{@code >}、{@code >=}、{@code <}、{@code <=}、
 *       {@code in}、{@code contains}、{@code regex}、{@code exists}、{@code isNull}。</li>
 * </ul>
 *
 * <p>强制实施最大嵌套深度（16 层）、最大节点数（256 个）与正则长度上限（512 字符）防 DoS 护栏。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class RuleTreeConditionEvaluator implements WorkflowConditionEvaluator {

    public static final int MAX_DEPTH = 16;
    public static final int MAX_RULE_NODES = 256;
    private static final int MAX_REGEX_LENGTH = 512;

    private static final Set<String> SUPPORTED_OPERATORS = Set.of(
            "==", "!=", ">", ">=", "<", "<=", "in", "contains", "regex", "exists", "isNull"
    );

    private static final Set<String> COMBINATOR_KEYS = Set.of("all", "any", "not");

    private final JobJsonCodec jsonCodec;

    public RuleTreeConditionEvaluator() {
        this(new DefaultJobJsonCodec());
    }

    public RuleTreeConditionEvaluator(JobJsonCodec jsonCodec) {
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
    }

    @Override
    public ConditionExpressionType supportedType() {
        return ConditionExpressionType.RULE_TREE;
    }

    @Override
    public void validate(String expression) {
        Object parsed = parseRuleTreeObject(expression);
        int[] nodeCounter = new int[]{0};
        validateNode(parsed, 1, nodeCounter);
    }

    @Override
    public boolean evaluate(String expression, WorkflowEvaluationContext context) {
        Objects.requireNonNull(context, "context 不能为空");
        Object parsed = parseRuleTreeObject(expression);
        int[] nodeCounter = new int[]{0};
        validateNode(parsed, 1, nodeCounter);
        Map<String, Object> rootMap = context.toRootMap();
        return evaluateNode(parsed, rootMap);
    }

    // ===== 1. 静态语法与安全护栏校验 =====

    private Object parseRuleTreeObject(String expression) {
        String trimmed = JobInputValidator.trimToNull(expression);
        if (trimmed == null) {
            throw invalidCondition("RULE_TREE 条件表达式不能为空");
        }
        JobInputValidator.requireWithinLength(trimmed, "expression", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        Object parsed;
        try {
            parsed = jsonCodec.fromJson(trimmed, Object.class);
        } catch (RuntimeException ex) {
            throw invalidCondition("RULE_TREE 条件表达式不是合法 JSON: " + ex.getMessage(), ex);
        }
        if (!(parsed instanceof Map<?, ?>)) {
            throw invalidCondition("RULE_TREE 条件表达式根节点必须为 JSON 对象");
        }
        return parsed;
    }

    private void validateNode(Object node, int depth, int[] nodeCounter) {
        if (depth > MAX_DEPTH) {
            throw invalidCondition("RULE_TREE 条件树嵌套深度超出上限 " + MAX_DEPTH);
        }
        if (++nodeCounter[0] > MAX_RULE_NODES) {
            throw invalidCondition("RULE_TREE 条件树总节点数超出上限 " + MAX_RULE_NODES);
        }
        if (!(node instanceof Map<?, ?> rawMap)) {
            throw invalidCondition("RULE_TREE 条件节点必须为 JSON 对象");
        }

        int combinatorCount = 0;
        String activeCombinator = null;
        for (String key : COMBINATOR_KEYS) {
            if (rawMap.containsKey(key)) {
                combinatorCount++;
                activeCombinator = key;
            }
        }
        boolean hasLeafKeys = rawMap.containsKey("path") || rawMap.containsKey("op") || rawMap.containsKey("value");

        if (combinatorCount > 1) {
            throw invalidCondition("RULE_TREE 同一节点只能包含 all/any/not 中的一种逻辑组合键");
        }
        if (combinatorCount == 1) {
            if (hasLeafKeys || rawMap.size() != 1) {
                throw invalidCondition("RULE_TREE 逻辑组合节点 [" + activeCombinator + "] 不允许混杂其他字段");
            }
            Object child = rawMap.get(activeCombinator);
            if ("not".equals(activeCombinator)) {
                if (!(child instanceof Map<?, ?>)) {
                    throw invalidCondition("RULE_TREE not 组合键的值必须为单个 JSON 条件对象");
                }
                validateNode(child, depth + 1, nodeCounter);
            } else {
                if (!(child instanceof List<?> list) || list.isEmpty()) {
                    throw invalidCondition("RULE_TREE " + activeCombinator + " 组合键的值必须为非空条件数组");
                }
                for (Object item : list) {
                    validateNode(item, depth + 1, nodeCounter);
                }
            }
            return;
        }

        validateLeafNode(rawMap);
    }

    private void validateLeafNode(Map<?, ?> leaf) {
        Object rawPath = leaf.get("path");
        if (!(rawPath instanceof String pathStr) || pathStr.isBlank()) {
            throw invalidCondition("RULE_TREE 叶子条件缺少非空 path 字段");
        }
        String normalizedPath = normalizePath(pathStr);
        try {
            DeterministicJsonPath.compile(normalizedPath);
        } catch (IllegalArgumentException ex) {
            throw invalidCondition("RULE_TREE path 语法非法 [" + pathStr + "]: " + ex.getMessage(), ex);
        }

        Object rawOp = leaf.get("op");
        if (!(rawOp instanceof String opStr) || opStr.isBlank()) {
            throw invalidCondition("RULE_TREE 叶子条件缺少非空 op 算子字段");
        }
        String op = opStr.trim();
        if (!SUPPORTED_OPERATORS.contains(op)) {
            throw invalidCondition("RULE_TREE 不支持的条件算子: " + op);
        }

        Object value = leaf.get("value");
        switch (op) {
            case "in" -> {
                if (!(value instanceof List<?>)) {
                    throw invalidCondition("RULE_TREE in 算子的 value 必须为 JSON 数组");
                }
            }
            case "regex" -> {
                if (!(value instanceof String patternStr) || patternStr.isEmpty()) {
                    throw invalidCondition("RULE_TREE regex 算子的 value 必须为非空字符串");
                }
                if (patternStr.length() > MAX_REGEX_LENGTH) {
                    throw invalidCondition("RULE_TREE regex 表达式长度超过上限 " + MAX_REGEX_LENGTH);
                }
                try {
                    Pattern.compile(patternStr);
                } catch (PatternSyntaxException ex) {
                    throw invalidCondition("RULE_TREE regex 正则语法非法: " + ex.getMessage(), ex);
                }
            }
            case "exists", "isNull" -> {
                if (value != null && !(value instanceof Boolean)) {
                    throw invalidCondition("RULE_TREE " + op + " 算子的可选 value 必须为布尔值");
                }
            }
            case ">", ">=", "<", "<=" -> {
                if (value == null || (!(value instanceof Number) && !(value instanceof String))) {
                    throw invalidCondition("RULE_TREE 比较算子 [" + op + "] 的 value 必须为数字或字符串");
                }
            }
            case "contains" -> {
                if (value == null) {
                    throw invalidCondition("RULE_TREE contains 算子的 value 不能为空");
                }
            }
            default -> {
                // == / != 允许任意 JSON 值（含 null）
            }
        }
    }

    // ===== 2. 纯确定性条件树求值 =====

    private boolean evaluateNode(Object node, Map<String, Object> rootMap) {
        Map<?, ?> rawMap = (Map<?, ?>) node;
        if (rawMap.containsKey("all")) {
            List<?> children = (List<?>) rawMap.get("all");
            for (Object child : children) {
                if (!evaluateNode(child, rootMap)) {
                    return false;
                }
            }
            return true;
        }
        if (rawMap.containsKey("any")) {
            List<?> children = (List<?>) rawMap.get("any");
            for (Object child : children) {
                if (evaluateNode(child, rootMap)) {
                    return true;
                }
            }
            return false;
        }
        if (rawMap.containsKey("not")) {
            return !evaluateNode(rawMap.get("not"), rootMap);
        }
        return evaluateLeaf(rawMap, rootMap);
    }

    private boolean evaluateLeaf(Map<?, ?> leaf, Map<String, Object> rootMap) {
        String normalizedPath = normalizePath((String) leaf.get("path"));
        String op = ((String) leaf.get("op")).trim();
        Object expected = leaf.get("value");

        DeterministicJsonPath.EvaluationResult eval = DeterministicJsonPath.evaluate(rootMap, normalizedPath);
        boolean found = eval.exists();
        Object actual = eval.wildcard() ? eval.values() : eval.singleValue();

        return switch (op) {
            case "exists" -> {
                boolean expectExists = !(expected instanceof Boolean b) || b;
                yield found == expectExists;
            }
            case "isNull" -> {
                boolean expectNull = !(expected instanceof Boolean b) || b;
                boolean actualNull = !found || actual == null;
                yield actualNull == expectNull;
            }
            case "==" -> found && valuesEqual(actual, expected);
            case "!=" -> !found || !valuesEqual(actual, expected);
            case ">" -> {
                Integer cmp = compareValues(actual, expected);
                yield found && cmp != null && cmp > 0;
            }
            case ">=" -> {
                Integer cmp = compareValues(actual, expected);
                yield found && cmp != null && cmp >= 0;
            }
            case "<" -> {
                Integer cmp = compareValues(actual, expected);
                yield found && cmp != null && cmp < 0;
            }
            case "<=" -> {
                Integer cmp = compareValues(actual, expected);
                yield found && cmp != null && cmp <= 0;
            }
            case "in" -> {
                if (!found || !(expected instanceof List<?> candidates)) {
                    yield false;
                }
                for (Object item : candidates) {
                    if (valuesEqual(actual, item)) {
                        yield true;
                    }
                }
                yield false;
            }
            case "contains" -> found && evaluateContains(actual, expected);
            case "regex" -> found && actual != null
                    && Pattern.compile((String) expected).matcher(String.valueOf(actual)).find();
            default -> false;
        };
    }

    private static boolean evaluateContains(Object actual, Object expected) {
        if (actual == null || expected == null) {
            return false;
        }
        if (actual instanceof String str) {
            return str.contains(String.valueOf(expected));
        }
        if (actual instanceof Collection<?> col) {
            for (Object elem : col) {
                if (valuesEqual(elem, expected)) {
                    return true;
                }
            }
            return false;
        }
        if (actual instanceof Map<?, ?> map) {
            return map.containsKey(String.valueOf(expected));
        }
        return false;
    }

    private static boolean valuesEqual(Object left, Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (left instanceof Number lNum && right instanceof Number rNum) {
            BigDecimal lDec = toBigDecimal(lNum);
            BigDecimal rDec = toBigDecimal(rNum);
            return lDec != null && rDec != null && lDec.compareTo(rDec) == 0;
        }
        return Objects.equals(left, right);
    }

    private static Integer compareValues(Object actual, Object expected) {
        if (actual == null || expected == null) {
            return null;
        }
        if (actual instanceof Number aNum && expected instanceof Number eNum) {
            BigDecimal aDec = toBigDecimal(aNum);
            BigDecimal eDec = toBigDecimal(eNum);
            if (aDec != null && eDec != null) {
                return aDec.compareTo(eDec);
            }
        }
        if (actual instanceof String aStr && expected instanceof String eStr) {
            return aStr.compareTo(eStr);
        }
        return null;
    }

    /**
     * 安全归一化路径：省略 {@code $} 前缀时自动补全 {@code $.}，兼容 {@code nodes.a.output.x} 与 {@code $.nodes.a.output.x}。
     */
    public static String normalizePath(String rawPath) {
        String trimmed = rawPath.trim();
        if (trimmed.startsWith("$")) {
            return trimmed;
        }
        if (trimmed.startsWith("[")) {
            return "$" + trimmed;
        }
        return "$." + trimmed;
    }

    private static BigDecimal toBigDecimal(Number number) {
        if (number instanceof BigDecimal bd) {
            return bd;
        }
        if (number instanceof Integer || number instanceof Long || number instanceof Short || number instanceof Byte) {
            return BigDecimal.valueOf(number.longValue());
        }
        double d = number.doubleValue();
        if (!Double.isFinite(d)) {
            return null;
        }
        return BigDecimal.valueOf(d);
    }

    private static JobValidationException invalidCondition(String message) {
        return new JobValidationException(JobValidationException.CODE_WORKFLOW_INVALID_CONDITION, message);
    }

    private static JobValidationException invalidCondition(String message, Throwable cause) {
        return new JobValidationException(JobValidationException.CODE_WORKFLOW_INVALID_CONDITION, message, cause);
    }
}
