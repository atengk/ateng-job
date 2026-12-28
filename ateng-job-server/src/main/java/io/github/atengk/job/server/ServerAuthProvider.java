package io.github.atengk.job.server;

import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import jakarta.servlet.http.HttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 独立 {@code ateng-job-server} 无表配置级三态轻鉴权适配器（{@code NONE} / {@code STATIC_TOKEN} / {@code TRUSTED_HEADER}）。
 *
 * <p>严格遵循 ADR-0008 零自建用户/RBAC 表红线；令牌与可选网关共享密钥校验均采用
 * {@link MessageDigest#isEqual(byte[], byte[])} 常量时间比对以防御时序侧信道攻击。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class ServerAuthProvider implements AtengJobAuthProvider {

    private static final String BEARER_PREFIX = "Bearer ";

    private final ServerAuthMode mode;
    private final byte[] expectedStaticTokenBytes;
    private final String staticPrincipalId;
    private final String staticDisplayName;
    private final ServerAuthProperties.TrustedHeader trustedHeader;
    private final byte[] expectedSharedSecretBytes;
    private final Set<JobPermission> defaultTrustedPermissions;

    public ServerAuthProvider(ServerAuthProperties properties) {
        Objects.requireNonNull(properties, "properties 不能为空");
        ServerAuthProperties.Auth auth = properties.getAuth();
        this.mode = auth.getMode() == null ? ServerAuthMode.NONE : auth.getMode();
        this.staticPrincipalId = auth.getStaticTokenPrincipalId();
        this.staticDisplayName = auth.getStaticTokenDisplayName();
        this.trustedHeader = auth.getTrustedHeader();

        if (this.mode == ServerAuthMode.STATIC_TOKEN) {
            String token = auth.getStaticToken();
            if (token == null || token.isBlank()) {
                throw new IllegalStateException(
                        "ateng.job.server.auth.mode=STATIC_TOKEN 时必须配置非空 ateng.job.server.auth.static-token（环境变量 ATENG_JOB_SERVER_STATIC_TOKEN）");
            }
            this.expectedStaticTokenBytes = token.trim().getBytes(StandardCharsets.UTF_8);
        } else {
            this.expectedStaticTokenBytes = null;
        }

        String sharedSecret = this.trustedHeader.getSharedSecret();
        this.expectedSharedSecretBytes = (sharedSecret == null || sharedSecret.isBlank())
                ? null
                : sharedSecret.trim().getBytes(StandardCharsets.UTF_8);
        this.defaultTrustedPermissions = parsePermissions(this.trustedHeader.getDefaultPermissions());
    }

    @Override
    public Optional<JobPrincipal> resolve(HttpServletRequest request) {
        return switch (mode) {
            case NONE -> Optional.of(new JobPrincipal(
                    "server-anonymous", "Anonymous (NONE)", JobPermission.all(), Set.of()));
            case STATIC_TOKEN -> resolveStaticToken(request);
            case TRUSTED_HEADER -> resolveTrustedHeader(request);
        };
    }

    @Override
    public String mode() {
        return switch (mode) {
            case NONE -> "server-none";
            case STATIC_TOKEN -> "server-static-token";
            case TRUSTED_HEADER -> "server-trusted-header";
        };
    }

    public ServerAuthMode authMode() {
        return mode;
    }

    private Optional<JobPrincipal> resolveStaticToken(HttpServletRequest request) {
        if (request == null) {
            return Optional.empty();
        }
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return Optional.empty();
        }
        String candidate = authHeader.substring(BEARER_PREFIX.length()).trim();
        if (candidate.isEmpty()) {
            return Optional.empty();
        }
        if (!constantTimeEquals(candidate, expectedStaticTokenBytes)) {
            return Optional.empty();
        }
        return Optional.of(new JobPrincipal(
                staticPrincipalId, staticDisplayName, JobPermission.all(), Set.of()));
    }

    private Optional<JobPrincipal> resolveTrustedHeader(HttpServletRequest request) {
        if (request == null) {
            return Optional.empty();
        }
        // 1. 若配置网关共享密钥，先校验代理来源防止客户端直连伪造身份头
        if (expectedSharedSecretBytes != null) {
            String presentedSecret = request.getHeader(trustedHeader.getSharedSecretHeader());
            if (presentedSecret == null || !constantTimeEquals(presentedSecret.trim(), expectedSharedSecretBytes)) {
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
        return Optional.of(new JobPrincipal(userId.trim(), displayName.trim(), permissions, allowedGroups));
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

    private static boolean constantTimeEquals(String candidate, byte[] expectedBytes) {
        return expectedBytes != null
                && MessageDigest.isEqual(candidate.getBytes(StandardCharsets.UTF_8), expectedBytes);
    }
}
