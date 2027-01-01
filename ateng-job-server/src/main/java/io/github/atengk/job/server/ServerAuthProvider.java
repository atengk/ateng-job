package io.github.atengk.job.server;

import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.server.token.AccessTokenAuthContext;
import io.github.atengk.job.server.token.AccessTokenRecord;
import io.github.atengk.job.server.token.AccessTokenStore;
import io.github.atengk.job.server.token.ServerAccessTokenCrypto;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 独立 {@code ateng-job-server} 五态轻鉴权适配器（{@code NONE} / {@code STATIC_TOKEN} /
 * {@code ACCESS_TOKEN} / {@code TRUSTED_HEADER} / {@code TRUSTED_HEADER_OR_ACCESS_TOKEN}，
 * ADR-0008 / ADR-0014）。
 *
 * <p>严格遵循永不自建用户/密码/角色 RBAC 体系红线：静态令牌与网关共享密钥均预摘要为定长 SHA-256 并使用
 * {@link ServerAccessTokenCrypto#constantTimeEquals(byte[], byte[])} 常量时间比对；{@code ACCESS_TOKEN}
 * 与复合模式在常量时间校验引导根令牌之后，经 {@code UNIQUE(token_hash)} 直查单表 {@code ateng_job_access_token}，
 * 保障多副本集群吊销 0 秒生效并对 {@code last_used_at} 实施 5 分钟级低频节流刷新；复合模式以代理共享密钥头
 * 是否存在作为不可逆分流边界，并向请求属性写入 {@link ServerAuthChannel} 供多租户解析器收口代理头信任。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class ServerAuthProvider implements AtengJobAuthProvider {

    /**
     * 服务端内部请求属性键：仅由 {@link #resolve(HttpServletRequest)} 写入，供控制器与能力位判断使用。
     */
    public static final String REQUEST_AUTH_CONTEXT_ATTR =
            ServerAuthProvider.class.getName() + ".ACCESS_TOKEN_AUTH_CONTEXT";

    /**
     * 服务端内部请求属性键：记录本次请求实际通过认证的 {@link ServerAuthChannel}，
     * 供 {@link HeaderTenantScopeResolver} 实施单请求级代理头信任隔离。
     */
    public static final String REQUEST_AUTH_CHANNEL_ATTR =
            ServerAuthProvider.class.getName() + ".AUTH_CHANNEL";

    static final long LAST_USED_THROTTLE_MS = 5L * 60L * 1000L;

    private static final Logger log = LoggerFactory.getLogger(ServerAuthProvider.class);
    private static final String BEARER_PREFIX = "Bearer ";
    private static final int MAX_LAST_TOUCH_CACHE_SIZE = 4096;

    private final ServerAuthMode mode;
    private final byte[] expectedStaticTokenHash;
    private final String staticPrincipalId;
    private final String staticDisplayName;
    private final ServerAuthProperties.TrustedHeader trustedHeader;
    private final byte[] expectedSharedSecretHash;
    private final Set<JobPermission> defaultTrustedPermissions;
    private final AccessTokenStore accessTokenStore;
    private final Clock clock;
    private final ConcurrentHashMap<String, Long> lastTouchCache = new ConcurrentHashMap<>();

    public ServerAuthProvider(ServerAuthProperties properties) {
        this(properties, null, Clock.systemUTC());
    }

    public ServerAuthProvider(ServerAuthProperties properties,
                              AccessTokenStore accessTokenStore,
                              Clock clock) {
        Objects.requireNonNull(properties, "properties 不能为空");
        ServerAuthProperties.Auth auth = properties.getAuth();
        this.mode = auth.getMode() == null ? ServerAuthMode.NONE : auth.getMode();
        this.staticPrincipalId = auth.getStaticTokenPrincipalId();
        this.staticDisplayName = auth.getStaticTokenDisplayName();
        this.trustedHeader = auth.getTrustedHeader();
        this.clock = clock == null ? Clock.systemUTC() : clock;

        if (this.mode == ServerAuthMode.STATIC_TOKEN || this.mode.supportsAccessTokens()) {
            String token = auth.getStaticToken();
            if (token == null || token.isBlank()) {
                throw new IllegalStateException(
                        "ateng.job.server.auth.mode=" + this.mode.name()
                                + " 时必须配置非空 ateng.job.server.auth.static-token（环境变量 ATENG_JOB_SERVER_STATIC_TOKEN）");
            }
            this.expectedStaticTokenHash = ServerAccessTokenCrypto.sha256Bytes(token.trim());
        } else {
            this.expectedStaticTokenHash = null;
        }

        if (this.mode.supportsAccessTokens()) {
            if (accessTokenStore == null) {
                throw new IllegalStateException(
                        "ateng.job.server.auth.mode=" + this.mode.name() + " 时必须装配 AccessTokenStore");
            }
            this.accessTokenStore = accessTokenStore;
        } else {
            this.accessTokenStore = null;
        }

        String sharedSecret = this.trustedHeader.getSharedSecret();
        if (this.mode == ServerAuthMode.TRUSTED_HEADER_OR_ACCESS_TOKEN
                && (sharedSecret == null || sharedSecret.isBlank())) {
            throw new IllegalStateException(
                    "ateng.job.server.auth.mode=TRUSTED_HEADER_OR_ACCESS_TOKEN 时必须同时配置非空 "
                            + "ateng.job.server.auth.trusted-header.shared-secret（环境变量 ATENG_JOB_SERVER_TRUSTED_SECRET）");
        }
        this.expectedSharedSecretHash = (sharedSecret == null || sharedSecret.isBlank())
                ? null
                : ServerAccessTokenCrypto.sha256Bytes(sharedSecret.trim());
        this.defaultTrustedPermissions = parsePermissions(this.trustedHeader.getDefaultPermissions());
    }

    @Override
    public Optional<JobPrincipal> resolve(HttpServletRequest request) {
        if (request != null) {
            // 每次解析入口强制清除历史请求属性，杜绝内部转发或复用场景的上下文串扰
            request.removeAttribute(REQUEST_AUTH_CONTEXT_ATTR);
            request.removeAttribute(REQUEST_AUTH_CHANNEL_ATTR);
        }
        return switch (mode) {
            case NONE -> {
                markAuthChannel(request, ServerAuthChannel.NONE);
                yield Optional.of(new JobPrincipal(
                        "server-anonymous", "Anonymous (NONE)", JobPermission.all(), Set.of()));
            }
            case STATIC_TOKEN -> resolveStaticToken(request);
            case ACCESS_TOKEN -> resolveAccessToken(request);
            case TRUSTED_HEADER -> resolveTrustedHeader(request);
            case TRUSTED_HEADER_OR_ACCESS_TOKEN -> resolveComposite(request);
        };
    }

    @Override
    public String mode() {
        return mode.code();
    }

    @Override
    public boolean canManageAccessTokens(HttpServletRequest request, JobPrincipal principal) {
        if (!mode.supportsAccessTokens() || request == null) {
            return false;
        }
        Object raw = request.getAttribute(REQUEST_AUTH_CONTEXT_ATTR);
        return raw instanceof AccessTokenAuthContext ctx && ctx.canManageTokens();
    }

    public ServerAuthMode authMode() {
        return mode;
    }

    private Optional<JobPrincipal> resolveComposite(HttpServletRequest request) {
        if (request == null) {
            return Optional.empty();
        }
        // 只要携带了代理共享密钥头（即使为空白串），即不可逆锁定在 TRUSTED_HEADER 分支，绝不降级重试 ACCESS_TOKEN
        if (request.getHeader(trustedHeader.getSharedSecretHeader()) != null) {
            return resolveTrustedHeader(request);
        }
        return resolveAccessToken(request);
    }

    private Optional<JobPrincipal> resolveStaticToken(HttpServletRequest request) {
        String candidate = extractBearerToken(request);
        if (candidate == null) {
            return Optional.empty();
        }
        if (!constantTimeHashEquals(candidate, expectedStaticTokenHash)) {
            return Optional.empty();
        }
        markAuthChannel(request, ServerAuthChannel.STATIC_TOKEN);
        return Optional.of(new JobPrincipal(
                staticPrincipalId, staticDisplayName, JobPermission.all(), Set.of()));
    }

    private Optional<JobPrincipal> resolveAccessToken(HttpServletRequest request) {
        String candidate = extractBearerToken(request);
        if (candidate == null) {
            return Optional.empty();
        }
        // 1. 优先常量时间核验环境变量引导根令牌（永不可在 UI 吊销，保障防锁死入口）
        if (constantTimeHashEquals(candidate, expectedStaticTokenHash)) {
            JobPrincipal rootPrincipal = new JobPrincipal(
                    staticPrincipalId, staticDisplayName, JobPermission.all(), Set.of());
            markAuthChannel(request, ServerAuthChannel.ACCESS_TOKEN);
            request.setAttribute(
                    REQUEST_AUTH_CONTEXT_ATTR,
                    new AccessTokenAuthContext(true, null, true, rootPrincipal)
            );
            return Optional.of(rootPrincipal);
        }

        // 2. 按 SHA-256 唯一索引直查托管令牌表，多副本吊销 0 秒全局生效
        String tokenHash = ServerAccessTokenCrypto.sha256Hex(candidate);
        Optional<AccessTokenRecord> found = accessTokenStore.findByTokenHash(tokenHash);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccessTokenRecord record = found.get();
        long nowMs = clock.millis();
        if (!record.isActiveAt(nowMs)) {
            return Optional.empty();
        }

        // 3. 低频节流刷新最近使用时间（5 分钟窗口，异常绝不阻断正常请求鉴权）
        touchLastUsedAtThrottled(record.id(), record.lastUsedAt(), nowMs);

        // 4. 纵深防御复核 ADR-0014 管理权铁律：即使数据库记录被手工篡改，也仅对全 6 权限且不限工作组的令牌授予管理权
        boolean effectiveCanManageTokens = record.hasEffectiveTokenManagement();

        JobPrincipal principal = new JobPrincipal(
                record.principalId(),
                record.displayName(),
                record.permissions(),
                record.allowedWorkerGroups()
        );
        markAuthChannel(request, ServerAuthChannel.ACCESS_TOKEN);
        request.setAttribute(
                REQUEST_AUTH_CONTEXT_ATTR,
                new AccessTokenAuthContext(false, record.id(), effectiveCanManageTokens, principal)
        );
        return Optional.of(principal);
    }

    private void touchLastUsedAtThrottled(String tokenId, Long dbLastUsedAt, long nowMs) {
        if (dbLastUsedAt != null && nowMs >= dbLastUsedAt && (nowMs - dbLastUsedAt) < LAST_USED_THROTTLE_MS) {
            return;
        }
        Long cached = lastTouchCache.get(tokenId);
        if (cached != null && nowMs >= cached && (nowMs - cached) < LAST_USED_THROTTLE_MS) {
            return;
        }
        if (lastTouchCache.size() >= MAX_LAST_TOUCH_CACHE_SIZE) {
            lastTouchCache.clear();
        }
        boolean[] claimed = new boolean[]{false};
        lastTouchCache.compute(tokenId, (k, prev) -> {
            if (prev != null && nowMs >= prev && (nowMs - prev) < LAST_USED_THROTTLE_MS) {
                return prev;
            }
            claimed[0] = true;
            return nowMs;
        });
        if (!claimed[0]) {
            return;
        }
        try {
            accessTokenStore.touchLastUsedAt(tokenId, nowMs, nowMs - LAST_USED_THROTTLE_MS);
        } catch (RuntimeException ex) {
            lastTouchCache.remove(tokenId, nowMs);
            log.debug("节流刷新托管 AccessToken 最近使用时间失败，已忽略: id={}", tokenId, ex);
        }
    }

    private Optional<JobPrincipal> resolveTrustedHeader(HttpServletRequest request) {
        if (request == null) {
            return Optional.empty();
        }
        // 1. 若配置网关共享密钥，先校验代理来源防止客户端直连伪造身份头
        if (expectedSharedSecretHash != null) {
            String presentedSecret = request.getHeader(trustedHeader.getSharedSecretHeader());
            if (presentedSecret == null || !constantTimeHashEquals(presentedSecret.trim(), expectedSharedSecretHash)) {
                return Optional.empty();
            }
        }
        // 2. 提取必填用户标识
        String userId = request.getHeader(trustedHeader.getUserHeader());
        if (userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        String displayName = request.getHeader(trustedHeader.getDisplayNameHeader());
        if (displayName == null || displayName.isBlank()) {
            displayName = userId.trim();
        }
        // 3. 解析权限集合：缺失请求头时回落最小默认权限；显式提供但为空或全非法时保持空集合防提权
        String rawPermissions = request.getHeader(trustedHeader.getPermissionsHeader());
        Set<JobPermission> permissions = (rawPermissions == null)
                ? defaultTrustedPermissions
                : parsePermissions(List.of(rawPermissions.split(",")));

        // 4. 解析可选工作组数据域
        Set<String> allowedGroups = parseWorkerGroups(request.getHeader(trustedHeader.getWorkerGroupsHeader()));
        markAuthChannel(request, ServerAuthChannel.TRUSTED_HEADER);
        return Optional.of(new JobPrincipal(userId.trim(), displayName.trim(), permissions, allowedGroups));
    }

    private static void markAuthChannel(HttpServletRequest request, ServerAuthChannel channel) {
        if (request != null && channel != null) {
            request.setAttribute(REQUEST_AUTH_CHANNEL_ATTR, channel);
        }
    }

    private static String extractBearerToken(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return null;
        }
        String candidate = authHeader.substring(BEARER_PREFIX.length()).trim();
        return candidate.isEmpty() ? null : candidate;
    }

    private static Set<JobPermission> parsePermissions(List<String> rawItems) {
        if (rawItems == null || rawItems.isEmpty()) {
            return Set.of();
        }
        Set<JobPermission> result = EnumSet.noneOf(JobPermission.class);
        for (String item : rawItems) {
            if (item == null) {
                continue;
            }
            for (String token : item.split(",")) {
                String trimmed = token.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if ("*".equals(trimmed)) {
                    return JobPermission.all();
                }
                JobPermission.fromCode(trimmed).ifPresent(result::add);
            }
        }
        return result.isEmpty() ? Set.of() : Set.copyOf(result);
    }

    private static Set<String> parseWorkerGroups(String rawGroups) {
        if (rawGroups == null || rawGroups.isBlank()) {
            return Set.of();
        }
        Set<String> groups = new LinkedHashSet<>();
        for (String part : rawGroups.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                groups.add(trimmed);
            }
        }
        return groups.isEmpty() ? Set.of() : Set.copyOf(groups);
    }

    private static boolean constantTimeHashEquals(String candidate, byte[] expectedHash) {
        return expectedHash != null
                && ServerAccessTokenCrypto.constantTimeEquals(
                ServerAccessTokenCrypto.sha256Bytes(candidate), expectedHash);
    }
}
