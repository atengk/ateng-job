package io.github.atengk.job.core.workflow;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.http.DeterministicJsonPath;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.WorkflowEvaluationContext;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@code WorkflowRun} 下游 {@code TASK} 节点的零反射声明式 {@code ${...}} 入参模板求值器。
 *
 * <p>严格复用内核 {@link DeterministicJsonPath}，面向只读上下文（{@code workflow.*} 与
 * {@code nodes.<nodeId>.*}）提供双模式解析：</p>
 * <ul>
 *   <li><strong>整体单一占位符保留原生 JSON 类型</strong>：当某个 JSON 字符串值整体恰好为单个
 *       {@code "${...}"}（如 {@code "${$.nodes.fetch.output.ids}"} 或 {@code "${workflow.input.count}"}）时，
 *       保留求值得到的原生对象/数组/数字/布尔/空值类型，绝不强转成字符串；</li>
 *   <li><strong>内嵌文本插值</strong>：当字符串中包含周边字面量或多个占位符（如
 *       {@code "order-${workflow.input.orderId}-${nodes.step1.output.code}"}）时，按文本拼接插值
 *       （缺失或 {@code null} 替换为空串，复杂对象/数组序列化为紧凑 JSON）。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class WorkflowParamTemplateEvaluator {

    public static final int MAX_DEPTH = 32;

    private final JobJsonCodec jsonCodec;

    public WorkflowParamTemplateEvaluator() {
        this(new DefaultJobJsonCodec());
    }

    public WorkflowParamTemplateEvaluator(JobJsonCodec jsonCodec) {
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
    }

    /**
     * 静态校验入参模板 JSON 及其内全部 {@code ${...}} 占位符的 JSONPath 语法合法性。
     *
     * @param paramsTemplate 原始入参模板 JSON（为空或空白直接放行）
     * @throws JobValidationException JSON 格式错误、占位符未闭合或路径语法非法时抛出
     */
    public void validateTemplate(String paramsTemplate) {
        String trimmed = JobInputValidator.trimToNull(paramsTemplate);
        if (trimmed == null) {
            return;
        }
        JobInputValidator.requireWithinLength(trimmed, "paramsTemplate", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        Object parsed = parseJsonTemplate(trimmed);
        validateValue(parsed, 1);
    }

    /**
     * 在给定只读上下文下渲染 {@code paramsTemplate} 并输出可直接注入 {@code JobExecution.params_snapshot}
     * 的规范 JSON 文本。
     *
     * @param paramsTemplate 节点级入参模板 JSON；为空或空白时返回 {@code null}
     * @param context        统一只读上下文
     * @return 渲染后的 JSON 字符串（若模板为空返回 {@code null}）
     */
    public String render(String paramsTemplate, WorkflowEvaluationContext context) {
        Objects.requireNonNull(context, "context 不能为空");
        String trimmed = JobInputValidator.trimToNull(paramsTemplate);
        if (trimmed == null) {
            return null;
        }
        JobInputValidator.requireWithinLength(trimmed, "paramsTemplate", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        Object parsed = parseJsonTemplate(trimmed);
        Map<String, Object> rootMap = context.toRootMap();
        Object rendered = renderValue(parsed, rootMap, 1);
        String renderedJson = jsonCodec.toJson(rendered);
        JobInputValidator.requireWithinLength(
                renderedJson, "paramsSnapshot", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        return renderedJson;
    }

    // ===== 1. JSON 树递归校验与渲染 =====

    private Object parseJsonTemplate(String json) {
        try {
            return jsonCodec.fromJson(json, Object.class);
        } catch (RuntimeException ex) {
            throw templateError("paramsTemplate 不是合法 JSON: " + ex.getMessage(), ex);
        }
    }

    private void validateValue(Object value, int depth) {
        if (depth > MAX_DEPTH) {
            throw templateError("paramsTemplate 嵌套深度超过安全上限 " + MAX_DEPTH);
        }
        if (value instanceof String str) {
            validateStringPlaceholders(str);
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (Object entryValue : map.values()) {
                validateValue(entryValue, depth + 1);
            }
            return;
        }
        if (value instanceof List<?> list) {
            for (Object elem : list) {
                validateValue(elem, depth + 1);
            }
        }
    }

    private Object renderValue(Object value, Map<String, Object> rootMap, int depth) {
        if (depth > MAX_DEPTH) {
            throw templateError("paramsTemplate 嵌套深度超过安全上限 " + MAX_DEPTH);
        }
        if (value instanceof String str) {
            return renderString(str, rootMap);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>(map.size() * 2);
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                result.put(key, renderValue(entry.getValue(), rootMap, depth + 1));
            }
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>(list.size());
            for (Object elem : list) {
                result.add(renderValue(elem, rootMap, depth + 1));
            }
            return result;
        }
        return value;
    }

    // ===== 2. ${...} 占位符词法扫描与双模式求值 =====

    private void validateStringPlaceholders(String text) {
        if (text.indexOf("${") < 0) {
            return;
        }
        int len = text.length();
        int pos = 0;
        while (pos < len) {
            int start = text.indexOf("${", pos);
            if (start < 0) {
                return;
            }
            int end = findPlaceholderEnd(text, start + 2);
            if (end < 0) {
                throw templateError("paramsTemplate 存在未闭合的占位符: " + text);
            }
            String expr = text.substring(start + 2, end).trim();
            compileExpressionPath(expr);
            pos = end + 1;
        }
    }

    private Object renderString(String text, Map<String, Object> rootMap) {
        int firstStart = text.indexOf("${");
        if (firstStart < 0) {
            return text;
        }
        int firstEnd = findPlaceholderEnd(text, firstStart + 2);
        if (firstEnd < 0) {
            throw templateError("paramsTemplate 存在未闭合的占位符: " + text);
        }
        // 模式一：整体单一占位符（"${...}" 前后无任何字符），完整保留原始 JSON 复杂类型或标量类型
        if (firstStart == 0 && firstEnd == text.length() - 1) {
            String expr = text.substring(2, firstEnd).trim();
            DeterministicJsonPath.EvaluationResult eval = evaluatePath(expr, rootMap);
            if (!eval.exists()) {
                return null;
            }
            return eval.wildcard() ? eval.values() : eval.singleValue();
        }

        // 模式二：内嵌文本或多占位符插值，按文本拼接（缺失或 null 视为空串）
        StringBuilder sb = new StringBuilder(text.length() + 32);
        int pos = 0;
        int len = text.length();
        while (pos < len) {
            int start = text.indexOf("${", pos);
            if (start < 0) {
                sb.append(text, pos, len);
                break;
            }
            sb.append(text, pos, start);
            int end = findPlaceholderEnd(text, start + 2);
            if (end < 0) {
                throw templateError("paramsTemplate 存在未闭合的占位符: " + text);
            }
            String expr = text.substring(start + 2, end).trim();
            DeterministicJsonPath.EvaluationResult eval = evaluatePath(expr, rootMap);
            if (eval.exists()) {
                Object resolved = eval.wildcard() ? eval.values() : eval.singleValue();
                sb.append(formatInterpolatedValue(resolved));
            }
            pos = end + 1;
        }
        return sb.toString();
    }

    private DeterministicJsonPath.EvaluationResult evaluatePath(String expr, Map<String, Object> rootMap) {
        DeterministicJsonPath.CompiledPath compiled = compileExpressionPath(expr);
        return DeterministicJsonPath.evaluate(rootMap, compiled);
    }

    private static DeterministicJsonPath.CompiledPath compileExpressionPath(String expr) {
        if (expr == null || expr.isBlank()) {
            throw templateError("paramsTemplate 占位符 ${...} 内部路径不能为空");
        }
        String normalized = RuleTreeConditionEvaluator.normalizePath(expr);
        try {
            return DeterministicJsonPath.compile(normalized);
        } catch (IllegalArgumentException ex) {
            throw templateError("paramsTemplate 占位符路径语法非法 [" + expr + "]: " + ex.getMessage(), ex);
        }
    }

    /**
     * 扫描占位符结束符 {@code '}'}，正确跳过单引号/双引号字面量内部的 {@code '}'} 避免带特殊键名的路径提前截断。
     */
    private static int findPlaceholderEnd(String text, int fromIndex) {
        int len = text.length();
        char activeQuote = 0;
        for (int i = fromIndex; i < len; i++) {
            char c = text.charAt(i);
            if (activeQuote != 0) {
                if (c == '\\' && i + 1 < len) {
                    i++;
                    continue;
                }
                if (c == activeQuote) {
                    activeQuote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                activeQuote = c;
            } else if (c == '}') {
                return i;
            }
        }
        return -1;
    }

    private String formatInterpolatedValue(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        return jsonCodec.toJson(value);
    }

    private static JobValidationException templateError(String message) {
        return new JobValidationException(JobValidationException.CODE_WORKFLOW_PARAM_TEMPLATE_ERROR, message);
    }

    private static JobValidationException templateError(String message, Throwable cause) {
        return new JobValidationException(JobValidationException.CODE_WORKFLOW_PARAM_TEMPLATE_ERROR, message, cause);
    }
}
