package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.transport.http.protocol.WorkerAuthHeaders;
import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;
import io.github.atengk.job.transport.http.protocol.WorkerHmacSigner;
import jakarta.servlet.http.HttpServletRequest;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * {@code /internal/worker/*} 独立三态机器鉴权校验器（{@code NONE} / {@code STATIC_TOKEN} / {@code HMAC_SHA256}）。
 *
 * <p>主流程概览：</p>
 * <ol>
 *   <li>构造期对 {@code STATIC_TOKEN} 与 {@code HMAC_SHA256} 执行严格 fail-fast 密钥校验；</li>
 *   <li>{@code STATIC_TOKEN} 仅核验独立机器 Bearer 令牌，与控制台人机令牌完全隔离；</li>
 *   <li>{@code HMAC_SHA256} 依次校验必选请求头、时间窗防重放、按 {@code WorkerGroup} 定位专属/全局密钥
 *       （已配专属密钥的工作组绝不回退全局密钥）、常量时间验签，最后登记有界 Nonce 防重放窗口，
 *       返回强绑定 {@code WorkerGroup} 的 {@link AuthenticatedWorker}。</li>
 * </ol>
 *
 * <p>并发安全全程基于 {@link java.util.concurrent.locks.ReentrantLock}，零 {@code synchronized}，原生兼容 JDK 21/25 虚拟线程。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerMachineAuthenticator {

    private static final int MAX_NONCE_LENGTH = 128;

    private final WorkerAuthMode mode;
    private final String expectedStaticToken;
    private final String hmacGlobalSecret;
    private final Map<String, String> hmacGroupSecrets;
    private final long maxClockSkewMs;
    private final int maxCachedNonces;
    private final Clock clock;

    // 仅在通过 HMAC 验签后写入的防重放有界 TTL 缓存
    private final BoundedTtlCache<String, Boolean> seenNonces;

    public WorkerMachineAuthenticator(WorkerAuthProperties properties, Clock clock) {
        Objects.requireNonNull(properties, "properties 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.mode = properties.getMode() == null ? WorkerAuthMode.NONE : properties.getMode();
        this.maxClockSkewMs = properties.getHmac().getMaxClockSkew().toMillis();
        this.maxCachedNonces = properties.getHmac().getMaxCachedNonces();
        this.seenNonces = new BoundedTtlCache<>(this.maxCachedNonces);

        if (this.mode == WorkerAuthMode.STATIC_TOKEN) {
            String token = trimToNull(properties.getStaticToken());
            if (token == null) {
                throw new IllegalStateException(
                        "ateng.job.server.worker-auth.mode=STATIC_TOKEN 时必须配置非空 "
                                + "ateng.job.server.worker-auth.static-token"
                                + "（环境变量 ATENG_JOB_SERVER_WORKER_AUTH_STATIC_TOKEN）");
            }
            this.expectedStaticToken = token;
            this.hmacGlobalSecret = null;
            this.hmacGroupSecrets = Map.of();
        } else if (this.mode == WorkerAuthMode.HMAC_SHA256) {
            this.expectedStaticToken = null;
            this.hmacGlobalSecret = trimToNull(properties.getHmac().getGlobalSecret());
            Map<String, String> cleanedGroups = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : properties.getHmac().getGroupSecrets().entrySet()) {
                String group = trimToNull(entry.getKey());
                String secret = trimToNull(entry.getValue());
                if (group == null || secret == null) {
                    throw new IllegalStateException(
                            "ateng.job.server.worker-auth.hmac.group-secrets 中工作组名与密钥均不可为空白");
                }
                cleanedGroups.put(group, secret);
            }
            if (this.hmacGlobalSecret == null && cleanedGroups.isEmpty()) {
                throw new IllegalStateException(
                        "ateng.job.server.worker-auth.mode=HMAC_SHA256 时必须至少配置 global-secret 或一个 group-secrets 密钥");
            }
            this.hmacGroupSecrets = Map.copyOf(cleanedGroups);
        } else {
            this.expectedStaticToken = null;
            this.hmacGlobalSecret = null;
            this.hmacGroupSecrets = Map.of();
        }
    }

    public WorkerAuthMode mode() {
        return mode;
    }

    /**
     * 对 Servlet 机器请求执行鉴权校验。
     *
     * @param request        当前 HTTP 请求
     * @param normalizedPath 标准化请求路径
     * @param rawBody        网络层原始请求体字节（未解压前）
     * @return 已通过鉴权的机器主体
     */
    public AuthenticatedWorker authenticate(HttpServletRequest request, String normalizedPath, byte[] rawBody) {
        Objects.requireNonNull(request, "request 不能为空");
        return authenticate(
                request.getMethod(),
                normalizedPath,
                request.getHeader(WorkerAuthHeaders.AUTHORIZATION),
                request.getHeader(WorkerAuthHeaders.TIMESTAMP),
                request.getHeader(WorkerAuthHeaders.NONCE),
                request.getHeader(WorkerAuthHeaders.WORKER_GROUP),
                request.getHeader(WorkerAuthHeaders.SIGNATURE),
                rawBody
        );
    }

    /**
     * 按三态机器鉴权配置执行校验，便于纯单元测试直接覆盖全安全边界。
     */
    public AuthenticatedWorker authenticate(String method,
                                            String normalizedPath,
                                            String authorizationHeader,
                                            String timestampHeader,
                                            String nonceHeader,
                                            String workerGroupHeader,
                                            String signatureHeader,
                                            byte[] rawBody) {
        return switch (mode) {
            case NONE -> new AuthenticatedWorker(WorkerAuthMode.NONE, null);
            case STATIC_TOKEN -> authenticateStaticToken(authorizationHeader);
            case HMAC_SHA256 -> authenticateHmac(
                    method, normalizedPath, timestampHeader, nonceHeader, workerGroupHeader, signatureHeader, rawBody);
        };
    }

    private AuthenticatedWorker authenticateStaticToken(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.regionMatches(
                true, 0, WorkerAuthHeaders.BEARER_PREFIX, 0, WorkerAuthHeaders.BEARER_PREFIX.length())) {
            throw WorkerRequestException.unauthorized("UNAUTHORIZED", "缺少有效的机器 Bearer 鉴权令牌");
        }
        String candidate = authorizationHeader.substring(WorkerAuthHeaders.BEARER_PREFIX.length()).trim();
        if (candidate.isEmpty() || !WorkerHmacSigner.constantTimeEquals(expectedStaticToken, candidate)) {
            throw WorkerRequestException.unauthorized("UNAUTHORIZED", "机器 Bearer 鉴权令牌无效");
        }
        return new AuthenticatedWorker(WorkerAuthMode.STATIC_TOKEN, null);
    }

    private AuthenticatedWorker authenticateHmac(String method,
                                                 String normalizedPath,
                                                 String timestampHeader,
                                                 String nonceHeader,
                                                 String workerGroupHeader,
                                                 String signatureHeader,
                                                 byte[] rawBody) {
        // 1. 核验必需签名头完整性与长度上限
        String tsText = trimToNull(timestampHeader);
        String nonce = trimToNull(nonceHeader);
        String workerGroup = trimToNull(workerGroupHeader);
        String signature = trimToNull(signatureHeader);
        if (tsText == null || nonce == null || workerGroup == null || signature == null) {
            throw WorkerRequestException.unauthorized(
                    "UNAUTHORIZED", "缺少必需的 HMAC 机器鉴权请求头（Timestamp/Nonce/Worker-Group/Signature）");
        }
        if (nonce.length() > MAX_NONCE_LENGTH || workerGroup.length() > JobInputValidator.MAX_WORKER_GROUP_LENGTH) {
            throw WorkerRequestException.unauthorized("UNAUTHORIZED", "机器鉴权请求头长度超限");
        }

        long timestampMs;
        try {
            timestampMs = Long.parseLong(tsText);
        } catch (NumberFormatException ex) {
            throw WorkerRequestException.unauthorized("UNAUTHORIZED", "X-Ateng-Worker-Timestamp 必须为 UTC 毫秒整数");
        }

        // 2. 时间窗防重放校验（拒绝非正时间戳并规避 Long.MIN_VALUE 减法溢出）
        if (timestampMs <= 0L) {
            throw WorkerRequestException.unauthorized("AUTH_TIMESTAMP_EXPIRED", "请求时间戳必须为正 UTC 毫秒值");
        }
        long nowMs = clock.millis();
        long skewMs = nowMs >= timestampMs ? (nowMs - timestampMs) : (timestampMs - nowMs);
        if (skewMs < 0L || skewMs > maxClockSkewMs) {
            throw WorkerRequestException.unauthorized(
                    "AUTH_TIMESTAMP_EXPIRED",
                    "请求时间戳超出服务端允许偏移窗口（maxClockSkewMs=" + maxClockSkewMs + "）");
        }

        // 3. 按 WorkerGroup 定位密钥：已配置专属密钥的工作组严格隔离，绝不回退 global-secret
        String secret = resolveSecretForGroup(workerGroup);
        if (secret == null) {
            throw WorkerRequestException.forbidden(
                    "WORKER_GROUP_FORBIDDEN", "工作组 [" + workerGroup + "] 未配置授权机器密钥");
        }

        // 4. 常量时间校验 HMAC-SHA256 签名（覆盖方法、路径、时间戳、Nonce、工作组与原始请求体摘要）
        boolean valid = WorkerHmacSigner.verify(
                secret, method, normalizedPath, timestampMs, nonce, workerGroup, rawBody, signature);
        if (!valid) {
            throw WorkerRequestException.unauthorized("AUTH_INVALID_SIGNATURE", "HMAC-SHA256 机器签名校验失败");
        }

        // 5. 验签通过后再登记 Nonce 防重放窗口，防止未认证流量灌爆缓存
        registerNonceOrRejectReplay(workerGroup, nonce, nowMs);
        return new AuthenticatedWorker(WorkerAuthMode.HMAC_SHA256, workerGroup);
    }

    private String resolveSecretForGroup(String workerGroup) {
        if (hmacGroupSecrets.containsKey(workerGroup)) {
            return hmacGroupSecrets.get(workerGroup);
        }
        return hmacGlobalSecret;
    }

    private void registerNonceOrRejectReplay(String workerGroup, String nonce, long nowMs) {
        String key = workerGroup + "\0" + nonce;
        long window = maxClockSkewMs > Long.MAX_VALUE / 2L ? Long.MAX_VALUE : maxClockSkewMs * 2L;
        long expireAt = nowMs > Long.MAX_VALUE - window ? Long.MAX_VALUE : nowMs + window;
        if (!seenNonces.putIfAbsentOrExpired(key, Boolean.TRUE, nowMs, expireAt)) {
            throw WorkerRequestException.unauthorized("AUTH_NONCE_REPLAYED", "检测到重复 Nonce 重放请求");
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
