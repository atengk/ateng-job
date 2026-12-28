package io.github.atengk.job.sample.host;

import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.model.TenantScope;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 示例多租户 {@link TenantScopeResolver}：根据宿主主体归属解析默认租户域，
 * 并向持有 {@code ateng-job:tenant:admin} 权限的平台管理员暴露可切换租户清单。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@Component
public class HostTenantScopeResolver implements TenantScopeResolver {

    private final SampleHostDirectory directory;

    public HostTenantScopeResolver(SampleHostDirectory directory) {
        this.directory = directory;
    }

    @Override
    public TenantScope resolve(HttpServletRequest request, JobPrincipal principal) {
        return directory.findUser(principal.userId())
                .map(user -> TenantScope.of(user.tenantId()))
                .orElse(TenantScope.DEFAULT);
    }

    @Override
    public Set<String> availableTenants(HttpServletRequest request, JobPrincipal principal) {
        if (!principal.hasPermission(JobPermission.TENANT_ADMIN)) {
            return Set.of();
        }
        return Set.of("tenant-alpha", "tenant-beta", TenantScope.GLOBAL_ID);
    }
}
