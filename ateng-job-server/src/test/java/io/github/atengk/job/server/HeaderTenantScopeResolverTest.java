package io.github.atengk.job.server;

import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.core.model.TenantScope;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link HeaderTenantScopeResolver} 单请求通道隔离与 {@code X-Forwarded-Available-Tenants}
 * 动态候选租户清洗边界单元测试（#167 / #168）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class HeaderTenantScopeResolverTest {

    private static final JobPrincipal TENANT_ADMIN = new JobPrincipal(
            "admin-1", "平台超管", JobPermission.all(), Set.of());
    private static final JobPrincipal NORMAL_USER = new JobPrincipal(
            "user-1", "普通运维", Set.of(JobPermission.READ, JobPermission.EXECUTION_TRIGGER), Set.of());

    @Test
    void resolveOnlyTrustsProxyTenantHeaderOnTrustedHeaderOrNoneChannel() {
        HeaderTenantScopeResolver resolver = new HeaderTenantScopeResolver(
                "X-Forwarded-Tenant", "X-Forwarded-Available-Tenants", List.of("tenant-static"));

        // 1. TRUSTED_HEADER 通道允许解析 X-Forwarded-Tenant
        MockHttpServletRequest trustedReq = requestWithChannel(ServerAuthChannel.TRUSTED_HEADER);
        trustedReq.addHeader("X-Forwarded-Tenant", "tenant-bff");
        assertThat(resolver.resolve(trustedReq, NORMAL_USER)).isEqualTo(TenantScope.of("tenant-bff"));

        // 2. NONE 本地开发通道保留 X-Forwarded-Tenant 便于调试
        MockHttpServletRequest noneReq = requestWithChannel(ServerAuthChannel.NONE);
        noneReq.addHeader("X-Forwarded-Tenant", "tenant-local");
        assertThat(resolver.resolve(noneReq, TENANT_ADMIN)).isEqualTo(TenantScope.of("tenant-local"));

        // 3. ACCESS_TOKEN / STATIC_TOKEN / 未标记通道均强制忽略伪造的 X-Forwarded-Tenant
        for (ServerAuthChannel untrusted : List.of(ServerAuthChannel.ACCESS_TOKEN, ServerAuthChannel.STATIC_TOKEN)) {
            MockHttpServletRequest req = requestWithChannel(untrusted);
            req.addHeader("X-Forwarded-Tenant", "tenant-spoofed");
            assertThat(resolver.resolve(req, NORMAL_USER)).isEqualTo(TenantScope.DEFAULT);
        }

        MockHttpServletRequest unmarkedReq = new MockHttpServletRequest();
        unmarkedReq.addHeader("X-Forwarded-Tenant", "tenant-spoofed");
        assertThat(resolver.resolve(unmarkedReq, NORMAL_USER)).isEqualTo(TenantScope.DEFAULT);
    }

    @Test
    void availableTenantsRequiresTrustedHeaderChannelAndTenantAdminPermission() {
        HeaderTenantScopeResolver resolver = new HeaderTenantScopeResolver(
                "X-Forwarded-Tenant", "X-Forwarded-Available-Tenants", List.of("tenant-static"));

        // 1. 非 TENANT_ADMIN 即使走 TRUSTED_HEADER 也不返回任何候选清单
        MockHttpServletRequest normalReq = requestWithChannel(ServerAuthChannel.TRUSTED_HEADER);
        normalReq.addHeader("X-Forwarded-Available-Tenants", "tenant-a,tenant-b");
        assertThat(resolver.availableTenants(normalReq, NORMAL_USER)).isEmpty();

        // 2. ACCESS_TOKEN / STATIC_TOKEN / NONE 通道下的超管仅返回静态清单，忽略动态头
        for (ServerAuthChannel nonTrusted : List.of(
                ServerAuthChannel.ACCESS_TOKEN, ServerAuthChannel.STATIC_TOKEN, ServerAuthChannel.NONE)) {
            MockHttpServletRequest req = requestWithChannel(nonTrusted);
            req.addHeader("X-Forwarded-Available-Tenants", "tenant-forged");
            assertThat(resolver.availableTenants(req, TENANT_ADMIN)).containsExactly("tenant-static");
        }

        // 3. TRUSTED_HEADER 通道 + TENANT_ADMIN：未传头时回落静态清单，传头时去重合并
        MockHttpServletRequest emptyHeaderReq = requestWithChannel(ServerAuthChannel.TRUSTED_HEADER);
        assertThat(resolver.availableTenants(emptyHeaderReq, TENANT_ADMIN)).containsExactly("tenant-static");

        MockHttpServletRequest mergedReq = requestWithChannel(ServerAuthChannel.TRUSTED_HEADER);
        mergedReq.addHeader("X-Forwarded-Available-Tenants", " tenant-dyn-1 , tenant-static , tenant-dyn-2 ");
        assertThat(resolver.availableTenants(mergedReq, TENANT_ADMIN))
                .containsExactly("tenant-static", "tenant-dyn-1", "tenant-dyn-2");
    }

    @Test
    void availableTenantsSanitizesInvalidEntriesAndCapsAt500() {
        HeaderTenantScopeResolver resolver = new HeaderTenantScopeResolver(
                "X-Forwarded-Tenant", "X-Custom-Tenants", List.of("tenant-base"));

        String tooLong = "t".repeat(HeaderTenantScopeResolver.MAX_TENANT_ID_LENGTH + 1);
        String exactlyMax = "m".repeat(HeaderTenantScopeResolver.MAX_TENANT_ID_LENGTH);
        MockHttpServletRequest dirtyReq = requestWithChannel(ServerAuthChannel.TRUSTED_HEADER);
        // 同时验证多行同名头与首尾控制字符项被严格拦截
        dirtyReq.addHeader("X-Custom-Tenants",
                " , ok-1, " + tooLong + ", bad\u0007ctrl, bad\nline, \rleading-ctrl, trailing-ctrl\n, " + exactlyMax + ", ok-1 ");
        dirtyReq.addHeader("X-Custom-Tenants", "ok-2, ok-1");

        assertThat(resolver.availableTenants(dirtyReq, TENANT_ADMIN))
                .containsExactly("tenant-base", "ok-1", exactlyMax, "ok-2");

        // 超过 500 条时按顺序去重截断至最多 500 条动态租户（加上 1 条静态配置共 501 条）
        String hugeHeader = IntStream.range(0, 620)
                .mapToObj(i -> "tenant-" + i)
                .collect(Collectors.joining(","));
        MockHttpServletRequest hugeReq = requestWithChannel(ServerAuthChannel.TRUSTED_HEADER);
        hugeReq.addHeader("X-Custom-Tenants", hugeHeader);

        Set<String> resolved = resolver.availableTenants(hugeReq, TENANT_ADMIN);
        assertThat(resolved).hasSize(HeaderTenantScopeResolver.MAX_DYNAMIC_AVAILABLE_TENANTS + 1);
        assertThat(resolved).contains("tenant-base", "tenant-0", "tenant-499");
        assertThat(resolved).doesNotContain("tenant-500");
    }

    private static MockHttpServletRequest requestWithChannel(ServerAuthChannel channel) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(ServerAuthProvider.REQUEST_AUTH_CHANNEL_ATTR, channel);
        return request;
    }
}
