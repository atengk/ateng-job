package io.github.atengk.job.server.token;

import io.github.atengk.job.admin.exception.AdminBadRequestException;
import io.github.atengk.job.admin.exception.AdminConflictException;
import io.github.atengk.job.admin.exception.AdminNotFoundException;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.server.ServerAuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 独立 {@code ateng-job-server} 托管 {@code AccessToken} 业务编排与安全护栏服务（ADR-0014）。
 *
 * <p>核心不变量：</p>
 * <ol>
 *   <li>仅引导根令牌或 {@code canManageTokens=true} 的全局管理员可操作管理接口；</li>
 *   <li>{@code canManageTokens=true} 仅允许授予持有全部 6 项 {@link JobPermission} 且不限 {@code WorkerGroup} 的全局令牌；</li>
 *   <li>非引导根管理员严禁吊销当前请求正在使用的自身令牌或取消自身管理权；</li>
 *   <li>{@code principalId} 创建后永久不可变，但允许同主体拥有多条令牌以支持无停机轮换；</li>
 *   <li>明文令牌仅在签发响应返回一次，日志与错误提示严禁输出任何明文凭据。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public final class ServerAccessTokenService {

    public static final String BOOTSTRAP_ROOT_VIRTUAL_ID = "bootstrap-root";
    public static final String BOOTSTRAP_ROOT_ENV_VAR = "ATENG_JOB_SERVER_STATIC_TOKEN";

    private static final Logger log = LoggerFactory.getLogger(ServerAccessTokenService.class);
    private static final int MAX_PRINCIPAL_ID_LENGTH = 128;
    private static final int MAX_DISPLAY_NAME_LENGTH = 255;
    private static final int MAX_DESCRIPTION_LENGTH = 1024;

    private final AccessTokenStore store;
    private final ServerAuthProperties authProperties;
    private final Clock clock;
    private final UuidV7Generator idGenerator;

    public ServerAccessTokenService(AccessTokenStore store,
                                    ServerAuthProperties authProperties,
                                    Clock clock) {
        this.store = Objects.requireNonNull(store, "store 不能为空");
        this.authProperties = Objects.requireNonNull(authProperties, "authProperties 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.idGenerator = new UuidV7Generator(this.clock);
    }

    public AccessTokenListResponse list(AccessTokenAuthContext authCtx,
                                        AccessTokenStatus status,
                                        String keyword,
                                        int page,
                                        int size) {
        requireTokenManager(authCtx);
        long nowMs = clock.millis();
        AccessTokenQuery query = new AccessTokenQuery(status, keyword, page, size, nowMs);
        PageResult<AccessTokenRecord> result = store.findPage(query);
        List<AccessTokenItemResponse> items = result.items().stream()
                .map(rec -> toResponse(rec, nowMs))
                .toList();
        ServerAuthProperties.Auth auth = authProperties.getAuth();
        AccessTokenListResponse.BootstrapRootTokenView rootView = new AccessTokenListResponse.BootstrapRootTokenView(
                auth.getStaticTokenPrincipalId(),
                auth.getStaticTokenDisplayName(),
                BOOTSTRAP_ROOT_ENV_VAR,
                auth.getStaticToken() != null && !auth.getStaticToken().isBlank()
        );
        return new AccessTokenListResponse(
                rootView,
                authCtx.tokenId(),
                authCtx.bootstrapRoot(),
                result.page(),
                result.size(),
                result.total(),
                items
        );
    }

    public AccessTokenItemResponse get(AccessTokenAuthContext authCtx, String id) {
        requireTokenManager(authCtx);
        String normalizedId = normalizeId(id);
        AccessTokenRecord record = store.findById(normalizedId)
                .orElseThrow(() -> new AdminNotFoundException("未找到目标访问令牌: " + normalizedId));
        return toResponse(record, clock.millis());
    }

    public CreateAccessTokenResponse create(AccessTokenAuthContext authCtx, CreateAccessTokenRequest req) {
        requireTokenManager(authCtx);
        if (req == null) {
            throw new AdminBadRequestException("请求体不能为空");
        }
        long nowMs = clock.millis();
        String principalId = normalizePrincipalId(req.principalId());
        String displayName = normalizeDisplayName(req.displayName(), principalId);
        Set<JobPermission> permissions = parseAndValidatePermissions(req.permissions());
        Set<String> allowedWorkerGroups = parseAndValidateWorkerGroups(req.allowedWorkerGroups());
        boolean canManageTokens = Boolean.TRUE.equals(req.canManageTokens());
        validateCanManageTokensScope(canManageTokens, permissions, allowedWorkerGroups);
        String description = normalizeDescription(req.description());
        Long expiresAt = validateExpiresAtForCreate(req.expiresAt(), nowMs);

        String id = idGenerator.generate();
        String plainToken = ServerAccessTokenCrypto.generatePlainToken();
        String tokenPrefix = ServerAccessTokenCrypto.extractPublicPrefix(plainToken);
        String tokenHash = ServerAccessTokenCrypto.sha256Hex(plainToken);
        String operator = authCtx.principal().userId();

        AccessTokenRecord record = new AccessTokenRecord(
                id,
                principalId,
                displayName,
                tokenPrefix,
                tokenHash,
                permissions,
                allowedWorkerGroups,
                canManageTokens,
                description,
                expiresAt,
                null,
                null,
                null,
                operator,
                nowMs,
                operator,
                nowMs
        );
        store.insert(record);
        log.info("已签发独立服务端托管 AccessToken: id={}, principalId={}, prefix={}, canManageTokens={}, operator={}",
                id, principalId, tokenPrefix, canManageTokens, operator);
        return new CreateAccessTokenResponse(toResponse(record, nowMs), plainToken);
    }

    public AccessTokenItemResponse update(AccessTokenAuthContext authCtx,
                                          String id,
                                          UpdateAccessTokenRequest req) {
        requireTokenManager(authCtx);
        if (req == null) {
            throw new AdminBadRequestException("请求体不能为空");
        }
        String normalizedId = normalizeId(id);
        rejectBootstrapRootMutation(normalizedId);

        AccessTokenRecord existing = store.findById(normalizedId)
                .orElseThrow(() -> new AdminNotFoundException("未找到目标访问令牌: " + normalizedId));
        if (existing.revokedAt() != null) {
            throw new AdminConflictException("ACCESS_TOKEN_REVOKED", "已永久吊销的访问令牌不可编辑");
        }
        if (req.principalId() != null && !req.principalId().trim().equals(existing.principalId())) {
            throw new AdminBadRequestException("PRINCIPAL_ID_IMMUTABLE",
                    "访问令牌创建后不允许修改 principalId（如需更换主体请签发新令牌并吊销旧令牌）");
        }

        long nowMs = clock.millis();
        String displayName = normalizeDisplayName(req.displayName(), existing.principalId());
        Set<JobPermission> permissions = parseAndValidatePermissions(req.permissions());
        Set<String> allowedWorkerGroups = parseAndValidateWorkerGroups(req.allowedWorkerGroups());
        boolean canManageTokens = Boolean.TRUE.equals(req.canManageTokens());
        validateCanManageTokensScope(canManageTokens, permissions, allowedWorkerGroups);

        // 防止非引导根管理员取消当前请求自身令牌的管理权，避免锁死自身会话
        if (!authCtx.bootstrapRoot()
                && Objects.equals(authCtx.tokenId(), existing.id())
                && !canManageTokens) {
            throw new AccessTokenForbiddenException("SELF_MANAGEMENT_LOCKED",
                    "禁止取消当前请求自身令牌的管理权，请使用引导根令牌或其他全局管理员令牌执行");
        }

        String description = normalizeDescription(req.description());
        Long expiresAt = validateExpiresAtForUpdate(req.expiresAt(), existing.expiresAt(), nowMs);
        String operator = authCtx.principal().userId();

        boolean updated = store.updateMetadata(new AccessTokenMetadataUpdate(
                existing.id(),
                displayName,
                permissions,
                allowedWorkerGroups,
                canManageTokens,
                description,
                expiresAt,
                operator,
                nowMs
        ));
        if (!updated) {
            throw new AdminConflictException("ACCESS_TOKEN_REVOKED", "目标访问令牌已吊销或不存在，更新失败");
        }
        AccessTokenRecord latest = store.findById(existing.id())
                .orElseThrow(() -> new AdminNotFoundException("未找到目标访问令牌: " + existing.id()));
        log.info("已更新独立服务端托管 AccessToken: id={}, principalId={}, canManageTokens={}, operator={}",
                latest.id(), latest.principalId(), latest.canManageTokens(), operator);
        return toResponse(latest, nowMs);
    }

    public AccessTokenItemResponse revoke(AccessTokenAuthContext authCtx, String id) {
        requireTokenManager(authCtx);
        String normalizedId = normalizeId(id);
        rejectBootstrapRootMutation(normalizedId);

        AccessTokenRecord existing = store.findById(normalizedId)
                .orElseThrow(() -> new AdminNotFoundException("未找到目标访问令牌: " + normalizedId));

        // 严禁非引导根管理员吊销当前请求正在使用的自身令牌
        if (!authCtx.bootstrapRoot() && Objects.equals(authCtx.tokenId(), existing.id())) {
            throw new AccessTokenForbiddenException("SELF_REVOKE_FORBIDDEN",
                    "禁止吊销当前请求正在使用的访问令牌，请切换至引导根令牌或其他管理员令牌执行");
        }

        long nowMs = clock.millis();
        if (existing.revokedAt() != null) {
            return toResponse(existing, nowMs);
        }

        String operator = authCtx.principal().userId();
        store.revoke(existing.id(), operator, nowMs);
        AccessTokenRecord latest = store.findById(existing.id())
                .orElseThrow(() -> new AdminNotFoundException("未找到目标访问令牌: " + existing.id()));
        log.info("已永久吊销独立服务端托管 AccessToken: id={}, principalId={}, prefix={}, operator={}",
                latest.id(), latest.principalId(), latest.tokenPrefix(), operator);
        return toResponse(latest, nowMs);
    }

    // ===== 校验与转换辅助方法 =====

    private static void requireTokenManager(AccessTokenAuthContext authCtx) {
        if (authCtx == null || !authCtx.canManageTokens()) {
            throw new AccessTokenForbiddenException(
                    "ACCESS_TOKEN_MANAGE_FORBIDDEN",
                    "当前凭据缺少独立服务端访问令牌管理权"
            );
        }
    }

    private static void rejectBootstrapRootMutation(String id) {
        if (BOOTSTRAP_ROOT_VIRTUAL_ID.equalsIgnoreCase(id)) {
            throw new AccessTokenForbiddenException(
                    "BOOTSTRAP_ROOT_PROTECTED",
                    "环境变量引导根令牌受系统保护，不可通过控制台或 API 修改或吊销"
            );
        }
    }

    private static String normalizeId(String id) {
        if (id == null || id.isBlank()) {
            throw new AdminBadRequestException("访问令牌 id 不能为空");
        }
        return id.trim();
    }

    private static String normalizePrincipalId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new AdminBadRequestException("principalId 不能为空");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_PRINCIPAL_ID_LENGTH) {
            throw new AdminBadRequestException("principalId 长度不可超过 " + MAX_PRINCIPAL_ID_LENGTH + " 字符");
        }
        if (containsControlChar(trimmed)) {
            throw new AdminBadRequestException("principalId 不可包含控制字符");
        }
        return trimmed;
    }

    private static String normalizeDisplayName(String raw, String fallbackPrincipalId) {
        if (raw == null || raw.isBlank()) {
            return fallbackPrincipalId;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_DISPLAY_NAME_LENGTH) {
            throw new AdminBadRequestException("displayName 长度不可超过 " + MAX_DISPLAY_NAME_LENGTH + " 字符");
        }
        if (containsControlChar(trimmed)) {
            throw new AdminBadRequestException("displayName 不可包含控制字符");
        }
        return trimmed;
    }

    private static String normalizeDescription(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_DESCRIPTION_LENGTH) {
            throw new AdminBadRequestException("description 长度不可超过 " + MAX_DESCRIPTION_LENGTH + " 字符");
        }
        return trimmed;
    }

    private static Set<JobPermission> parseAndValidatePermissions(List<String> rawPermissions) {
        if (rawPermissions == null || rawPermissions.isEmpty()) {
            throw new AdminBadRequestException("INVALID_PERMISSIONS", "至少需要选择 1 项权限原子");
        }
        Set<JobPermission> result = EnumSet.noneOf(JobPermission.class);
        for (String item : rawPermissions) {
            if (item == null || item.isBlank()) {
                throw new AdminBadRequestException("INVALID_PERMISSIONS", "permissions 列表不可包含空白项");
            }
            String trimmed = item.trim();
            if ("*".equals(trimmed)) {
                result.addAll(JobPermission.all());
                continue;
            }
            JobPermission perm = JobPermission.fromCode(trimmed)
                    .orElseThrow(() -> new AdminBadRequestException(
                            "INVALID_PERMISSIONS", "存在未知权限原子: " + trimmed));
            result.add(perm);
        }
        if (result.isEmpty()) {
            throw new AdminBadRequestException("INVALID_PERMISSIONS", "至少需要选择 1 项权限原子");
        }
        return Set.copyOf(result);
    }

    private static Set<String> parseAndValidateWorkerGroups(List<String> rawGroups) {
        if (rawGroups == null || rawGroups.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String item : rawGroups) {
            if (item == null || item.isBlank()) {
                throw new AdminBadRequestException("INVALID_WORKER_GROUPS",
                        "allowedWorkerGroups 不可包含空白工作组名，请移除空项以防误放开全部工作组");
            }
            String trimmed = item.trim();
            if (trimmed.length() > JobInputValidator.MAX_WORKER_GROUP_LENGTH) {
                throw new AdminBadRequestException("INVALID_WORKER_GROUPS",
                        "工作组名称长度不可超过 " + JobInputValidator.MAX_WORKER_GROUP_LENGTH + " 字符: " + trimmed);
            }
            if (containsControlChar(trimmed)) {
                throw new AdminBadRequestException("INVALID_WORKER_GROUPS", "工作组名称不可包含控制字符");
            }
            result.add(trimmed);
        }
        return Set.copyOf(result);
    }

    private static void validateCanManageTokensScope(boolean canManageTokens,
                                                     Set<JobPermission> permissions,
                                                     Set<String> allowedWorkerGroups) {
        if (!canManageTokens) {
            return;
        }
        if (!AccessTokenRecord.isGlobalAdminScope(permissions, allowedWorkerGroups)) {
            throw new AdminBadRequestException(
                    "INVALID_TOKEN_MANAGER_SCOPE",
                    "仅允许向拥有全部 6 项权限且不限制工作组的全局运维令牌授予访问令牌管理权"
            );
        }
    }

    private static Long validateExpiresAtForCreate(Long expiresAt, long nowMs) {
        if (expiresAt == null) {
            return null;
        }
        if (expiresAt <= nowMs) {
            throw new AdminBadRequestException("INVALID_EXPIRES_AT", "过期时间必须晚于当前时间");
        }
        return expiresAt;
    }

    private static Long validateExpiresAtForUpdate(Long requestedExpiresAt, Long existingExpiresAt, long nowMs) {
        if (requestedExpiresAt == null) {
            return null;
        }
        // 允许在不修改既有已过期时间戳的情况下调整备注/展示名；若修改为新时间则必须晚于当前时间
        if (!Objects.equals(requestedExpiresAt, existingExpiresAt) && requestedExpiresAt <= nowMs) {
            throw new AdminBadRequestException("INVALID_EXPIRES_AT", "新的过期时间必须晚于当前时间");
        }
        return requestedExpiresAt;
    }

    private static boolean containsControlChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static AccessTokenItemResponse toResponse(AccessTokenRecord record, long nowMs) {
        return new AccessTokenItemResponse(
                record.id(),
                record.principalId(),
                record.displayName(),
                record.tokenPrefix(),
                record.statusAt(nowMs),
                record.permissions().stream().map(JobPermission::code).sorted().toList(),
                record.allowedWorkerGroups().stream().sorted().toList(),
                record.canManageTokens(),
                record.description(),
                record.expiresAt(),
                record.revokedAt(),
                record.revokedBy(),
                record.lastUsedAt(),
                record.createdBy(),
                record.createdAt(),
                record.updatedBy(),
                record.updatedAt()
        );
    }
}
