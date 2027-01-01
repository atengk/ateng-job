package io.github.atengk.job.core.http;

import io.github.atengk.job.core.exception.NonRetryableJobException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.security.SsrfBlockedException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 内置零代码 HTTP 任务处理器（固定处理器名 {@code ateng.http}）。
 *
 * <p>核心执行链路：</p>
 * <ol>
 *   <li>参数与确定性 JSONPath 语法预检（非法配置快速失败不浪费重试）；</li>
 *   <li>在执行期内存中替换 URL / Query / Header 的 {@code ${ENV_VAR}} 占位符，并全程对敏感头与日志执行脱敏与明文擦除；</li>
 *   <li>基于纯 JDK 17 {@link HttpClient}（{@link HttpClient.Redirect#NEVER}）发起出网请求，建连前与每一次 HTTP 重定向前均经
 *       {@link io.github.atengk.job.core.security.SsrfGuard} 实时 DNS 校验，跨域重定向自动剥离敏感头；</li>
 *   <li>全程响应 {@link JobContext#isCancelled()} 协作式取消信号，按上限流式读取响应体防 OOM，并结合期望状态码范围与
 *       {@link DeterministicJsonPath} 断言闭环判定成功或失败。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class HttpJobHandler implements JobHandler<HttpJobParams> {

    /**
     * 内置 HTTP 任务固定处理器名称。
     */
    public static final String HANDLER_NAME = "ateng.http";

    public static final String INVALID_PARAMS_ERROR_CODE = "HTTP_INVALID_PARAMS";
    public static final String TIMEOUT_ERROR_CODE = "HTTP_TIMEOUT";
    public static final String IO_ERROR_CODE = "HTTP_IO_ERROR";
    public static final String TOO_MANY_REDIRECTS_ERROR_CODE = "HTTP_TOO_MANY_REDIRECTS";
    public static final String RESPONSE_TOO_LARGE_ERROR_CODE = "HTTP_RESPONSE_TOO_LARGE";
    public static final String STATUS_MISMATCH_ERROR_CODE = "HTTP_STATUS_MISMATCH";
    public static final String ASSERTION_FAILED_ERROR_CODE = "HTTP_ASSERTION_FAILED";

    private static final Set<String> ALLOWED_METHODS = Set.of(
            "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"
    );
    private static final Set<Integer> REDIRECT_STATUS_CODES = Set.of(301, 302, 303, 307, 308);
    private static final String DEFAULT_CONTENT_TYPE = "application/json; charset=UTF-8";
    private static final int MAX_CACHED_CLIENTS = 16;
    private static final long CANCEL_POLL_INTERVAL_MS = 100L;

    private final HttpJobConfig config;
    private final HttpClient defaultClient;
    private final ConcurrentHashMap<Long, HttpClient> clientsByConnectTimeout = new ConcurrentHashMap<>();

    public HttpJobHandler() {
        this(HttpJobConfig.defaults());
    }

    public HttpJobHandler(HttpJobConfig config) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        long defaultConnectMs = config.defaultConnectTimeout().toMillis();
        this.defaultClient = createHttpClient(config.defaultConnectTimeout());
        this.clientsByConnectTimeout.put(defaultConnectMs, this.defaultClient);
    }

    public HttpJobConfig config() {
        return config;
    }

    @Override
    public String name() {
        return HANDLER_NAME;
    }

    @Override
    public Class<HttpJobParams> parameterType() {
        return HttpJobParams.class;
    }

    @Override
    public String displayName() {
        return "内置 HTTP 任务 (ateng.http)";
    }

    @Override
    public String description() {
        return "零代码 HTTP/HTTPS 调起处理器，内置防 SSRF 纵深护栏、环境变量凭证注入与确定性 JSONPath 断言";
    }

    @Override
    public String workerGroup() {
        return config.workerGroup();
    }

    /**
     * {@code ateng.http} 为通用内置模板处理器，供用户创建多个具名 {@code JobDefinition} 引用，
     * 启动期不自动向数据库写入无意义的空白同名定义。
     */
    @Override
    public boolean autoRegisterDefinition() {
        return false;
    }

    // ===== 1. 主执行入口 =====

    @Override
    public JobResult execute(JobContext context, HttpJobParams params) throws Exception {
        Objects.requireNonNull(context, "context 不能为空");
        checkCancelled(context);

        // 1. 静态参数与断言规则预检（非法参数直接不可重试失败）
        ValidatedRequestPlan plan = validateParams(params);

        // 2. 仅在执行期内存中替换 URL / Query / Header 的 ${ENV_VAR}，记录所有明文以便脱敏擦除
        Set<String> resolvedSecrets = new LinkedHashSet<>();
        URI initialUri = buildResolvedUri(plan.rawUrl(), plan.rawQueryParams(), resolvedSecrets);
        Map<String, String> resolvedHeaders = resolveHeaders(plan.rawHeaders(), plan.contentType(), plan.body(), resolvedSecrets);

        String safeTemplateUrl = HttpSecretProtector.formatTemplateUrlForLog(plan.rawUrl(), plan.rawQueryParams());
        Map<String, String> redactedHeaders = HttpSecretProtector.redactHeadersForLog(plan.rawHeaders());
        context.log().info(
                "开始执行 HttpJob: method={}, url={}, headers={}, connectTimeoutMs={}, readTimeoutMs={}, followRedirects={}, maxRedirects={}",
                plan.method(),
                safeTemplateUrl,
                redactedHeaders,
                plan.connectTimeoutMs(),
                plan.readTimeoutMs(),
                plan.followRedirects(),
                plan.maxRedirects()
        );

        // 3. 逐跳执行防 SSRF 校验与 HTTP 调起（Redirect.NEVER 手动接管重定向）
        long startNanos = System.nanoTime();
        HttpClient client = obtainClient(plan.connectTimeoutMs());
        URI currentUri = initialUri;
        String currentMethod = plan.method();
        String currentBody = plan.body();
        Map<String, String> currentHeaders = new LinkedHashMap<>(resolvedHeaders);

        int redirectCount = 0;
        while (true) {
            checkCancelled(context);

            // 每次建连与每一次重定向前必须实时 DNS 解析并校验全部 IP
            try {
                config.ssrfGuard().validate(currentUri);
            } catch (SsrfBlockedException ex) {
                String safeError = HttpSecretProtector.scrubSecrets(ex.getMessage(), resolvedSecrets);
                context.log().error("HttpJob 请求被防 SSRF 护栏拦截: {}", safeError);
                throw new SsrfBlockedException(
                        HttpSecretProtector.scrubSecrets(ex.getSanitizedTarget(), resolvedSecrets),
                        HttpSecretProtector.scrubSecrets(ex.getReason(), resolvedSecrets)
                );
            }

            HttpRequest request = buildHttpRequest(
                    currentUri, currentMethod, currentHeaders, currentBody, plan.readTimeoutMs(), resolvedSecrets);

            ExchangeOutcome exchange = sendAndReadBounded(
                    client, request, context, plan.readTimeoutMs(), plan.followRedirects(), resolvedSecrets);
            if (exchange.failureResult() != null) {
                return exchange.failureResult();
            }

            int statusCode = exchange.statusCode();
            if (plan.followRedirects() && REDIRECT_STATUS_CODES.contains(statusCode)) {
                String location = exchange.locationHeader();
                if (location != null && !location.isBlank()) {
                    redirectCount++;
                    if (redirectCount > plan.maxRedirects()) {
                        String msg = "HTTP 重定向次数超过上限 " + plan.maxRedirects();
                        context.log().error(msg);
                        return JobResult.failed(TOO_MANY_REDIRECTS_ERROR_CODE, msg);
                    }
                    URI nextUri;
                    try {
                        nextUri = currentUri.resolve(location.trim());
                    } catch (IllegalArgumentException ex) {
                        String msg = "HTTP 重定向 Location 地址非法";
                        context.log().error("HttpJob 重定向解析失败: status={}", statusCode);
                        return JobResult.failed(IO_ERROR_CODE, msg);
                    }
                    context.log().info(
                            "HttpJob 跟随重定向 ({}/{}): status={}, target={}",
                            redirectCount,
                            plan.maxRedirects(),
                            statusCode,
                            HttpSecretProtector.sanitizeUriForLog(nextUri, resolvedSecrets)
                    );
                    // 跨域重定向自动剥离敏感头，防止凭证外泄给第三方站点
                    if (!isSameOrigin(currentUri, nextUri)) {
                        stripSensitiveHeaders(currentHeaders);
                    }
                    // 遵守 RFC 9110 重定向方法语义：303 或 POST 遇 301/302 时转为 GET 并丢弃请求体
                    if (statusCode == 303
                            || ((statusCode == 301 || statusCode == 302) && "POST".equals(currentMethod))) {
                        currentMethod = "GET";
                        currentBody = null;
                        removeHeaderIgnoreCase(currentHeaders, "Content-Type");
                    }
                    currentUri = nextUri;
                    continue;
                }
            }

            // 4. 响应汇总、状态码校验与确定性 JSONPath 断言闭环
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return evaluateResponse(context, plan, statusCode, exchange.bodyBytes(), durationMs, resolvedSecrets);
        }
    }

    // ===== 2. 参数校验与请求构建 =====

    private ValidatedRequestPlan validateParams(HttpJobParams params) {
        if (params == null) {
            throw new NonRetryableJobException(INVALID_PARAMS_ERROR_CODE, "HttpJob 参数不能为空");
        }
        String rawUrl = params.url() == null ? null : params.url().trim();
        if (rawUrl == null || rawUrl.isEmpty()) {
            throw new NonRetryableJobException(INVALID_PARAMS_ERROR_CODE, "HttpJob 参数 url 不能为空");
        }
        String method = (params.method() == null || params.method().isBlank())
                ? "GET"
                : params.method().trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(method)) {
            throw new NonRetryableJobException(
                    INVALID_PARAMS_ERROR_CODE,
                    "不支持的 HTTP 方法: " + method + "（允许 " + ALLOWED_METHODS + "）"
            );
        }

        int statusMin = params.expectedStatusMin() == null ? 200 : params.expectedStatusMin();
        int statusMax = params.expectedStatusMax() == null ? 299 : params.expectedStatusMax();
        if (statusMin < 100 || statusMax > 599 || statusMin > statusMax) {
            throw new NonRetryableJobException(
                    INVALID_PARAMS_ERROR_CODE,
                    "期望 HTTP 状态码范围非法: [" + statusMin + ", " + statusMax + "]"
            );
        }

        long defaultConnectMs = config.defaultConnectTimeout().toMillis();
        long maxConnectMs = config.maxConnectTimeout().toMillis();
        long connectTimeoutMs = params.connectTimeoutMs() == null ? defaultConnectMs : params.connectTimeoutMs();
        if (connectTimeoutMs <= 0L) {
            throw new NonRetryableJobException(INVALID_PARAMS_ERROR_CODE, "connectTimeoutMs 必须大于 0");
        }
        connectTimeoutMs = Math.min(connectTimeoutMs, maxConnectMs);

        long defaultReadMs = config.defaultReadTimeout().toMillis();
        long maxReadMs = config.maxReadTimeout().toMillis();
        long readTimeoutMs = params.readTimeoutMs() == null ? defaultReadMs : params.readTimeoutMs();
        if (readTimeoutMs <= 0L) {
            throw new NonRetryableJobException(INVALID_PARAMS_ERROR_CODE, "readTimeoutMs 必须大于 0");
        }
        readTimeoutMs = Math.min(readTimeoutMs, maxReadMs);

        boolean followRedirects = params.followRedirects() == null || params.followRedirects();
        int effectiveMaxRedirects = params.maxRedirects() == null
                ? config.maxRedirects()
                : params.maxRedirects();
        if (effectiveMaxRedirects < 0) {
            throw new NonRetryableJobException(INVALID_PARAMS_ERROR_CODE, "maxRedirects 不能为负数");
        }
        effectiveMaxRedirects = Math.min(effectiveMaxRedirects, config.maxRedirects());

        // 预编译所有 JSONPath 与操作符，配置错误时在发请求前快速失败
        List<JsonPathAssertion> assertions = params.assertions() == null ? List.of() : List.copyOf(params.assertions());
        for (int i = 0; i < assertions.size(); i++) {
            JsonPathAssertion assertion = assertions.get(i);
            if (assertion == null) {
                throw new NonRetryableJobException(INVALID_PARAMS_ERROR_CODE, "第 " + (i + 1) + " 条断言规则不能为空");
            }
            try {
                DeterministicJsonPath.compile(assertion.path());
                JsonPathOperator operator = JsonPathOperator.parse(assertion.operator());
                if (operator == JsonPathOperator.REGEX) {
                    if (!(assertion.expected() instanceof String regexText)) {
                        throw new IllegalArgumentException("regex 操作符要求期望值为字符串正则表达式");
                    }
                    if (regexText.length() > DeterministicJsonPath.MAX_REGEX_LENGTH) {
                        throw new IllegalArgumentException(
                                "正则表达式长度超过安全上限 " + DeterministicJsonPath.MAX_REGEX_LENGTH);
                    }
                    try {
                        Pattern.compile(regexText);
                    } catch (PatternSyntaxException ex) {
                        throw new IllegalArgumentException("正则表达式语法非法: " + ex.getDescription(), ex);
                    }
                }
            } catch (IllegalArgumentException ex) {
                throw new NonRetryableJobException(
                        INVALID_PARAMS_ERROR_CODE,
                        "第 " + (i + 1) + " 条 JSONPath 断言配置非法: " + ex.getMessage(),
                        ex
                );
            }
        }

        boolean logResponseBody = params.logResponseBody() == null || params.logResponseBody();
        return new ValidatedRequestPlan(
                rawUrl,
                method,
                params.headers() == null ? Map.of() : new LinkedHashMap<>(params.headers()),
                params.queryParams() == null ? Map.of() : new LinkedHashMap<>(params.queryParams()),
                params.body(),
                params.contentType(),
                connectTimeoutMs,
                readTimeoutMs,
                followRedirects,
                effectiveMaxRedirects,
                statusMin,
                statusMax,
                assertions,
                logResponseBody
        );
    }

    private URI buildResolvedUri(String rawUrlTemplate,
                                 Map<String, String> rawQueryParams,
                                 Set<String> resolvedSecrets) {
        String resolvedUrl = resolveEnv(rawUrlTemplate, resolvedSecrets);
        // 若原始 URL 含 #fragment，将附加查询参数插入 # 之前避免被吞进锚点片段
        int hashIdx = resolvedUrl.indexOf('#');
        String baseWithoutFragment = hashIdx >= 0 ? resolvedUrl.substring(0, hashIdx) : resolvedUrl;
        String fragment = hashIdx >= 0 ? resolvedUrl.substring(hashIdx) : "";
        StringBuilder fullUrl = new StringBuilder(baseWithoutFragment);
        if (!rawQueryParams.isEmpty()) {
            boolean hasQuery = baseWithoutFragment.indexOf('?') >= 0;
            for (Map.Entry<String, String> entry : rawQueryParams.entrySet()) {
                String key = entry.getKey();
                if (key == null || key.isBlank()) {
                    continue;
                }
                String resolvedKey = resolveEnv(key, resolvedSecrets);
                String rawVal = entry.getValue() == null ? "" : entry.getValue();
                String resolvedVal = resolveEnv(rawVal, resolvedSecrets);
                fullUrl.append(hasQuery ? '&' : '?');
                hasQuery = true;
                fullUrl.append(URLEncoder.encode(resolvedKey, StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(resolvedVal, StandardCharsets.UTF_8));
            }
        }
        fullUrl.append(fragment);
        try {
            return URI.create(fullUrl.toString());
        } catch (IllegalArgumentException ex) {
            throw new NonRetryableJobException(
                    INVALID_PARAMS_ERROR_CODE,
                    "解析后的目标 URL 语法非法: " + HttpSecretProtector.formatTemplateUrlForLog(rawUrlTemplate, rawQueryParams)
            );
        }
    }

    private Map<String, String> resolveHeaders(Map<String, String> rawHeaders,
                                               String contentType,
                                               String body,
                                               Set<String> resolvedSecrets) {
        Map<String, String> resolved = new LinkedHashMap<>();
        boolean hasContentType = false;
        for (Map.Entry<String, String> entry : rawHeaders.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) {
                continue;
            }
            String trimmedKey = key.trim();
            validateHeaderToken(trimmedKey);
            String rawVal = entry.getValue() == null ? "" : entry.getValue();
            String resolvedVal = resolveEnv(rawVal, resolvedSecrets);
            if (resolvedVal.indexOf('\r') >= 0 || resolvedVal.indexOf('\n') >= 0) {
                throw new NonRetryableJobException(INVALID_PARAMS_ERROR_CODE, "HTTP 请求头值禁止包含换行符: " + trimmedKey);
            }
            if (HttpSecretProtector.isSensitiveHeader(trimmedKey)) {
                collectInlineSensitiveValue(resolvedVal, resolvedSecrets);
            }
            if ("content-type".equalsIgnoreCase(trimmedKey)) {
                hasContentType = true;
            }
            resolved.put(trimmedKey, resolvedVal);
        }
        if (!hasContentType) {
            if (contentType != null && !contentType.isBlank()) {
                resolved.put("Content-Type", contentType.trim());
            } else if (body != null && !body.isEmpty()) {
                resolved.put("Content-Type", DEFAULT_CONTENT_TYPE);
            }
        }
        return resolved;
    }

    private String resolveEnv(String template, Set<String> resolvedSecrets) {
        return HttpSecretProtector.resolveEnvPlaceholders(
                template, config.envLookup(), config.allowedEnvPrefixes(), resolvedSecrets);
    }

    private static void validateHeaderToken(String headerName) {
        for (int i = 0; i < headerName.length(); i++) {
            char c = headerName.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == ':' || c == '\r' || c == '\n') {
                throw new NonRetryableJobException(INVALID_PARAMS_ERROR_CODE, "HTTP 请求头名称包含非法字符: " + headerName);
            }
        }
    }

    private HttpRequest buildHttpRequest(URI uri,
                                         String method,
                                         Map<String, String> headers,
                                         String body,
                                         long readTimeoutMs,
                                         Set<String> resolvedSecrets) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(readTimeoutMs));
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            try {
                builder.header(entry.getKey(), entry.getValue());
            } catch (IllegalArgumentException ex) {
                throw new NonRetryableJobException(
                        INVALID_PARAMS_ERROR_CODE,
                        "不支持或受限的 HTTP 请求头: " + entry.getKey()
                );
            }
        }
        HttpRequest.BodyPublisher bodyPublisher = (body == null || "GET".equals(method) || "HEAD".equals(method))
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        try {
            return builder.method(method, bodyPublisher).build();
        } catch (IllegalArgumentException ex) {
            throw new NonRetryableJobException(
                    INVALID_PARAMS_ERROR_CODE,
                    "构造 HTTP 请求失败: " + HttpSecretProtector.scrubSecrets(ex.getMessage(), resolvedSecrets)
            );
        }
    }

    // ===== 3. 可取消异步调起与有界响应读取 =====

    private ExchangeOutcome sendAndReadBounded(HttpClient client,
                                               HttpRequest request,
                                               JobContext context,
                                               long readTimeoutMs,
                                               boolean followRedirects,
                                               Set<String> resolvedSecrets) throws InterruptedException {
        CompletableFuture<HttpResponse<InputStream>> future =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMs);

        HttpResponse<InputStream> response;
        while (true) {
            if (context.isCancelled()) {
                future.cancel(true);
                throw new InterruptedException("HttpJob 收到协作式取消信号并中止等待响应");
            }
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0L) {
                future.cancel(true);
                String msg = "HTTP 请求超时（" + readTimeoutMs + "ms）";
                context.log().error(msg);
                return ExchangeOutcome.failure(JobResult.failed(TIMEOUT_ERROR_CODE, msg));
            }
            long waitMs = Math.min(CANCEL_POLL_INTERVAL_MS, remainingMs);
            try {
                response = future.get(waitMs, TimeUnit.MILLISECONDS);
                break;
            } catch (TimeoutException ignored) {
                // 继续循环以低延迟感知取消信号或总读超时
            } catch (InterruptedException ex) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw ex;
            } catch (CancellationException ex) {
                throw new InterruptedException("HttpJob 异步 HTTP 请求已取消");
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                if (cause instanceof HttpTimeoutException) {
                    String msg = "HTTP 请求超时: " + safeErrorDetail(cause, resolvedSecrets);
                    context.log().error(msg);
                    return ExchangeOutcome.failure(JobResult.failed(TIMEOUT_ERROR_CODE, msg));
                }
                String msg = "HTTP 网络请求失败: " + safeErrorDetail(cause, resolvedSecrets);
                context.log().error(msg);
                return ExchangeOutcome.failure(JobResult.failed(IO_ERROR_CODE, msg));
            }
        }

        // 流式读取响应体，严格按 maxResponseBodyBytes 上限截断防护 OOM，并持续检测取消信号
        int statusCode = response.statusCode();
        String location = response.headers().firstValue("Location").orElse(null);
        boolean willRedirect = followRedirects
                && REDIRECT_STATUS_CODES.contains(statusCode)
                && location != null
                && !location.isBlank();
        byte[] bodyBytes;
        try (InputStream bodyStream = response.body()) {
            if (bodyStream == null || willRedirect) {
                // 即将跟随重定向时无需缓存响应体，直接关闭流防止超大 302 响应体拖垮内存或遮蔽后续 SSRF 校验
                bodyBytes = new byte[0];
            } else {
                bodyBytes = readBoundedStream(bodyStream, context, deadlineNanos, config.maxResponseBodyBytes());
            }
        } catch (ResponseTooLargeException ex) {
            String msg = "HTTP 响应体大小超过安全上限 " + config.maxResponseBodyBytes() + " 字节";
            context.log().error("HttpJob 拒绝超长响应体: status={}, limitBytes={}", statusCode, config.maxResponseBodyBytes());
            return ExchangeOutcome.failure(JobResult.failed(RESPONSE_TOO_LARGE_ERROR_CODE, msg));
        } catch (ReadDeadlineExceededException ex) {
            String msg = "读取 HTTP 响应体超时（" + readTimeoutMs + "ms）";
            context.log().error(msg);
            return ExchangeOutcome.failure(JobResult.failed(TIMEOUT_ERROR_CODE, msg));
        } catch (IOException ex) {
            if (context.isCancelled() || Thread.currentThread().isInterrupted()
                    || ex.getCause() instanceof InterruptedException) {
                throw new InterruptedException("HttpJob 读取响应体期间收到协作式取消信号");
            }
            String msg = "读取 HTTP 响应体失败: " + safeErrorDetail(ex, resolvedSecrets);
            context.log().error(msg);
            return ExchangeOutcome.failure(JobResult.failed(IO_ERROR_CODE, msg));
        }

        return ExchangeOutcome.success(statusCode, location, bodyBytes);
    }

    private static byte[] readBoundedStream(InputStream in,
                                            JobContext context,
                                            long deadlineNanos,
                                            int maxBytes) throws IOException, InterruptedException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(8192, maxBytes));
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (context.isCancelled()) {
                throw new InterruptedException("HttpJob 读取响应体期间收到协作式取消信号");
            }
            if (System.nanoTime() > deadlineNanos) {
                throw new ReadDeadlineExceededException();
            }
            total += read;
            if (total > maxBytes) {
                throw new ResponseTooLargeException();
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    // ===== 4. 响应判定与 JSONPath 断言闭环 =====

    private JobResult evaluateResponse(JobContext context,
                                       ValidatedRequestPlan plan,
                                       int statusCode,
                                       byte[] bodyBytes,
                                       long durationMs,
                                       Set<String> resolvedSecrets) {
        String bodyText = bodyBytes.length == 0 ? "" : new String(bodyBytes, StandardCharsets.UTF_8);
        context.log().info("HttpJob 收到响应: status={}, durationMs={}, bodyBytes={}", statusCode, durationMs, bodyBytes.length);

        if (plan.logResponseBody() && !bodyText.isEmpty() && config.logBodyPreviewChars() > 0) {
            String safeBody = HttpSecretProtector.scrubSecrets(bodyText, resolvedSecrets);
            String preview = safeBody.length() > config.logBodyPreviewChars()
                    ? safeBody.substring(0, config.logBodyPreviewChars()) + "...(已截断)"
                    : safeBody;
            context.log().info("HttpJob 响应体预览: {}", preview);
        }

        // 1. HTTP 状态码范围校验
        if (statusCode < plan.expectedStatusMin() || statusCode > plan.expectedStatusMax()) {
            String msg = "HTTP 状态码不满足期望范围 [" + plan.expectedStatusMin() + ", "
                    + plan.expectedStatusMax() + "]，实际状态码: " + statusCode;
            context.log().error(msg);
            return JobResult.failed(STATUS_MISMATCH_ERROR_CODE, msg);
        }

        // 2. 确定性 JSONPath 断言逐条校验
        List<JsonPathAssertion> assertions = plan.assertions();
        if (assertions.isEmpty()) {
            return JobResult.ok("HTTP " + statusCode + " (" + durationMs + "ms)");
        }

        Object parsedRoot;
        try {
            parsedRoot = DeterministicJsonPath.parseJson(bodyText);
        } catch (IllegalArgumentException ex) {
            String msg = "HTTP 响应体非合法 JSON，无法执行 JSONPath 断言: "
                    + HttpSecretProtector.scrubSecrets(ex.getMessage(), resolvedSecrets);
            context.log().error(msg);
            return JobResult.failed(ASSERTION_FAILED_ERROR_CODE, msg);
        }

        List<DeterministicJsonPath.AssertionOutcome> failures = new ArrayList<>();
        for (JsonPathAssertion rule : assertions) {
            DeterministicJsonPath.AssertionOutcome outcome = DeterministicJsonPath.assertRule(parsedRoot, rule);
            String safeMsg = HttpSecretProtector.scrubSecrets(outcome.message(), resolvedSecrets);
            if (outcome.passed()) {
                context.log().info("HttpJob JSONPath {}", safeMsg);
            } else {
                context.log().error("HttpJob JSONPath {}", safeMsg);
                failures.add(outcome);
            }
        }

        if (!failures.isEmpty()) {
            DeterministicJsonPath.AssertionOutcome first = failures.get(0);
            String baseMsg = HttpSecretProtector.scrubSecrets(first.message(), resolvedSecrets);
            String summary = failures.size() == 1
                    ? baseMsg
                    : baseMsg + "（共 " + failures.size() + "/" + assertions.size() + " 项断言失败）";
            return JobResult.failed(ASSERTION_FAILED_ERROR_CODE, summary);
        }

        return JobResult.ok("HTTP " + statusCode + " (" + durationMs + "ms, " + assertions.size() + " 项断言通过)");
    }

    // ===== 5. 内部辅助方法 =====

    private HttpClient obtainClient(long connectTimeoutMs) {
        HttpClient cached = clientsByConnectTimeout.get(connectTimeoutMs);
        if (cached != null) {
            return cached;
        }
        if (clientsByConnectTimeout.size() >= MAX_CACHED_CLIENTS) {
            return defaultClient;
        }
        return clientsByConnectTimeout.computeIfAbsent(
                connectTimeoutMs,
                ms -> createHttpClient(Duration.ofMillis(ms))
        );
    }

    private static HttpClient createHttpClient(Duration connectTimeout) {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .build();
    }

    private static void checkCancelled(JobContext context) throws InterruptedException {
        if (context.isCancelled()) {
            throw new InterruptedException("HttpJob 收到协作式取消信号");
        }
    }

    private static boolean isSameOrigin(URI left, URI right) {
        if (left == null || right == null) {
            return false;
        }
        String ls = left.getScheme() == null ? "" : left.getScheme().toLowerCase(Locale.ROOT);
        String rs = right.getScheme() == null ? "" : right.getScheme().toLowerCase(Locale.ROOT);
        String lh = left.getHost() == null ? "" : left.getHost().toLowerCase(Locale.ROOT);
        String rh = right.getHost() == null ? "" : right.getHost().toLowerCase(Locale.ROOT);
        return ls.equals(rs) && lh.equals(rh) && effectivePort(left) == effectivePort(right);
    }

    private static int effectivePort(URI uri) {
        int port = uri.getPort();
        if (port > 0) {
            return port;
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static void stripSensitiveHeaders(Map<String, String> headers) {
        headers.keySet().removeIf(HttpSecretProtector::isSensitiveHeader);
    }

    private static void removeHeaderIgnoreCase(Map<String, String> headers, String target) {
        headers.keySet().removeIf(k -> k != null && k.equalsIgnoreCase(target));
    }

    private static void collectInlineSensitiveValue(String headerValue, Set<String> resolvedSecrets) {
        if (headerValue == null || resolvedSecrets == null) {
            return;
        }
        String candidate = headerValue.trim();
        for (String prefix : List.of("Bearer ", "Basic ", "Token ", "ApiKey ")) {
            if (candidate.regionMatches(true, 0, prefix, 0, prefix.length())) {
                candidate = candidate.substring(prefix.length()).trim();
                break;
            }
        }
        // 仅收录足够长的凭证片段，避免短词误伤正常日志文本
        if (candidate.length() >= 6) {
            resolvedSecrets.add(candidate);
        }
    }

    private static String safeErrorDetail(Throwable cause, Set<String> resolvedSecrets) {
        String raw = cause.getMessage();
        if (raw == null || raw.isBlank()) {
            return cause.getClass().getSimpleName();
        }
        return HttpSecretProtector.scrubSecrets(raw, resolvedSecrets);
    }

    private record ValidatedRequestPlan(
            String rawUrl,
            String method,
            Map<String, String> rawHeaders,
            Map<String, String> rawQueryParams,
            String body,
            String contentType,
            long connectTimeoutMs,
            long readTimeoutMs,
            boolean followRedirects,
            int maxRedirects,
            int expectedStatusMin,
            int expectedStatusMax,
            List<JsonPathAssertion> assertions,
            boolean logResponseBody
    ) {
    }

    private record ExchangeOutcome(
            int statusCode,
            String locationHeader,
            byte[] bodyBytes,
            JobResult failureResult
    ) {
        static ExchangeOutcome success(int statusCode, String locationHeader, byte[] bodyBytes) {
            return new ExchangeOutcome(statusCode, locationHeader, bodyBytes, null);
        }

        static ExchangeOutcome failure(JobResult failureResult) {
            return new ExchangeOutcome(0, null, null, failureResult);
        }
    }

    private static final class ResponseTooLargeException extends IOException {
    }

    private static final class ReadDeadlineExceededException extends IOException {
    }
}
