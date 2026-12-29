package io.github.atengk.job.core.http;

import io.github.atengk.job.core.spi.DefaultJobJsonCodec;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 纯 JDK 17 零第三方依赖的确定性 JSONPath 求值与断言引擎。
 *
 * <p>刻意限定为可预测、无脚本注入风险的确定性语法子集，严禁任意表达式求值（如过滤器脚本与递归深度扫描 {@code ..}）：</p>
 * <ul>
 *   <li>路径语法：根节点 {@code $}、点号属性 {@code .a.b}、引号方括号属性 {@code ['a.b']} / {@code ["a.b"]}、
 *       数组下标 {@code [0]}、数组通配符 {@code [*]}、长度函数 {@code .length()}（支持数组、对象键数与字符串长度）；</li>
 *   <li>断言操作符：{@code ==}、{@code !=}、{@code >}、{@code >=}、{@code <}、{@code <=}、
 *       {@code contains}、{@code regex}、{@code exists}、{@code notNull}。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class DeterministicJsonPath {

    private static final DefaultJobJsonCodec JSON_CODEC = new DefaultJobJsonCodec();
    private static final int MAX_PATH_LENGTH = 512;
    static final int MAX_REGEX_LENGTH = 512;

    private DeterministicJsonPath() {
    }

    // ===== 1. JSON 文档解析与路径编译 =====

    /**
     * 将 JSON 文本解析为标准 Java 树模型（{@link Map}/{@link List}/{@link String}/{@link Number}/{@link Boolean}/{@code null}）。
     *
     * @param json JSON 响应文本
     * @return 解析后的根节点对象
     * @throws IllegalArgumentException 文本为空或不是合法 JSON 时抛出
     */
    public static Object parseJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("JSON 内容为空，无法执行 JSONPath 断言");
        }
        return JSON_CODEC.fromJson(json, Object.class);
    }

    /**
     * 校验确定性 JSONPath 语法并编译为段列表。
     *
     * @param path 路径表达式（必须以 {@code $} 开头）
     * @return 已编译的路径对象
     * @throws IllegalArgumentException 语法非法时抛出
     */
    public static CompiledPath compile(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("JSONPath 表达式不能为空");
        }
        String trimmed = path.trim();
        if (trimmed.length() > MAX_PATH_LENGTH) {
            throw new IllegalArgumentException("JSONPath 表达式长度超过上限 " + MAX_PATH_LENGTH);
        }
        if (trimmed.charAt(0) != '$') {
            throw new IllegalArgumentException("JSONPath 表达式必须以 '$' 开头: " + path);
        }

        List<Segment> segments = new ArrayList<>();
        boolean hasWildcard = false;
        int len = trimmed.length();
        int pos = 1;

        while (pos < len) {
            char c = trimmed.charAt(pos);
            if (c == '.') {
                pos++;
                if (pos >= len) {
                    throw new IllegalArgumentException("JSONPath 点号后缺少属性名: " + path);
                }
                if (trimmed.charAt(pos) == '.') {
                    throw new IllegalArgumentException("确定性 JSONPath 不支持深度扫描 '..': " + path);
                }
                if (trimmed.startsWith("length()", pos)) {
                    int after = pos + "length()".length();
                    if (after < len && trimmed.charAt(after) != '.' && trimmed.charAt(after) != '[') {
                        throw new IllegalArgumentException("'.length()' 后仅允许结束或继续路径段: " + path);
                    }
                    segments.add(new LengthSegment());
                    pos = after;
                    continue;
                }
                int start = pos;
                while (pos < len) {
                    char ch = trimmed.charAt(pos);
                    if (ch == '.' || ch == '[') {
                        break;
                    }
                    if (Character.isWhitespace(ch) || ch == '(' || ch == ')' || ch == ']') {
                        throw new IllegalArgumentException("JSONPath 属性名包含非法字符 '" + ch + "': " + path);
                    }
                    pos++;
                }
                if (pos == start) {
                    throw new IllegalArgumentException("JSONPath 属性名不能为空: " + path);
                }
                segments.add(new PropertySegment(trimmed.substring(start, pos)));
            } else if (c == '[') {
                pos++;
                if (pos >= len) {
                    throw new IllegalArgumentException("JSONPath 方括号未闭合: " + path);
                }
                char next = trimmed.charAt(pos);
                if (next == '*') {
                    pos++;
                    if (pos >= len || trimmed.charAt(pos) != ']') {
                        throw new IllegalArgumentException("JSONPath 通配符必须写作 '[*]': " + path);
                    }
                    pos++;
                    segments.add(new WildcardSegment());
                    hasWildcard = true;
                } else if (next == '\'' || next == '"') {
                    char quote = next;
                    pos++;
                    StringBuilder key = new StringBuilder();
                    boolean closed = false;
                    while (pos < len) {
                        char ch = trimmed.charAt(pos++);
                        if (ch == '\\') {
                            if (pos >= len) {
                                throw new IllegalArgumentException("JSONPath 引号属性转义未闭合: " + path);
                            }
                            key.append(trimmed.charAt(pos++));
                        } else if (ch == quote) {
                            closed = true;
                            break;
                        } else {
                            key.append(ch);
                        }
                    }
                    if (!closed || pos >= len || trimmed.charAt(pos) != ']') {
                        throw new IllegalArgumentException("JSONPath 引号属性方括号未闭合: " + path);
                    }
                    pos++;
                    segments.add(new PropertySegment(key.toString()));
                } else if (Character.isDigit(next)) {
                    int start = pos;
                    while (pos < len && Character.isDigit(trimmed.charAt(pos))) {
                        pos++;
                    }
                    if (pos >= len || trimmed.charAt(pos) != ']') {
                        throw new IllegalArgumentException("JSONPath 数组下标仅允许非负整数并由 ']' 闭合: " + path);
                    }
                    int index;
                    try {
                        index = Integer.parseInt(trimmed.substring(start, pos));
                    } catch (NumberFormatException ex) {
                        throw new IllegalArgumentException("JSONPath 数组下标超出整数范围: " + path, ex);
                    }
                    pos++;
                    segments.add(new IndexSegment(index));
                } else {
                    throw new IllegalArgumentException("确定性 JSONPath 不支持的方括号表达式: " + path);
                }
            } else {
                throw new IllegalArgumentException("JSONPath 在位置 " + pos + " 遇到非法字符 '" + c + "': " + path);
            }
        }

        return new CompiledPath(trimmed, List.copyOf(segments), hasWildcard);
    }

    // ===== 2. 路径求值与断言执行 =====

    /**
     * 对已解析的 JSON 根对象执行路径求值。
     *
     * @param root 已解析的 JSON 根对象
     * @param path JSONPath 路径
     * @return 求值结果（区分路径不存在与值为 {@code null}）
     */
    public static EvaluationResult evaluate(Object root, String path) {
        return evaluate(root, compile(path));
    }

    /**
     * 使用已编译路径对 JSON 根对象求值。
     *
     * @param root         已解析的 JSON 根对象
     * @param compiledPath 已编译路径
     * @return 求值结果
     */
    public static EvaluationResult evaluate(Object root, CompiledPath compiledPath) {
        Objects.requireNonNull(compiledPath, "compiledPath 不能为空");
        List<Object> current = new ArrayList<>(1);
        current.add(root);

        for (Segment segment : compiledPath.segments()) {
            List<Object> next = new ArrayList<>();
            if (segment instanceof PropertySegment prop) {
                for (Object node : current) {
                    if (node instanceof Map<?, ?> map && map.containsKey(prop.name())) {
                        next.add(map.get(prop.name()));
                    }
                }
            } else if (segment instanceof IndexSegment idx) {
                for (Object node : current) {
                    if (node instanceof List<?> list && idx.index() >= 0 && idx.index() < list.size()) {
                        next.add(list.get(idx.index()));
                    }
                }
            } else if (segment instanceof WildcardSegment) {
                for (Object node : current) {
                    if (node instanceof List<?> list) {
                        next.addAll(list);
                    }
                }
            } else if (segment instanceof LengthSegment) {
                for (Object node : current) {
                    if (node instanceof List<?> list) {
                        next.add((long) list.size());
                    } else if (node instanceof Map<?, ?> map) {
                        next.add((long) map.size());
                    } else if (node instanceof String str) {
                        next.add((long) str.length());
                    }
                }
            }
            current = next;
            if (current.isEmpty()) {
                break;
            }
        }
        return new EvaluationResult(compiledPath.hasWildcard(), current);
    }

    /**
     * 针对已解析 JSON 文档执行单条断言规则，返回包含失败路径、期望值与实际值的结构化结果。
     *
     * @param root      已解析的 JSON 根对象
     * @param assertion 断言规则
     * @return 断言结果
     */
    public static AssertionOutcome assertRule(Object root, JsonPathAssertion assertion) {
        Objects.requireNonNull(assertion, "assertion 不能为空");
        CompiledPath compiled = compile(assertion.path());
        JsonPathOperator operator = JsonPathOperator.parse(assertion.operator());
        EvaluationResult result = evaluate(root, compiled);
        return evaluateAssertion(compiled.expression(), operator, assertion.expected(), result);
    }

    /**
     * 针对原始 JSON 文本执行多条断言规则（全部返回，便于输出完整诊断信息）。
     *
     * @param json       JSON 文本
     * @param assertions 断言列表
     * @return 逐条断言结果
     */
    public static List<AssertionOutcome> assertAll(String json, List<JsonPathAssertion> assertions) {
        if (assertions == null || assertions.isEmpty()) {
            return List.of();
        }
        Object root = parseJson(json);
        List<AssertionOutcome> outcomes = new ArrayList<>(assertions.size());
        for (JsonPathAssertion assertion : assertions) {
            outcomes.add(assertRule(root, assertion));
        }
        return outcomes;
    }

    private static AssertionOutcome evaluateAssertion(String path,
                                                      JsonPathOperator operator,
                                                      Object expected,
                                                      EvaluationResult result) {
        String expectedDisplay = formatExpected(operator, expected);
        String actualDisplay = formatActual(result);

        if (operator == JsonPathOperator.EXISTS) {
            boolean wantExists = parseExpectedBoolean(expected, true);
            boolean exists = result.exists();
            boolean passed = exists == wantExists;
            return buildOutcome(passed, path, operator, expectedDisplay, actualDisplay,
                    passed ? null : (wantExists ? "路径不存在" : "期望路径不存在，但实际存在值"));
        }

        if (!result.exists()) {
            return buildOutcome(false, path, operator, expectedDisplay, actualDisplay, "目标路径不存在或无匹配元素");
        }

        if (operator == JsonPathOperator.NOT_NULL) {
            boolean passed = true;
            for (Object val : result.values()) {
                if (val == null) {
                    passed = false;
                    break;
                }
            }
            return buildOutcome(passed, path, operator, expectedDisplay, actualDisplay,
                    passed ? null : "匹配值包含 null");
        }

        if (operator == JsonPathOperator.EQ) {
            boolean passed = matchesEquality(result, expected);
            return buildOutcome(passed, path, operator, expectedDisplay, actualDisplay,
                    passed ? null : "实际值与期望值不相等");
        }

        if (operator == JsonPathOperator.NE) {
            boolean passed = matchesNotEqual(result, expected);
            return buildOutcome(passed, path, operator, expectedDisplay, actualDisplay,
                    passed ? null : "实际值命中了禁止相等的值");
        }

        if (operator == JsonPathOperator.CONTAINS) {
            boolean passed = matchesContains(result, expected);
            return buildOutcome(passed, path, operator, expectedDisplay, actualDisplay,
                    passed ? null : "实际值不包含期望内容");
        }

        if (operator == JsonPathOperator.REGEX) {
            if (!(expected instanceof String regexText)) {
                return buildOutcome(false, path, operator, expectedDisplay, actualDisplay,
                        "regex 操作符要求期望值为字符串正则表达式");
            }
            if (regexText.length() > MAX_REGEX_LENGTH) {
                return buildOutcome(false, path, operator, expectedDisplay, actualDisplay,
                        "正则表达式长度超过安全上限 " + MAX_REGEX_LENGTH);
            }
            Pattern pattern;
            try {
                pattern = Pattern.compile(regexText);
            } catch (PatternSyntaxException ex) {
                return buildOutcome(false, path, operator, expectedDisplay, actualDisplay,
                        "正则表达式语法非法: " + ex.getDescription());
            }
            boolean passed = true;
            for (Object val : result.values()) {
                if (val == null || !pattern.matcher(String.valueOf(val)).find()) {
                    passed = false;
                    break;
                }
            }
            return buildOutcome(passed, path, operator, expectedDisplay, actualDisplay,
                    passed ? null : "实际值未匹配正则表达式");
        }

        // 数值比较操作符：>, >=, <, <=
        BigDecimal expectedNum = toBigDecimal(expected, true);
        if (expectedNum == null) {
            return buildOutcome(false, path, operator, expectedDisplay, actualDisplay,
                    "比较操作符 '" + operator.symbol() + "' 要求期望值为合法数字");
        }
        for (Object val : result.values()) {
            BigDecimal actualNum = toBigDecimal(val, false);
            if (actualNum == null) {
                return buildOutcome(false, path, operator, expectedDisplay, actualDisplay,
                        "实际值不是数值类型，无法执行 '" + operator.symbol() + "' 比较");
            }
            int cmp = actualNum.compareTo(expectedNum);
            boolean satisfied = switch (operator) {
                case GT -> cmp > 0;
                case GTE -> cmp >= 0;
                case LT -> cmp < 0;
                case LTE -> cmp <= 0;
                default -> false;
            };
            if (!satisfied) {
                return buildOutcome(false, path, operator, expectedDisplay, actualDisplay,
                        "数值比较未满足条件");
            }
        }
        return buildOutcome(true, path, operator, expectedDisplay, actualDisplay, null);
    }

    // ===== 3. 比较与格式化辅助 =====

    private static boolean matchesEquality(EvaluationResult result, Object expected) {
        if (result.wildcard()) {
            if (expected instanceof List<?> expectedList) {
                return valuesEqual(result.values(), expectedList);
            }
            for (Object val : result.values()) {
                if (!valuesEqual(val, expected)) {
                    return false;
                }
            }
            return true;
        }
        return valuesEqual(result.singleValue(), expected);
    }

    private static boolean matchesNotEqual(EvaluationResult result, Object expected) {
        if (result.wildcard()) {
            if (expected instanceof List<?> expectedList) {
                return !valuesEqual(result.values(), expectedList);
            }
            for (Object val : result.values()) {
                if (valuesEqual(val, expected)) {
                    return false;
                }
            }
            return true;
        }
        return !valuesEqual(result.singleValue(), expected);
    }

    private static boolean matchesContains(EvaluationResult result, Object expected) {
        if (!result.wildcard()) {
            return singleContains(result.singleValue(), expected);
        }
        // 通配符集合语义：既支持集合元素命中（如 $.tags[*] contains "prod"），也支持全部元素的子串/成员包含
        for (Object val : result.values()) {
            if (valuesEqual(val, expected)) {
                return true;
            }
        }
        for (Object val : result.values()) {
            if (!singleContains(val, expected)) {
                return false;
            }
        }
        return true;
    }

    private static boolean singleContains(Object actual, Object expected) {
        if (actual == null) {
            return false;
        }
        if (actual instanceof String str) {
            return expected != null && str.contains(String.valueOf(expected));
        }
        if (actual instanceof List<?> list) {
            for (Object item : list) {
                if (valuesEqual(item, expected)) {
                    return true;
                }
            }
            return false;
        }
        if (actual instanceof Map<?, ?> map) {
            if (expected == null) {
                return false;
            }
            return map.containsKey(String.valueOf(expected));
        }
        return false;
    }

    static boolean valuesEqual(Object left, Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (left instanceof Number ln && right instanceof Number rn) {
            BigDecimal lb = toBigDecimal(ln, false);
            BigDecimal rb = toBigDecimal(rn, false);
            return lb != null && rb != null && lb.compareTo(rb) == 0;
        }
        if (left instanceof List<?> ll && right instanceof List<?> rl) {
            if (ll.size() != rl.size()) {
                return false;
            }
            for (int i = 0; i < ll.size(); i++) {
                if (!valuesEqual(ll.get(i), rl.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (left instanceof Map<?, ?> lm && right instanceof Map<?, ?> rm) {
            if (lm.size() != rm.size()) {
                return false;
            }
            for (Map.Entry<?, ?> entry : lm.entrySet()) {
                if (!rm.containsKey(entry.getKey()) || !valuesEqual(entry.getValue(), rm.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        return Objects.equals(left, right);
    }

    private static BigDecimal toBigDecimal(Object value, boolean allowNumericString) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal bd) {
            return bd;
        }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return BigDecimal.valueOf(((Number) value).longValue());
        }
        if (value instanceof Double d) {
            if (!Double.isFinite(d)) {
                return null;
            }
            return BigDecimal.valueOf(d);
        }
        if (value instanceof Float f) {
            if (!Float.isFinite(f)) {
                return null;
            }
            return BigDecimal.valueOf(f.doubleValue());
        }
        if (value instanceof Number n) {
            try {
                return new BigDecimal(n.toString());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (allowNumericString && value instanceof String str && !str.isBlank()) {
            try {
                return new BigDecimal(str.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean parseExpectedBoolean(Object expected, boolean defaultValue) {
        if (expected == null) {
            return defaultValue;
        }
        if (expected instanceof Boolean b) {
            return b;
        }
        if (expected instanceof String s) {
            if ("true".equalsIgnoreCase(s.trim())) {
                return true;
            }
            if ("false".equalsIgnoreCase(s.trim())) {
                return false;
            }
        }
        return defaultValue;
    }

    private static AssertionOutcome buildOutcome(boolean passed,
                                                 String path,
                                                 JsonPathOperator operator,
                                                 String expectedDisplay,
                                                 String actualDisplay,
                                                 String failureDetail) {
        String message = passed
                ? "断言通过: path=" + path + ", op=" + operator.symbol()
                + ", expected=" + expectedDisplay + ", actual=" + actualDisplay
                : "断言失败（" + failureDetail + "）: path=" + path + ", op=" + operator.symbol()
                + ", expected=" + expectedDisplay + ", actual=" + actualDisplay;
        return new AssertionOutcome(passed, path, operator.symbol(), expectedDisplay, actualDisplay, message);
    }

    private static String formatExpected(JsonPathOperator operator, Object expected) {
        if (operator == JsonPathOperator.NOT_NULL) {
            return "<NOT_NULL>";
        }
        if (operator == JsonPathOperator.EXISTS) {
            return parseExpectedBoolean(expected, true) ? "<EXISTS>" : "<ABSENT>";
        }
        return formatValue(expected);
    }

    private static String formatActual(EvaluationResult result) {
        if (!result.exists()) {
            return "<MISSING>";
        }
        if (result.wildcard()) {
            return formatValue(result.values());
        }
        return formatValue(result.singleValue());
    }

    private static String formatValue(Object value) {
        if (value == null) {
            return "null";
        }
        try {
            String json = JSON_CODEC.toJson(value);
            return json.length() > 160 ? json.substring(0, 160) + "..." : json;
        } catch (RuntimeException ex) {
            String text = String.valueOf(value);
            return text.length() > 160 ? text.substring(0, 160) + "..." : text;
        }
    }

    // ===== 4. 公开数据模型 =====

    private sealed interface Segment permits PropertySegment, IndexSegment, WildcardSegment, LengthSegment {
    }

    private record PropertySegment(String name) implements Segment {
    }

    private record IndexSegment(int index) implements Segment {
    }

    private record WildcardSegment() implements Segment {
    }

    private record LengthSegment() implements Segment {
    }

    /**
     * 已编译的确定性 JSONPath 对象。
     */
    public static final class CompiledPath {
        private final String expression;
        private final List<Segment> segments;
        private final boolean hasWildcard;

        private CompiledPath(String expression, List<Segment> segments, boolean hasWildcard) {
            this.expression = expression;
            this.segments = segments;
            this.hasWildcard = hasWildcard;
        }

        public String expression() {
            return expression;
        }

        public boolean hasWildcard() {
            return hasWildcard;
        }

        List<Segment> segments() {
            return segments;
        }
    }

    /**
     * JSONPath 求值结果快照。
     *
     * @param wildcard 路径中是否包含 {@code [*]} 数组通配符
     * @param values   命中值列表（可包含 {@code null} 元素；列表为空表示路径不存在或未匹配任何元素）
     */
    public record EvaluationResult(boolean wildcard, List<Object> values) {

        public boolean exists() {
            return !values.isEmpty();
        }

        public Object singleValue() {
            return values.isEmpty() ? null : values.get(0);
        }
    }

    /**
     * 单条 JSONPath 断言的结构化执行结果。
     *
     * @param passed          是否通过
     * @param path            JSONPath 字段路径
     * @param operator        断言操作符
     * @param expectedDisplay 期望值展示文本
     * @param actualDisplay   实际值展示文本
     * @param message         可读诊断消息
     */
    public record AssertionOutcome(
            boolean passed,
            String path,
            String operator,
            String expectedDisplay,
            String actualDisplay,
            String message
    ) {
    }
}
