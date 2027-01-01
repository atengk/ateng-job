package io.github.atengk.job.transport.http;

import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.transport.http.protocol.WorkerAuthHeaders;
import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;
import io.github.atengk.job.transport.http.protocol.WorkerErrorResponse;
import io.github.atengk.job.transport.http.protocol.WorkerHmacSigner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

/**
 * 基于纯 JDK 17 {@link HttpClient} 的跨库机器通信执行器（零 Netty、零 Spring、零数据库、零 {@code synchronized}）。
 *
 * <p>主流程概览：</p>
 * <ol>
 *   <li>将载荷编码为 UTF-8 JSON，并在允许且达到阈值时透明启用 {@code gzip} 压缩；</li>
 *   <li>按 {@link HubEndpointRouter} 选择当前健康中心候选列表，支持单轮内多中心故障无缝切流；</li>
 *   <li>每次发送重新生成时间戳与随机 Nonce 对网络层原始字节完成 {@code HMAC_SHA256} 签名（同时保留相同
 *       {@code Idempotency-Key}），防止重试被服务端防重放拦截；</li>
 *   <li>仅对网络异常与 408/429/5xx 执行有限次指数退避重试，4xx 鉴权/业务拒绝立即返回不重试；</li>
 *   <li>线程收到中断信号时立刻停止并恢复中断标记，保障长轮询在优雅停机时瞬时退出。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerHttpClient {

    private static final Logger log = LoggerFactory.getLogger(WorkerHttpClient.class);

    private final HttpPullTransportConfig config;
    private final HubEndpointRouter router;
    private final HttpClient httpClient;
    private final JobJsonCodec jsonCodec;
    private final Clock authClock;

    public WorkerHttpClient(HttpPullTransportConfig config) {
        this(config, new HubEndpointRouter(
                config.serverUrls(),
                config.circuitBreakerFailureThreshold(),
                config.circuitBreakerOpenDuration()));
    }

    WorkerHttpClient(HttpPullTransportConfig config, HubEndpointRouter router) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.router = Objects.requireNonNull(router, "router 不能为空");
        this.jsonCodec = config.jsonCodec();
        this.authClock = config.authClock();
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public HubEndpointRouter router() {
        return router;
    }

    /**
     * 发送一次 POST JSON 机器请求（支持多中心切流、可选 gzip 压缩、HMAC 鉴权与有限次指数退避重试）。
     *
     * @param canonicalPath  协议标准路径（如 {@code /internal/worker/claim}）
     * @param workerGroup    本次请求关联的工作组名称
     * @param payload        待序列化请求体对象
     * @param responseType   期望反序列化的响应类型（为 {@link Void#TYPE} 或 {@code Void.class} 时忽略体）
     * @param timeout        单次 HTTP 请求超时时长
     * @param retryable      是否启用有限次指数退避重试（用于 {@code complete}/{@code retry}/{@code logs}/{@code register}）
     * @param allowGzip      是否允许对达到阈值的请求体启用 {@code gzip} 压缩
     * @param idempotencyKey 可选幂等键（重试轮次间保持不变）
     * @return 反序列化后的响应对象；{@code Void.class} 返回 {@code null}
     * @throws InterruptedException 线程在等待响应或退避期间被中断时原样抛出，供调用方快速收口停机
     */
    public <R> R postJson(String canonicalPath,
                          String workerGroup,
                          Object payload,
                          Class<R> responseType,
                          Duration timeout,
                          boolean retryable,
                          boolean allowGzip,
                          String idempotencyKey) throws InterruptedException {
        return postJson(canonicalPath, workerGroup, payload, responseType, timeout,
                retryable, allowGzip, idempotencyKey, true);
    }

    /**
     * 发送一次 POST JSON 机器请求，显式控制对发包后不确定结果（如读超时、500/502/504）是否切流至次选中心。
     *
     * <p>当 {@code failoverOnAmbiguousError=false}（适用于无幂等保护的远端写入）时，仅对建连前故障
     * （如 {@link ConnectException}）与 {@code 503} 执行多中心切流，杜绝发包后读超时静默双写。</p>
     */
    public <R> R postJson(String canonicalPath,
                          String workerGroup,
                          Object payload,
                          Class<R> responseType,
                          Duration timeout,
                          boolean retryable,
                          boolean allowGzip,
                          String idempotencyKey,
                          boolean failoverOnAmbiguousError) throws InterruptedException {
        byte[] jsonBytes = jsonCodec.toJson(payload).getBytes(StandardCharsets.UTF_8);
        boolean gzip = allowGzip && config.gzipLogsEnabled() && jsonBytes.length >= config.gzipMinBytes();
        byte[] wireBody = gzip ? compressGzip(jsonBytes) : jsonBytes;
        Duration effectiveTimeout = timeout != null ? timeout : config.requestTimeout();

        int maxRounds = retryable ? (1 + config.maxRetries()) : 1;
        long backoffMs = config.retryInitialBackoff().toMillis();
        long maxBackoffMs = config.retryMaxBackoff().toMillis();
        HttpTransportException lastFailure = null;

        for (int round = 1; round <= maxRounds; round++) {
            List<URI> candidates = router.selectCandidates();
            for (URI baseUri : candidates) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("HTTP 传输线程已中断");
                }
                try {
                    HttpRequest request = buildPostRequest(
                            baseUri, canonicalPath, workerGroup, wireBody, gzip, idempotencyKey, effectiveTimeout);
                    HttpResponse<String> response = httpClient.send(
                            request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    int status = response.statusCode();
                    if (status >= 200 && status < 300) {
                        router.recordSuccess(baseUri);
                        if (responseType == null || responseType == Void.class || responseType == void.class) {
                            return null;
                        }
                        String body = response.body();
                        if (body == null || body.isBlank()) {
                            return null;
                        }
                        return jsonCodec.fromJson(body, responseType);
                    }
                    HttpTransportException httpEx = toHttpException(status, response.body(), canonicalPath);
                    if (httpEx.isRetryable()) {
                        // 仅 5xx 服务端不可用计入中心熔断；429 限流不误熔断健康节点
                        if (status >= 500) {
                            router.recordFailure(baseUri);
                        }
                        lastFailure = httpEx;
                        // 不允许模糊切流的非幂等写仅对 503 过载/停机拒绝切流，防止 500/502/504 已落盘后双写
                        if (!failoverOnAmbiguousError && status != 503) {
                            throw httpEx;
                        }
                        log.debug("中心 [{}] 请求 {} 返回可重试状态 {}，尝试切换候选中心或退避重试 (round={}/{})",
                                baseUri, canonicalPath, status, round, maxRounds);
                        continue;
                    }
                    // 4xx（除 408/429）说明中心健康在线但请求被鉴权或参数拒绝，绝不重试亦不熔断中心
                    router.recordSuccess(baseUri);
                    throw httpEx;
                } catch (IOException ex) {
                    router.recordFailure(baseUri);
                    String failureDetail = describeIoFailure(ex);
                    lastFailure = new HttpTransportException(
                            0, "NETWORK_ERROR",
                            "调用中心 [" + baseUri + canonicalPath + "] 网络失败: " + failureDetail, ex);
                    // 不允许模糊切流的非幂等请求仅在建连前故障（如中心宕机 ConnectException）切流，发包后读超时立即上抛防双写
                    if (!failoverOnAmbiguousError && !isPreDispatchConnectFailure(ex)) {
                        throw lastFailure;
                    }
                    log.debug("中心 [{}] 请求 {} 网络故障 ({})，尝试切流或重试 (round={}/{})",
                            baseUri, canonicalPath, failureDetail, round, maxRounds);
                }
            }

            if (round < maxRounds) {
                Thread.sleep(backoffMs);
                backoffMs = Math.min(maxBackoffMs, backoffMs * 2L);
            }
        }

        if (lastFailure != null) {
            throw lastFailure;
        }
        throw new HttpTransportException(0, "NO_AVAILABLE_HUB", "未找到可用的调度中心地址: " + canonicalPath);
    }

    private HttpRequest buildPostRequest(URI baseUri,
                                         String canonicalPath,
                                         String workerGroup,
                                         byte[] wireBody,
                                         boolean gzip,
                                         String idempotencyKey,
                                         Duration timeout) {
        URI targetUri = URI.create(baseUri.toString() + canonicalPath);
        HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri)
                .timeout(timeout)
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("Accept", "application/json");
        if (gzip) {
            builder.header(WorkerAuthHeaders.CONTENT_ENCODING, WorkerAuthHeaders.GZIP_ENCODING);
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            builder.header(WorkerAuthHeaders.IDEMPOTENCY_KEY, idempotencyKey.trim());
        }

        WorkerAuthConfig auth = config.authConfig();
        if (auth.mode() == WorkerAuthMode.STATIC_TOKEN) {
            builder.header(WorkerAuthHeaders.AUTHORIZATION, WorkerAuthHeaders.BEARER_PREFIX + auth.staticToken());
        } else if (auth.mode() == WorkerAuthMode.HMAC_SHA256) {
            String authGroup = auth.resolveAuthWorkerGroup(workerGroup);
            String secret = auth.resolveHmacSecret(authGroup);
            long timestampMs = authClock.millis();
            String nonce = UUID.randomUUID().toString();
            String signature = WorkerHmacSigner.sign(
                    secret, "POST", canonicalPath, timestampMs, nonce, authGroup, wireBody);
            builder.header(WorkerAuthHeaders.TIMESTAMP, String.valueOf(timestampMs));
            builder.header(WorkerAuthHeaders.NONCE, nonce);
            builder.header(WorkerAuthHeaders.WORKER_GROUP, authGroup);
            builder.header(WorkerAuthHeaders.SIGNATURE, signature);
        }
        return builder.POST(HttpRequest.BodyPublishers.ofByteArray(wireBody)).build();
    }

    private HttpTransportException toHttpException(int status, String responseBody, String path) {
        String code = "HTTP_" + status;
        String message = "中心返回错误状态 " + status + " (" + path + ")";
        if (responseBody != null && !responseBody.isBlank()) {
            try {
                WorkerErrorResponse parsed = jsonCodec.fromJson(responseBody, WorkerErrorResponse.class);
                if (parsed != null) {
                    if (parsed.code() != null && !parsed.code().isBlank()) {
                        code = parsed.code();
                    }
                    if (parsed.message() != null && !parsed.message().isBlank()) {
                        message = parsed.message();
                    }
                }
            } catch (RuntimeException ignored) {
                // 非结构化响应（如反代 502 HTML）保留简洁状态码摘要
            }
        }
        return new HttpTransportException(status, code, message);
    }

    /**
     * 归一化描述网络 {@link IOException}：沿 {@code cause} 链提取首个非空异常文案并附带异常类名，
     * 规避 JDK {@code HttpClient} 在 {@link ConnectException#getMessage()} 为 {@code null} 时拼出 {@code 网络失败: null}。
     */
    static String describeIoFailure(IOException ex) {
        if (ex == null) {
            return "IOException";
        }
        String topType = ex.getClass().getSimpleName();
        String topMsg = ex.getMessage();
        if (topMsg != null && !topMsg.isBlank()) {
            return topType + ": " + topMsg.trim();
        }
        Throwable cursor = ex.getCause();
        Throwable deepestDistinctCause = null;
        int depth = 0;
        while (cursor != null && depth < 8) {
            String causeMsg = cursor.getMessage();
            String causeType = cursor.getClass().getSimpleName();
            if (causeMsg != null && !causeMsg.isBlank()) {
                if (causeType.equals(topType)) {
                    return topType + ": " + causeMsg.trim();
                }
                return topType + " (" + causeType + ": " + causeMsg.trim() + ")";
            }
            if (!causeType.equals(topType)) {
                deepestDistinctCause = cursor;
            }
            cursor = cursor.getCause();
            depth++;
        }
        if (deepestDistinctCause != null) {
            return topType + " (" + deepestDistinctCause.getClass().getSimpleName() + ")";
        }
        return topType;
    }

    private static boolean isPreDispatchConnectFailure(Throwable ex) {
        Throwable cursor = ex;
        int depth = 0;
        while (cursor != null && depth < 8) {
            if (cursor instanceof ConnectException
                    || cursor instanceof HttpConnectTimeoutException
                    || cursor instanceof UnknownHostException
                    || cursor instanceof NoRouteToHostException) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    private static byte[] compressGzip(byte[] source) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(128, source.length / 2));
            try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
                gzip.write(source);
            }
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("gzip 压缩执行日志请求体失败", ex);
        }
    }
}
