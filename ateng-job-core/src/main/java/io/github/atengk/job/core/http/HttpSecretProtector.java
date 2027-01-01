package io.github.atengk.job.core.http;

import io.github.atengk.job.core.exception.NonRetryableJobException;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code HttpJob} 敏感凭证保护与脱敏工具：提供仅限执行期内存的 {@code ${ENV_VAR}} 占位符解析、
 * 敏感请求头/敏感查询参数自动脱敏（{@code ***}）以及异常/日志明文擦除能力。
 *
 * <p>确保持久化到数据库的 {@code JobDefinition}、{@code params_snapshot}、执行日志与异常堆栈
 * 在任何场景下均不泄露解析后的环境变量明文凭证。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class HttpSecretProtector {

    /**
     * 敏感信息统一脱敏占位文本。
     */
    public static final String REDACTED = "***";

    /**
     * 默认允许 {@code HttpJob} 解析的受控环境变量命名空间前缀（Fail-Closed，隔离宿主数据库密码与根令牌）。
     */
    public static final String DEFAULT_ALLOWED_ENV_PREFIX = "ATENG_JOB_HTTP_SECRET_";

    /**
     * 默认环境变量白名单前缀列表。
     */
    public static final List<String> DEFAULT_ALLOWED_ENV_PREFIXES = List.of(DEFAULT_ALLOWED_ENV_PREFIX);

    /**
     * 环境变量占位符未命中允许白名单前缀时的不可重试错误码（短路不探测变量是否存在）。
     */
    public static final String ENV_VAR_NOT_ALLOWED_ERROR_CODE = "HTTP_ENV_VAR_NOT_ALLOWED";

    /**
     * 环境变量占位符缺失时的不可重试错误码。
     */
    public static final String MISSING_ENV_VAR_ERROR_CODE = "HTTP_MISSING_ENV_VAR";

    private static final Pattern ENV_PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");
    private static final Pattern ENV_PREFIX_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    private static final Set<String> SENSITIVE_HEADER_EXACT = Set.of(
            "authorization",
            "proxy-authorization",
            "cookie",
            "set-cookie",
            "x-api-key",
            "x-auth-token",
            "x-access-token",
            "x-csrf-token",
            "x-xsrf-token"
    );

    private static final List<String> SENSITIVE_NAME_KEYWORDS = List.of(
            "secret",
            "token",
            "password",
            "passwd",
            "apikey",
            "api-key",
            "api_key",
            "credential",
            "private-key",
            "private_key",
            "auth"
    );

    private static final List<String> SENSITIVE_QUERY_KEYWORDS = List.of(
            "secret",
            "token",
            "password",
            "passwd",
            "apikey",
            "api-key",
            "api_key",
            "credential",
            "auth",
            "signature",
            "sig",
            "access_key",
            "accesskey",
            "private_key"
    );

    private HttpSecretProtector() {
    }

    /**
     * 校验并规范化环境变量白名单前缀集合（去重保序，返回不可变列表）。
     *
     * <p>每个前缀必须严格匹配 {@code ^[A-Za-z_][A-Za-z0-9_]*$}，明确禁止空串、{@code *} 通配符或正则符号；
     * 允许传入空集合，表示彻底禁用全部 {@code ${ENV_VAR}} 占位符解析。</p>
     *
     * @param rawPrefixes 原始白名单前缀集合（不可为 {@code null}）
     * @return 校验后的不可变前缀列表
     * @throws NullPointerException     {@code rawPrefixes} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 存在空白项、通配符或非法标识符字符时抛出
     */
    public static List<String> normalizeAllowedEnvPrefixes(Collection<String> rawPrefixes) {
        Objects.requireNonNull(rawPrefixes, "allowedEnvPrefixes 不能为空");
        if (rawPrefixes.isEmpty()) {
            return List.of();
        }
        Set<String> normalized = new LinkedHashSet<>(rawPrefixes.size());
        for (String raw : rawPrefixes) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("HttpJob 环境变量白名单前缀不能为空或空白");
            }
            String trimmed = raw.trim();
            if (!ENV_PREFIX_PATTERN.matcher(trimmed).matches()) {
                throw new IllegalArgumentException(
                        "HttpJob 环境变量白名单前缀非法（禁止通配符与特殊字符，须匹配 ^[A-Za-z_][A-Za-z0-9_]*$）: " + trimmed
                );
            }
            normalized.add(trimmed);
        }
        return List.copyOf(normalized);
    }

    /**
     * 判断指定环境变量名是否命中白名单前缀列表（大小写敏感）。
     *
     * @param varName         占位符内部环境变量名
     * @param allowedPrefixes 允许的前缀列表（空集合表示全部拒绝）
     * @return 命中任一前缀返回 {@code true}
     */
    public static boolean isEnvVarAllowed(String varName, Collection<String> allowedPrefixes) {
        if (varName == null || varName.isEmpty() || allowedPrefixes == null || allowedPrefixes.isEmpty()) {
            return false;
        }
        for (String prefix : allowedPrefixes) {
            if (prefix != null && !prefix.isEmpty() && varName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断文本是否包含 {@code ${ENV_VAR}} 环境变量占位符。
     *
     * @param text 待检查文本
     * @return 包含至少一个合法 {@code ${ENV_VAR}} 占位符时返回 {@code true}
     */
    public static boolean containsEnvPlaceholder(String text) {
        return text != null && text.indexOf('$') >= 0 && ENV_PLACEHOLDER_PATTERN.matcher(text).find();
    }

    /**
     * 检测已解析的 {@code HttpJob} 入参 JSON 对象中，参与环境变量替换的请求字段
     * （{@code url}、{@code queryParams} 键/值、{@code headers} 键/值）是否包含 {@code ${ENV_VAR}} 占位符。
     *
     * <p>{@code body} 字段不执行环境变量替换，因此忽略其中的字面量 {@code ${...}} 以防误拦截正常业务载荷。</p>
     *
     * @param parsedParams 反序列化后的入参对象（通常为 {@code Map}）
     * @return 任一受控请求字段包含 {@code ${ENV_VAR}} 占位符时返回 {@code true}
     */
    public static boolean containsEnvPlaceholderInHttpFields(Object parsedParams) {
        if (parsedParams == null) {
            return false;
        }
        if (parsedParams instanceof Map<?, ?> map) {
            return containsPlaceholderDeep(map.get("url"))
                    || containsPlaceholderDeep(map.get("queryParams"))
                    || containsPlaceholderDeep(map.get("headers"));
        }
        if (parsedParams instanceof CharSequence cs) {
            return containsEnvPlaceholder(cs.toString());
        }
        return false;
    }

    private static boolean containsPlaceholderDeep(Object node) {
        if (node == null) {
            return false;
        }
        if (node instanceof CharSequence cs) {
            return containsEnvPlaceholder(cs.toString());
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (containsPlaceholderDeep(entry.getKey()) || containsPlaceholderDeep(entry.getValue())) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof Collection<?> col) {
            for (Object elem : col) {
                if (containsPlaceholderDeep(elem)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 仅在内存中解析文本中的 {@code ${ENV_VAR}} 占位符（遵循默认白名单前缀 {@link #DEFAULT_ALLOWED_ENV_PREFIXES}），
     * 并将解析得到的明文值收集到 {@code resolvedSecrets} 供后续日志与异常消息防泄漏擦除使用。
     *
     * @param template        可能包含 {@code ${ENV_VAR}} 的原始模板文本
     * @param envLookup       环境变量查询函数（默认 {@link System#getenv(String)}）
     * @param resolvedSecrets 用于收集本次执行解析出的明文凭证集合
     * @return 内存态替换后的文本；输入为 {@code null} 时返回 {@code null}
     * @throws NonRetryableJobException 占位符未命中白名单前缀或对应环境变量未配置时抛出
     */
    public static String resolveEnvPlaceholders(String template,
                                                Function<String, String> envLookup,
                                                Set<String> resolvedSecrets) {
        return resolveEnvPlaceholders(template, envLookup, DEFAULT_ALLOWED_ENV_PREFIXES, resolvedSecrets);
    }

    /**
     * 仅在内存中解析文本中的 {@code ${ENV_VAR}} 占位符，并在查询 {@code envLookup} 前强制校验白名单前缀，
     * 杜绝借占位符探测或外带非白名单进程环境变量。
     *
     * @param template           可能包含 {@code ${ENV_VAR}} 的原始模板文本
     * @param envLookup          环境变量查询函数（默认 {@link System#getenv(String)}）
     * @param allowedEnvPrefixes 允许解析的环境变量前缀列表（空集合表示禁止解析任意占位符）
     * @param resolvedSecrets    用于收集本次执行解析出的明文凭证集合
     * @return 内存态替换后的文本；输入为 {@code null} 时返回 {@code null}
     * @throws NonRetryableJobException 占位符未命中白名单前缀或对应环境变量未配置时抛出
     */
    public static String resolveEnvPlaceholders(String template,
                                                Function<String, String> envLookup,
                                                Collection<String> allowedEnvPrefixes,
                                                Set<String> resolvedSecrets) {
        if (template == null || template.indexOf('$') < 0) {
            return template;
        }
        Objects.requireNonNull(envLookup, "envLookup 不能为空");
        Objects.requireNonNull(allowedEnvPrefixes, "allowedEnvPrefixes 不能为空");
        Matcher matcher = ENV_PLACEHOLDER_PATTERN.matcher(template);
        StringBuilder out = new StringBuilder(template.length());
        while (matcher.find()) {
            String varName = matcher.group(1);
            // 先执行白名单校验，未命中时短路拒绝，绝不调用 envLookup 探测目标变量是否存在
            if (!isEnvVarAllowed(varName, allowedEnvPrefixes)) {
                throw new NonRetryableJobException(
                        ENV_VAR_NOT_ALLOWED_ERROR_CODE,
                        "HttpJob 环境变量占位符未命中允许白名单前缀: ${" + varName + "}"
                );
            }
            String value = envLookup.apply(varName);
            if (value == null) {
                throw new NonRetryableJobException(
                        MISSING_ENV_VAR_ERROR_CODE,
                        "HttpJob 环境变量占位符未配置: ${" + varName + "}"
                );
            }
            if (!value.isEmpty() && resolvedSecrets != null) {
                resolvedSecrets.add(value);
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /**
     * 判断请求头名称是否属于敏感头（大小写不敏感）。
     *
     * <p>覆盖 {@code Authorization}、{@code Proxy-Authorization}、{@code Cookie}、{@code Set-Cookie}、
     * {@code X-Api-Key}、{@code X-Auth-Token} 以及任意包含 {@code secret}/{@code token}/{@code password}/
     * {@code apikey}/{@code credential}/{@code auth} 等关键词的自定义请求头。</p>
     *
     * @param headerName 请求头名称
     * @return 敏感头返回 {@code true}
     */
    public static boolean isSensitiveHeader(String headerName) {
        if (headerName == null || headerName.isBlank()) {
            return false;
        }
        String lower = headerName.trim().toLowerCase(Locale.ROOT);
        if (SENSITIVE_HEADER_EXACT.contains(lower)) {
            return true;
        }
        for (String keyword : SENSITIVE_NAME_KEYWORDS) {
            if (lower.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断查询参数名是否属于敏感参数（大小写不敏感）。
     *
     * @param paramName 查询参数名称
     * @return 敏感参数返回 {@code true}
     */
    public static boolean isSensitiveQueryParam(String paramName) {
        if (paramName == null || paramName.isBlank()) {
            return false;
        }
        String lower = paramName.trim().toLowerCase(Locale.ROOT);
        for (String keyword : SENSITIVE_QUERY_KEYWORDS) {
            if (lower.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 对原始请求头映射生成脱敏视图：所有敏感头值替换为 {@code ***}，同时对含占位符的普通头保持原始模板不泄露明文。
     *
     * @param templateHeaders 未替换前的原始请求头映射（可为空）
     * @return 可安全写入执行日志的脱敏映射
     */
    public static Map<String, String> redactHeadersForLog(Map<String, String> templateHeaders) {
        if (templateHeaders == null || templateHeaders.isEmpty()) {
            return Map.of();
        }
        Map<String, String> redacted = new LinkedHashMap<>(templateHeaders.size());
        for (Map.Entry<String, String> entry : templateHeaders.entrySet()) {
            String key = entry.getKey();
            if (key == null) {
                continue;
            }
            if (isSensitiveHeader(key)) {
                redacted.put(key, REDACTED);
            } else {
                redacted.put(key, entry.getValue() == null ? "" : entry.getValue());
            }
        }
        return redacted;
    }

    /**
     * 生成可安全写入执行日志的请求 URL 展示文本：基于未替换前的原始 URL 与查询参数模板，
     * 剥离可能存在的 URL 内嵌 userinfo，并将敏感查询参数值脱敏为 {@code ***}。
     *
     * @param rawUrlTemplate   原始 URL 模板
     * @param rawQueryTemplate 原始查询参数模板（可为空）
     * @return 脱敏后的日志 URL 文本
     */
    public static String formatTemplateUrlForLog(String rawUrlTemplate, Map<String, String> rawQueryTemplate) {
        if (rawUrlTemplate == null || rawUrlTemplate.isBlank()) {
            return "";
        }
        String sanitizedBase = maskRawUrlParts(rawUrlTemplate.trim());
        if (rawQueryTemplate == null || rawQueryTemplate.isEmpty()) {
            return sanitizedBase;
        }
        StringBuilder sb = new StringBuilder(sanitizedBase);
        boolean hasQuery = sanitizedBase.indexOf('?') >= 0;
        for (Map.Entry<String, String> entry : rawQueryTemplate.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()) {
                continue;
            }
            sb.append(hasQuery ? '&' : '?');
            hasQuery = true;
            String key = entry.getKey();
            sb.append(key).append('=');
            if (isSensitiveQueryParam(key)) {
                sb.append(REDACTED);
            } else {
                sb.append(entry.getValue() == null ? "" : entry.getValue());
            }
        }
        return sb.toString();
    }

    /**
     * 脱敏重定向目标或已解析 {@link URI} 以便安全写入日志（剥离 userinfo、掩码敏感查询参数并擦除已解析明文凭证）。
     *
     * @param uri             目标 URI
     * @param resolvedSecrets 本次执行已解析出的明文凭证集合
     * @return 安全可落盘的 URL 文本
     */
    public static String sanitizeUriForLog(URI uri, Set<String> resolvedSecrets) {
        if (uri == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (uri.getScheme() != null) {
            sb.append(uri.getScheme()).append("://");
        }
        if (uri.getHost() != null) {
            sb.append(uri.getHost());
            if (uri.getPort() > 0) {
                sb.append(':').append(uri.getPort());
            }
        }
        if (uri.getRawPath() != null) {
            sb.append(uri.getRawPath());
        }
        String rawQuery = uri.getRawQuery();
        if (rawQuery != null && !rawQuery.isEmpty()) {
            sb.append('?').append(maskQueryString(rawQuery));
        }
        return scrubSecrets(sb.toString(), resolvedSecrets);
    }

    /**
     * 从任意日志文本、响应预览或异常消息中擦除本次执行已解析出的环境变量明文凭证。
     *
     * @param text            待输出文本
     * @param resolvedSecrets 本次执行已解析的明文凭证集合
     * @return 擦除后的安全文本
     */
    public static String scrubSecrets(String text, Set<String> resolvedSecrets) {
        if (text == null || text.isEmpty() || resolvedSecrets == null || resolvedSecrets.isEmpty()) {
            return text;
        }
        // 按长度降序替换，防止短凭证先替换破坏长凭证匹配
        List<String> ordered = new ArrayList<>(new LinkedHashSet<>(resolvedSecrets));
        ordered.removeIf(s -> s == null || s.isEmpty());
        if (ordered.isEmpty()) {
            return text;
        }
        ordered.sort(Comparator.comparingInt(String::length).reversed());
        String result = text;
        for (String secret : ordered) {
            if (result.contains(secret)) {
                result = result.replace(secret, REDACTED);
            }
        }
        return result;
    }

    private static String maskRawUrlParts(String rawUrl) {
        String withoutFragment = rawUrl;
        int hashIdx = withoutFragment.indexOf('#');
        if (hashIdx >= 0) {
            withoutFragment = withoutFragment.substring(0, hashIdx);
        }
        // 剥离 scheme://user:pass@host 中的 userinfo
        int schemeEnd = withoutFragment.indexOf("://");
        int queryIdx = withoutFragment.indexOf('?');
        String basePart = queryIdx >= 0 ? withoutFragment.substring(0, queryIdx) : withoutFragment;
        if (schemeEnd >= 0) {
            int authorityStart = schemeEnd + 3;
            int pathStart = basePart.indexOf('/', authorityStart);
            String authority = pathStart >= 0 ? basePart.substring(authorityStart, pathStart) : basePart.substring(authorityStart);
            int atIdx = authority.lastIndexOf('@');
            if (atIdx >= 0) {
                String cleanAuthority = authority.substring(atIdx + 1);
                String tail = pathStart >= 0 ? basePart.substring(pathStart) : "";
                basePart = basePart.substring(0, authorityStart) + REDACTED + "@" + cleanAuthority + tail;
            }
        }
        if (queryIdx < 0) {
            return basePart;
        }
        String queryPart = withoutFragment.substring(queryIdx + 1);
        return basePart + "?" + maskQueryString(queryPart);
    }

    private static String maskQueryString(String query) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        String[] pairs = query.split("&", -1);
        StringBuilder sb = new StringBuilder(query.length());
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) {
                sb.append('&');
            }
            String pair = pairs[i];
            int eq = pair.indexOf('=');
            if (eq < 0) {
                sb.append(pair);
            } else {
                String key = pair.substring(0, eq);
                String value = pair.substring(eq + 1);
                sb.append(key).append('=');
                if (isSensitiveQueryParam(key)) {
                    sb.append(REDACTED);
                } else {
                    sb.append(value);
                }
            }
        }
        return sb.toString();
    }
}
