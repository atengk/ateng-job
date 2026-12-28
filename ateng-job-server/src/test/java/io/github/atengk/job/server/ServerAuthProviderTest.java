package io.github.atengk.job.server;

import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ServerAuthProvider} 三态无表轻鉴权单元测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
class ServerAuthProviderTest {

    @Test
    void noneModeGrantsAllPermissions() {
        ServerAuthProperties props = new ServerAuthProperties();
        ServerAuthProvider provider = new ServerAuthProvider(props);
        assertThat(provider.mode()).isEqualTo("server-none");
        Optional<JobPrincipal> principal = provider.resolve(new MockHttpServletRequest());
        assertThat(principal).isPresent();
        assertThat(principal.get().permissions()).containsExactlyInAnyOrderElementsOf(JobPermission.all());
    }

    @Test
    void staticTokenModeFailsFastWhenBlankAndValidatesBearerToken() {
        ServerAuthProperties blankProps = new ServerAuthProperties();
        blankProps.getAuth().setMode(ServerAuthMode.STATIC_TOKEN);
        blankProps.getAuth().setStaticToken("   ");
        assertThatThrownBy(() -> new ServerAuthProvider(blankProps))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("STATIC_TOKEN");

        ServerAuthProperties props = new ServerAuthProperties();
        props.getAuth().setMode(ServerAuthMode.STATIC_TOKEN);
        props.getAuth().setStaticToken("YOUR_STRONG_SERVER_TOKEN");
        props.getAuth().setStaticTokenPrincipalId("ops-root");
        ServerAuthProvider provider = new ServerAuthProvider(props);
        assertThat(provider.mode()).isEqualTo("server-static-token");

        assertThat(provider.resolve(new MockHttpServletRequest())).isEmpty();

        MockHttpServletRequest wrong = new MockHttpServletRequest();
        wrong.addHeader("Authorization", "Bearer WRONG_TOKEN");
        assertThat(provider.resolve(wrong)).isEmpty();

        MockHttpServletRequest valid = new MockHttpServletRequest();
        valid.addHeader("Authorization", "Bearer YOUR_STRONG_SERVER_TOKEN");
        Optional<JobPrincipal> principal = provider.resolve(valid);
        assertThat(principal).isPresent();
        assertThat(principal.get().userId()).isEqualTo("ops-root");
        assertThat(principal.get().permissions()).containsExactlyInAnyOrderElementsOf(JobPermission.all());
    }

    @Test
    void trustedHeaderModeEnforcesSharedSecretLeastPrivilegeAndWorkerGroups() {
        ServerAuthProperties props = new ServerAuthProperties();
        props.getAuth().setMode(ServerAuthMode.TRUSTED_HEADER);
        props.getAuth().getTrustedHeader().setSharedSecret("YOUR_PROXY_SECRET");
        props.getAuth().getTrustedHeader().setDefaultPermissions(List.of("ateng-job:read"));
        ServerAuthProvider provider = new ServerAuthProvider(props);
        assertThat(provider.mode()).isEqualTo("server-trusted-header");

        // 1. 缺或错共享密钥直接拒收
        MockHttpServletRequest noSecret = new MockHttpServletRequest();
        noSecret.addHeader("X-Forwarded-User", "alice");
        assertThat(provider.resolve(noSecret)).isEmpty();

        MockHttpServletRequest badSecret = new MockHttpServletRequest();
        badSecret.addHeader("X-Ateng-Job-Proxy-Secret", "WRONG_SECRET");
        badSecret.addHeader("X-Forwarded-User", "alice");
        assertThat(provider.resolve(badSecret)).isEmpty();

        // 2. 缺用户头拒绝
        MockHttpServletRequest noUser = new MockHttpServletRequest();
        noUser.addHeader("X-Ateng-Job-Proxy-Secret", "YOUR_PROXY_SECRET");
        assertThat(provider.resolve(noUser)).isEmpty();

        // 3. 缺权限头回落最小默认权限（ateng-job:read）
        MockHttpServletRequest defaultPerm = new MockHttpServletRequest();
        defaultPerm.addHeader("X-Ateng-Job-Proxy-Secret", "YOUR_PROXY_SECRET");
        defaultPerm.addHeader("X-Forwarded-User", "viewer");
        JobPrincipal viewer = provider.resolve(defaultPerm).orElseThrow();
        assertThat(viewer.permissions()).containsExactly(JobPermission.READ);

        // 4. 显式传入空权限头绝不回落提权
        MockHttpServletRequest emptyPerm = new MockHttpServletRequest();
        emptyPerm.addHeader("X-Ateng-Job-Proxy-Secret", "YOUR_PROXY_SECRET");
        emptyPerm.addHeader("X-Forwarded-User", "nobody");
        emptyPerm.addHeader("X-Forwarded-Permissions", "  , unknown:perm ");
        assertThat(provider.resolve(emptyPerm).orElseThrow().permissions()).isEmpty();

        // 5. 解析细粒度权限与工作组数据域
        MockHttpServletRequest opsReq = new MockHttpServletRequest();
        opsReq.addHeader("X-Ateng-Job-Proxy-Secret", "YOUR_PROXY_SECRET");
        opsReq.addHeader("X-Forwarded-User", "ops-orders");
        opsReq.addHeader("X-Forwarded-User-Name", "订单运维");
        opsReq.addHeader("X-Forwarded-Permissions", "ateng-job:read, ateng-job:execution:trigger");
        opsReq.addHeader("X-Forwarded-Worker-Groups", "orders, logistics");
        JobPrincipal ops = provider.resolve(opsReq).orElseThrow();
        assertThat(ops.displayName()).isEqualTo("订单运维");
        assertThat(ops.permissions()).containsExactlyInAnyOrder(JobPermission.READ, JobPermission.EXECUTION_TRIGGER);
        assertThat(ops.allowedWorkerGroups()).containsExactlyInAnyOrder("orders", "logistics");

        // 6. 支持 * 授予全部 6 项权限
        MockHttpServletRequest adminReq = new MockHttpServletRequest();
        adminReq.addHeader("X-Ateng-Job-Proxy-Secret", "YOUR_PROXY_SECRET");
        adminReq.addHeader("X-Forwarded-User", "gw-admin");
        adminReq.addHeader("X-Forwarded-Permissions", "*");
        assertThat(provider.resolve(adminReq).orElseThrow().permissions())
                .containsExactlyInAnyOrderElementsOf(JobPermission.all());
    }
}
