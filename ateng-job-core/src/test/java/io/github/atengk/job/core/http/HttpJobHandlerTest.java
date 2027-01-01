package io.github.atengk.job.core.http;

import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.exception.NonRetryableJobException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.security.DnsResolver;
import io.github.atengk.job.core.security.SsrfBlockedException;
import io.github.atengk.job.core.security.SsrfGuard;
import io.github.atengk.job.core.security.SsrfPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 内置 {@link HttpJobHandler} 核心行为单元测试（基于真实 JDK {@link HttpServer}）：
 * 覆盖默认 SSRF 拦截、302 重定向跳转内网/元数据拦截、跨域重定向剥离敏感头、
 * {@code ${ENV_VAR}} 内存替换与零泄露脱敏、状态码/JSONPath 断言闭环、协作式取消与响应体上限防护。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class HttpJobHandlerTest {

    private final List<HttpServer> startedServers = new ArrayList<>();

    @AfterEach
    void stopServers() {
        for (HttpServer server : startedServers) {
            server.stop(0);
        }
        startedServers.clear();
    }

    @Test
    void blocksLoopbackByDefaultBeforeTouchingServer() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = startServer(exchange -> {
            hits.incrementAndGet();
            writeResponse(exchange, 200, "application/json", "{\"ok\":true}");
        });

        HttpJobHandler handler = new HttpJobHandler();
        List<String> logs = new CopyOnWriteArrayList<>();
        JobContext ctx = newContext(new AtomicBoolean(false), logs);
        HttpJobParams params = HttpJobParams.get("http://127.0.0.1:" + server.getAddress().getPort() + "/health");

        assertThatThrownBy(() -> handler.execute(ctx, params))
                .isInstanceOf(SsrfBlockedException.class);
        assertThat(hits.get()).isZero();
        assertThat(logs).anyMatch(line -> line.contains("SSRF"));
    }

    @Test
    void blocks302RedirectToMetadataAndPrivateNetwork() throws Exception {
        AtomicInteger entryHits = new AtomicInteger();
        AtomicInteger secretTargetHits = new AtomicInteger();
        HttpServer secretServer = startServer(exchange -> {
            secretTargetHits.incrementAndGet();
            writeResponse(exchange, 200, "text/plain", "secret");
        });

        HttpServer entryServer = startServer(exchange -> {
            entryHits.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            String location = "/to-meta".equals(path)
                    ? "http://169.254.169.254/latest/meta-data/iam/security-credentials/"
                    : "http://private-target.internal:" + secretServer.getAddress().getPort() + "/secret";
            exchange.getResponseHeaders().add("Location", location);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        DnsResolver resolver = host -> switch (host) {
            case "127.0.0.1" -> List.of(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
            case "169.254.169.254" -> List.of(InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254}));
            case "private-target.internal" -> List.of(InetAddress.getByAddress(new byte[]{10, 0, 0, 88}));
            default -> throw new UnknownHostException(host);
        };
        SsrfGuard guard = new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build(), resolver);
        HttpJobHandler handler = new HttpJobHandler(HttpJobConfig.builder().ssrfGuard(guard).build());

        List<String> metaLogs = new CopyOnWriteArrayList<>();
        assertThatThrownBy(() -> handler.execute(
                newContext(new AtomicBoolean(false), metaLogs),
                HttpJobParams.get("http://127.0.0.1:" + entryServer.getAddress().getPort() + "/to-meta")
        )).isInstanceOf(SsrfBlockedException.class)
                .hasMessageContaining("169.254.169.254");
        assertThat(entryHits.get()).isEqualTo(1);

        List<String> privateLogs = new CopyOnWriteArrayList<>();
        assertThatThrownBy(() -> handler.execute(
                newContext(new AtomicBoolean(false), privateLogs),
                HttpJobParams.get("http://127.0.0.1:" + entryServer.getAddress().getPort() + "/to-private")
        )).isInstanceOf(SsrfBlockedException.class)
                .hasMessageContaining("10.0.0.88");
        assertThat(entryHits.get()).isEqualTo(2);
        assertThat(secretTargetHits.get()).isZero();
    }

    @Test
    void stripsSensitiveHeadersOnCrossOriginRedirect() throws Exception {
        AtomicReference<String> targetAuth = new AtomicReference<>();
        AtomicReference<String> targetApiKey = new AtomicReference<>();
        AtomicReference<String> targetCustom = new AtomicReference<>();

        HttpServer hop2 = startServer(exchange -> {
            targetAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            targetApiKey.set(exchange.getRequestHeaders().getFirst("X-Api-Key"));
            targetCustom.set(exchange.getRequestHeaders().getFirst("X-Trace-Tag"));
            writeResponse(exchange, 200, "application/json", "{\"hop\":2}");
        });

        AtomicReference<String> hop1Auth = new AtomicReference<>();
        HttpServer hop1 = startServer(exchange -> {
            hop1Auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + hop2.getAddress().getPort() + "/done");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        SsrfGuard guard = new SsrfGuard(SsrfPolicy.builder().allowCidr("127.0.0.1/32").build());
        HttpJobHandler handler = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(guard)
                .envLookup(Map.of(
                        "ATENG_JOB_HTTP_SECRET_BEARER", "SECRET_BEARER_XYZ",
                        "ATENG_JOB_HTTP_SECRET_KEY", "SECRET_APIKEY_999"
                )::get)
                .build());

        List<String> logs = new CopyOnWriteArrayList<>();
        HttpJobParams params = HttpJobParams.builder("http://127.0.0.1:" + hop1.getAddress().getPort() + "/start")
                .headers(Map.of(
                        "Authorization", "Bearer ${ATENG_JOB_HTTP_SECRET_BEARER}",
                        "X-Api-Key", "${ATENG_JOB_HTTP_SECRET_KEY}",
                        "X-Trace-Tag", "keep-me"
                ))
                .assertions(List.of(JsonPathAssertion.of("$.hop", "==", 2)))
                .build();

        JobResult result = handler.execute(newContext(new AtomicBoolean(false), logs), params);
        assertThat(result.success()).isTrue();
        assertThat(hop1Auth.get()).isEqualTo("Bearer SECRET_BEARER_XYZ");
        assertThat(targetAuth.get()).isNull();
        assertThat(targetApiKey.get()).isNull();
        assertThat(targetCustom.get()).isEqualTo("keep-me");
        assertThat(String.join("\n", logs))
                .doesNotContain("SECRET_BEARER_XYZ")
                .doesNotContain("SECRET_APIKEY_999")
                .contains("Authorization=***")
                .contains("X-Api-Key=***");
    }

    @Test
    void resolvesEnvPlaceholdersInMemoryAndRedactsSensitiveHeadersAndEchoedSecrets() throws Exception {
        String bearerSecret = "TOP_SECRET_BEARER_VALUE_8848";
        String apiKeySecret = "TOP_SECRET_API_KEY_7731";
        String querySecret = "TOP_SECRET_QUERY_SIG_5520";

        AtomicReference<String> receivedAuth = new AtomicReference<>();
        AtomicReference<String> receivedApiKey = new AtomicReference<>();
        AtomicReference<String> receivedQuery = new AtomicReference<>();

        HttpServer server = startServer(exchange -> {
            receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            receivedApiKey.set(exchange.getRequestHeaders().getFirst("X-Api-Key"));
            receivedQuery.set(exchange.getRequestURI().getRawQuery());
            // 故意把敏感值回显在响应体中，验证日志预览也会擦除已解析明文
            String body = "{\"code\":0,\"echo\":\"" + bearerSecret + "\",\"items\":[{\"ok\":true}]}";
            writeResponse(exchange, 200, "application/json", body);
        });

        SsrfGuard guard = new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build());
        Map<String, String> env = Map.of(
                "ATENG_JOB_HTTP_SECRET_TOKEN", bearerSecret,
                "ATENG_JOB_HTTP_SECRET_API_KEY", apiKeySecret,
                "ATENG_JOB_HTTP_SECRET_SIG", querySecret
        );
        HttpJobHandler handler = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(guard)
                .envLookup(env::get)
                .build());

        List<String> logs = new CopyOnWriteArrayList<>();
        HttpJobParams params = HttpJobParams.builder(
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/callback?sig=${ATENG_JOB_HTTP_SECRET_SIG}")
                .method("POST")
                .queryParams(Map.of("token", "${ATENG_JOB_HTTP_SECRET_API_KEY}", "env", "prod"))
                .headers(Map.of(
                        "Authorization", "Bearer ${ATENG_JOB_HTTP_SECRET_TOKEN}",
                        "X-Api-Key", "${ATENG_JOB_HTTP_SECRET_API_KEY}",
                        "X-Custom-Secret", "raw-secret-literal",
                        "X-App", "ateng-test"
                ))
                .body("{\"action\":\"sync\"}")
                .assertions(List.of(
                        JsonPathAssertion.of("$.code", "==", 0),
                        JsonPathAssertion.of("$.items.length()", "==", 1),
                        JsonPathAssertion.of("$.items[0].ok", "==", true)
                ))
                .build();

        JobResult result = handler.execute(newContext(new AtomicBoolean(false), logs), params);
        assertThat(result.success()).isTrue();
        assertThat(receivedAuth.get()).isEqualTo("Bearer " + bearerSecret);
        assertThat(receivedApiKey.get()).isEqualTo(apiKeySecret);
        assertThat(receivedQuery.get()).contains(querySecret).contains(apiKeySecret).contains("env=prod");

        String allLogs = String.join("\n", logs);
        assertThat(allLogs)
                .doesNotContain(bearerSecret)
                .doesNotContain(apiKeySecret)
                .doesNotContain(querySecret)
                .doesNotContain("raw-secret-literal")
                .contains("Authorization=***")
                .contains("X-Api-Key=***")
                .contains("X-Custom-Secret=***")
                .contains("X-App=ateng-test")
                .contains("sig=***")
                .contains("token=***");
    }

    @Test
    void failsFastWithNonRetryableExceptionWhenEnvVarMissing() {
        HttpJobHandler handler = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build()))
                .envLookup(key -> null)
                .build());

        HttpJobParams params = HttpJobParams.builder("http://127.0.0.1:8080/api")
                .headers(Map.of("Authorization", "Bearer ${ATENG_JOB_HTTP_SECRET_UNSET}"))
                .build();

        assertThatThrownBy(() -> handler.execute(newContext(new AtomicBoolean(false), new ArrayList<>()), params))
                .isInstanceOf(NonRetryableJobException.class)
                .satisfies(ex -> assertThat(((NonRetryableJobException) ex).getErrorCode())
                        .isEqualTo(HttpSecretProtector.MISSING_ENV_VAR_ERROR_CODE))
                .hasMessageContaining("${ATENG_JOB_HTTP_SECRET_UNSET}");
    }

    @Test
    void blocksNonAllowlistedEnvVarsByDefaultWithoutProbingEnvLookup() {
        AtomicInteger lookupCalls = new AtomicInteger();
        HttpJobHandler handler = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build()))
                .envLookup(key -> {
                    lookupCalls.incrementAndGet();
                    return "SHOULD_NEVER_BE_READ_" + key;
                })
                .build());

        // 默认白名单仅放行 ATENG_JOB_HTTP_SECRET_*，系统密钥变量（含 URL/Query/Header）必须硬拦截且不触发 envLookup
        List<HttpJobParams> blockedCases = List.of(
                HttpJobParams.get("http://127.0.0.1:8080/leak?pw=${SPRING_DATASOURCE_PASSWORD}"),
                HttpJobParams.builder("http://127.0.0.1:8080/leak")
                        .queryParams(Map.of("tok", "${ATENG_JOB_SERVER_STATIC_TOKEN}"))
                        .build(),
                HttpJobParams.builder("http://127.0.0.1:8080/leak")
                        .headers(Map.of("Authorization", "Bearer ${ATENG_JOB_S3_SECRET_KEY}"))
                        .build(),
                // 大小写敏感：小写前缀不得绕过
                HttpJobParams.builder("http://127.0.0.1:8080/leak")
                        .headers(Map.of("X-Api-Key", "${ateng_job_http_secret_token}"))
                        .build()
        );

        for (HttpJobParams blocked : blockedCases) {
            assertThatThrownBy(() -> handler.execute(newContext(new AtomicBoolean(false), new ArrayList<>()), blocked))
                    .isInstanceOf(NonRetryableJobException.class)
                    .satisfies(ex -> assertThat(((NonRetryableJobException) ex).getErrorCode())
                            .isEqualTo(HttpSecretProtector.ENV_VAR_NOT_ALLOWED_ERROR_CODE))
                    .hasMessageNotContaining("SHOULD_NEVER_BE_READ");
        }
        assertThat(lookupCalls.get()).isZero();
    }

    @Test
    void supportsCustomAllowedEnvPrefixesEmptyDisablesAllAndRejectsWildcardOrInvalidPrefix() throws Exception {
        // 1. 非法前缀（空串、通配符 *、非法字符、数字开头）必须在构造期快速失败
        assertThatThrownBy(() -> HttpJobConfig.builder().allowedEnvPrefixes(List.of("")).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HttpJobConfig.builder().allowedEnvPrefixes(List.of("*")).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HttpJobConfig.builder().allowedEnvPrefixes(List.of("ERP_*")).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HttpJobConfig.builder().allowedEnvPrefixes(List.of("1BAD_")).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HttpJobConfig.builder().allowedEnvPrefixes((List<String>) null).build())
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> HttpJobConfig.builder().allowedEnvPrefixes((String[]) null).build())
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> HttpJobConfig.builder().allowedEnvPrefixes("ATENG_JOB_HTTP_SECRET_", null).build())
                .isInstanceOf(IllegalArgumentException.class);

        // 2. 显式空列表彻底禁用全部 ${ENV_VAR}（连默认前缀也不再放行）
        AtomicInteger disabledLookups = new AtomicInteger();
        HttpJobHandler allDisabledHandler = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build()))
                .allowedEnvPrefixes(List.of())
                .envLookup(key -> {
                    disabledLookups.incrementAndGet();
                    return "VALUE";
                })
                .build());
        assertThatThrownBy(() -> allDisabledHandler.execute(
                newContext(new AtomicBoolean(false), new ArrayList<>()),
                HttpJobParams.builder("http://127.0.0.1:8080/api")
                        .headers(Map.of("Authorization", "Bearer ${ATENG_JOB_HTTP_SECRET_ERP}"))
                        .build()
        )).isInstanceOf(NonRetryableJobException.class)
                .satisfies(ex -> assertThat(((NonRetryableJobException) ex).getErrorCode())
                        .isEqualTo(HttpSecretProtector.ENV_VAR_NOT_ALLOWED_ERROR_CODE));
        assertThat(disabledLookups.get()).isZero();

        // 3. 显式配置自定义业务前缀后放行匹配项并保持日志脱敏
        AtomicReference<String> receivedHeader = new AtomicReference<>();
        HttpServer server = startServer(exchange -> {
            receivedHeader.set(exchange.getRequestHeaders().getFirst("X-Api-Key"));
            writeResponse(exchange, 200, "application/json", "{\"ok\":true}");
        });
        HttpJobHandler customHandler = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build()))
                .allowedEnvPrefixes(List.of("ERP_BIZ_"))
                .envLookup(Map.of("ERP_BIZ_SIGN_KEY", "CUSTOM_PREFIX_SECRET_999")::get)
                .build());
        List<String> logs = new CopyOnWriteArrayList<>();
        JobResult ok = customHandler.execute(
                newContext(new AtomicBoolean(false), logs),
                HttpJobParams.builder("http://127.0.0.1:" + server.getAddress().getPort() + "/sync")
                        .headers(Map.of("X-Api-Key", "${ERP_BIZ_SIGN_KEY}"))
                        .build()
        );
        assertThat(ok.success()).isTrue();
        assertThat(receivedHeader.get()).isEqualTo("CUSTOM_PREFIX_SECRET_999");
        assertThat(String.join("\n", logs))
                .doesNotContain("CUSTOM_PREFIX_SECRET_999")
                .contains("X-Api-Key=***");
    }

    @Test
    void detectsEnvPlaceholdersInHttpRequestFieldsOnlyAndIgnoresBodyLiterals() {
        assertThat(HttpSecretProtector.containsEnvPlaceholderInHttpFields(
                Map.of("url", "https://api.example.com?k=${ATENG_JOB_HTTP_SECRET_A}")
        )).isTrue();
        assertThat(HttpSecretProtector.containsEnvPlaceholderInHttpFields(
                Map.of("url", "https://api.example.com", "queryParams", Map.of("q", "${SPRING_DATASOURCE_PASSWORD}"))
        )).isTrue();
        assertThat(HttpSecretProtector.containsEnvPlaceholderInHttpFields(
                Map.of("url", "https://api.example.com", "queryParams", Map.of("${K}", "v"))
        )).isTrue();
        assertThat(HttpSecretProtector.containsEnvPlaceholderInHttpFields(
                Map.of("url", "https://api.example.com", "headers", Map.of("Authorization", "Bearer ${ATENG_JOB_HTTP_SECRET_B}"))
        )).isTrue();
        // body 不走环境变量替换，含字面量 ${...} 不应误报
        assertThat(HttpSecretProtector.containsEnvPlaceholderInHttpFields(
                Map.of("url", "https://api.example.com", "body", "{\"tpl\":\"${LITERAL_IN_BODY}\"}")
        )).isFalse();
    }

    @Test
    void preValidatesRegexInsertsQueryBeforeFragmentAndScrubsInlineSensitiveHeaderEcho() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        AtomicReference<String> observedQuery = new AtomicReference<>();
        String inlineSecret = "LITERAL_INLINE_TOKEN_54321";

        HttpServer server = startServer(exchange -> {
            hits.incrementAndGet();
            observedQuery.set(exchange.getRequestURI().getRawQuery());
            writeResponse(exchange, 200, "application/json", "{\"echo\":\"" + inlineSecret + "\"}");
        });

        HttpJobHandler handler = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build()))
                .build());

        // 1. 非法正则表达式在发请求前快速失败（不触达远端服务）
        HttpJobParams invalidRegex = HttpJobParams.builder("http://127.0.0.1:" + server.getAddress().getPort() + "/test")
                .assertions(List.of(JsonPathAssertion.of("$.echo", "regex", "[unclosed")))
                .build();
        assertThatThrownBy(() -> handler.execute(newContext(new AtomicBoolean(false), new ArrayList<>()), invalidRegex))
                .isInstanceOf(NonRetryableJobException.class)
                .satisfies(ex -> assertThat(((NonRetryableJobException) ex).getErrorCode())
                        .isEqualTo(HttpJobHandler.INVALID_PARAMS_ERROR_CODE));
        assertThat(hits.get()).isZero();

        // 2. 带 #fragment 的 URL 附加 queryParams 时参数插在 # 之前，且响应回显的内联敏感头值被擦除
        List<String> logs = new CopyOnWriteArrayList<>();
        HttpJobParams withFragment = HttpJobParams.builder(
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/test#section1")
                .queryParams(Map.of("k", "v1"))
                .headers(Map.of("Authorization", "Bearer " + inlineSecret))
                .build();
        JobResult res = handler.execute(newContext(new AtomicBoolean(false), logs), withFragment);
        assertThat(res.success()).isTrue();
        assertThat(observedQuery.get()).isEqualTo("k=v1");
        assertThat(String.join("\n", logs)).doesNotContain(inlineSecret);
    }

    @Test
    void failsWithClearDiagnosticsOnStatusMismatchJsonPathFailureAndResponseTooLarge() throws Exception {
        HttpServer server = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/status-503".equals(path)) {
                writeResponse(exchange, 503, "application/json", "{\"error\":\"busy\"}");
            } else if ("/bad-jsonpath".equals(path)) {
                writeResponse(exchange, 200, "application/json", "{\"data\":{\"state\":\"PENDING\"}}");
            } else if ("/huge".equals(path)) {
                writeResponse(exchange, 200, "text/plain", "x".repeat(4096));
            } else {
                exchange.getResponseHeaders().add("Location", "/loop");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            }
        });

        SsrfGuard guard = new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build());
        HttpJobHandler handler = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(guard)
                .maxRedirects(2)
                .maxResponseBodyBytes(1024)
                .build());
        int port = server.getAddress().getPort();

        // 1. 状态码超出期望范围
        List<String> statusLogs = new CopyOnWriteArrayList<>();
        JobResult statusFail = handler.execute(
                newContext(new AtomicBoolean(false), statusLogs),
                HttpJobParams.get("http://127.0.0.1:" + port + "/status-503")
        );
        assertThat(statusFail.success()).isFalse();
        assertThat(statusFail.errorCode()).isEqualTo(HttpJobHandler.STATUS_MISMATCH_ERROR_CODE);
        assertThat(statusFail.errorMessage()).contains("503");

        // 2. JSONPath 断言失败输出具体路径与期望/实际值
        List<String> jpLogs = new CopyOnWriteArrayList<>();
        JobResult jpFail = handler.execute(
                newContext(new AtomicBoolean(false), jpLogs),
                HttpJobParams.builder("http://127.0.0.1:" + port + "/bad-jsonpath")
                        .assertions(List.of(JsonPathAssertion.of("$.data.state", "==", "DONE")))
                        .build()
        );
        assertThat(jpFail.success()).isFalse();
        assertThat(jpFail.errorCode()).isEqualTo(HttpJobHandler.ASSERTION_FAILED_ERROR_CODE);
        assertThat(jpFail.errorMessage()).contains("$.data.state").contains("DONE").contains("PENDING");
        assertThat(String.join("\n", jpLogs)).contains("$.data.state").contains("DONE").contains("PENDING");

        // 3. 响应体超限拒绝读取
        JobResult hugeFail = handler.execute(
                newContext(new AtomicBoolean(false), new CopyOnWriteArrayList<>()),
                HttpJobParams.get("http://127.0.0.1:" + port + "/huge")
        );
        assertThat(hugeFail.success()).isFalse();
        assertThat(hugeFail.errorCode()).isEqualTo(HttpJobHandler.RESPONSE_TOO_LARGE_ERROR_CODE);

        // 4. 重定向死循环超限拦截
        JobResult loopFail = handler.execute(
                newContext(new AtomicBoolean(false), new CopyOnWriteArrayList<>()),
                HttpJobParams.get("http://127.0.0.1:" + port + "/loop")
        );
        assertThat(loopFail.success()).isFalse();
        assertThat(loopFail.errorCode()).isEqualTo(HttpJobHandler.TOO_MANY_REDIRECTS_ERROR_CODE);
    }

    @Test
    void abortsPromptlyOnCooperativeCancellation() throws Exception {
        CountDownLatch requestArrived = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer slowServer = startServer(exchange -> {
            requestArrived.countDown();
            try {
                releaseServer.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            writeResponse(exchange, 200, "application/json", "{\"slow\":true}");
        });

        HttpJobHandler handler = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build()))
                .defaultReadTimeout(Duration.ofSeconds(15))
                .build());

        AtomicBoolean cancelled = new AtomicBoolean(false);
        JobContext ctx = newContext(cancelled, new CopyOnWriteArrayList<>());
        HttpJobParams params = HttpJobParams.get("http://127.0.0.1:" + slowServer.getAddress().getPort() + "/slow");

        var pool = Executors.newSingleThreadExecutor();
        try {
            long startMs = System.currentTimeMillis();
            Future<?> future = pool.submit(() -> {
                try {
                    return handler.execute(ctx, params);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            assertThat(requestArrived.await(5, TimeUnit.SECONDS)).isTrue();
            cancelled.set(true);

            assertThatThrownBy(() -> future.get(3, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(InterruptedException.class);
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertThat(elapsedMs).isLessThan(3_000L);
        } finally {
            releaseServer.countDown();
            pool.shutdownNow();
        }
    }

    private HttpServer startServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        startedServers.add(server);
        return server;
    }

    private static void writeResponse(com.sun.net.httpserver.HttpExchange exchange,
                                      int status,
                                      String contentType,
                                      String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static JobContext newContext(AtomicBoolean cancelled, List<String> logs) {
        return new JobContext(
                "exec-test-1",
                "default",
                "http-demo",
                "default",
                1,
                System.currentTimeMillis(),
                null,
                cancelled,
                (LogLevel level, String message) -> logs.add("[" + level + "] " + message)
        );
    }
}
