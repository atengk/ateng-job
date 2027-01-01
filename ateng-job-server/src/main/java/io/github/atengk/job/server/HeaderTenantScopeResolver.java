package io.github.atengk.job.server;

import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.TenantScope;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 基于可信前置网关请求头的独立服务端 {@link TenantScopeResolver}（#167 / #168 / ADR-0014）。
 *
 * <p>仅当 {@code ateng.job.server.multi-tenant.enabled=true} 时启用，并严格按单请求认证通道
 * （{@link ServerAuthProvider#REQUEST_AUTH_CHANNEL_ATTR}）收口代理头信任边界：</p>
 * <ul>
 *   <li>{@code tenantHeader}（默认 {@code X-Forwarded-Tenant}）仅在 {@link ServerAuthChannel#TRUSTED_HEADER}
 *       通道（及本地开发 {@link ServerAuthChannel#NONE} 通道）生效；{@link ServerAuthChannel#ACCESS_TOKEN}
 *       与 {@link ServerAuthChannel#STATIC_TOKEN} 通道强制忽略并固定落 {@link TenantScope#DEFAULT}；</li>
 *   <li>{@code availableTenantsHeader}（默认 {@code X-Forwarded-Available-Tenants}）仅在
 *       {@link ServerAuthChannel#TRUSTED_HEADER} 通道且主体持有 {@link JobPermission#TENANT_ADMIN} 时生效，
 *       作为超管 UI 候选清单经宽容净化与有界截断（单值 {@code <= 64} 字符、无控制字符、最多 {@code 500} 条）
 *       后与静态配置清单去重合并返回。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class HeaderTenantScopeResolver implements TenantScopeResolver {

    public static final String DEFAULT_TENANT_HEADER = "X-Forwarded-Tenant";
    public static final String DEFAULT_AVAILABLE_TENANTS_HEADER = "X-Forwarded-Available-Tenants";
    public static final int MAX_TENANT_ID_LENGTH = JobInputValidator.MAX_TENANT_ID_LENGTH;
    public static final int MAX_DYNAMIC_AVAILABLE_TENANTS = 500;

    private static final Logger log = LoggerFactory.getLogger(HeaderTenantScopeResolver.class);

    private final String tenantHeader;
    private final String availableTenantsHeader;
    private final Set<String> configuredTenants;

    public HeaderTenantScopeResolver(String tenantHeader, Iterable<String> availableTenants) {
        this(tenantHeader, DEFAULT_AVAILABLE_TENANTS_HEADER, availableTenants);
    }

    public HeaderTenantScopeResolver(String tenantHeader,
                                     String availableTenantsHeader,
                                     Iterable<String> availableTenants) {
        this.tenantHeader = (tenantHeader == null || tenantHeader.isBlank())
                ? DEFAULT_TENANT_HEADER
                : tenantHeader.trim();
        this.availableTenantsHeader = (availableTenantsHeader == null || availableTenantsHeader.isBlank())
                ? DEFAULT_AVAILABLE_TENANTS_HEADER
                : availableTenantsHeader.trim();
        Set<String> cleaned = new LinkedHashSet<>();
        if (availableTenants != null) {
            for (String item : availableTenants) {
                if (item != null && !item.isBlank()) {
                    cleaned.add(item.trim());
                }
            }
        }
        this.configuredTenants = Collections.unmodifiableSet(cleaned);
    }

    @Override
    public TenantScope resolve(HttpServletRequest request, JobPrincipal principal) {
        if (request == null) {
            return TenantScope.DEFAULT;
        }
        // 严格按单请求认证通道隔离：仅 TRUSTED_HEADER 与本地开发 NONE 通道信任代理租户头
        ServerAuthChannel channel = resolveAuthChannel(request);
        if (channel != ServerAuthChannel.TRUSTED_HEADER && channel != ServerAuthChannel.NONE) {
            return TenantScope.DEFAULT;
        }
        String rawTenant = request.getHeader(tenantHeader);
        if (rawTenant == null || rawTenant.isBlank()) {
            return TenantScope.DEFAULT;
        }
        return TenantScope.of(rawTenant.trim());
    }

    @Override
    public Set<String> availableTenants(HttpServletRequest request, JobPrincipal principal) {
        if (principal == null || !principal.hasPermission(JobPermission.TENANT_ADMIN)) {
            return Set.of();
        }
        if (request == null || resolveAuthChannel(request) != ServerAuthChannel.TRUSTED_HEADER) {
            return configuredTenants;
        }
        Enumeration<String> headerValues = request.getHeaders(availableTenantsHeader);
        if (headerValues == null || !headerValues.hasMoreElements()) {
            return configuredTenants;
        }

        Set<String> dynamicTenants = parseAndSanitizeAvailableTenants(headerValues);
        if (dynamicTenants.isEmpty()) {
            return configuredTenants;
        }
        Set<String> merged = new LinkedHashSet<>(configuredTenants.size() + dynamicTenants.size());
        merged.addAll(configuredTenants);
        merged.addAll(dynamicTenants);
        return Collections.unmodifiableSet(merged);
    }

    private Set<String> parseAndSanitizeAvailableTenants(Enumeration<String> headerValues) {
        Set<String> result = new LinkedHashSet<>();
        int droppedInvalid = 0;
        boolean truncated = false;

        while (headerValues.hasMoreElements() && !truncated) {
            String rawHeader = headerValues.nextElement();
            if (rawHeader == null || rawHeader.isEmpty()) {
                continue;
            }
            for (String part : rawHeader.split(",")) {
                // 必须在 trim() 之前检测控制字符，防止首尾 CR/LF/NUL 脏项逃逸清洗与告警
                if (containsControlChar(part)) {
                    droppedInvalid++;
                    continue;
                }
                String trimmed = part.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.length() > MAX_TENANT_ID_LENGTH) {
                    droppedInvalid++;
                    continue;
                }
                if (result.contains(trimmed)) {
                    continue;
                }
                if (result.size() >= MAX_DYNAMIC_AVAILABLE_TENANTS) {
                    truncated = true;
                    break;
                }
                result.add(trimmed);
            }
        }

        if (droppedInvalid > 0 || truncated) {
            log.warn("解析代理可用租户头 [{}] 触发防御性净化: kept={}, droppedInvalid={}, truncatedAt={}",
                    availableTenantsHeader, result.size(), droppedInvalid,
                    truncated ? MAX_DYNAMIC_AVAILABLE_TENANTS : -1);
        }
        return result;
    }

    private static ServerAuthChannel resolveAuthChannel(HttpServletRequest request) {
        Object raw = request.getAttribute(ServerAuthProvider.REQUEST_AUTH_CHANNEL_ATTR);
        return raw instanceof ServerAuthChannel channel ? channel : null;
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
}
