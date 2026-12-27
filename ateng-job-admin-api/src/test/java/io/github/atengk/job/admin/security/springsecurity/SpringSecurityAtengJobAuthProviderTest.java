package io.github.atengk.job.admin.security.springsecurity;

import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring Security {@code GrantedAuthority} 软桥接单元测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class SpringSecurityAtengJobAuthProviderTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void returnsEmptyWhenUnauthenticatedOrAnonymousRejected() {
        SpringSecurityAtengJobAuthProvider provider = new SpringSecurityAtengJobAuthProvider(
                SpringSecurityBridgeProperties.defaults());
        assertThat(provider.resolve(new MockHttpServletRequest())).isEmpty();

        SecurityContextHolder.getContext().setAuthentication(
                new AnonymousAuthenticationToken("key", "anon",
                        List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
        assertThat(provider.resolve(new MockHttpServletRequest())).isEmpty();
    }

    @Test
    void mapsPrefixMappingsWildcardAndWorkerGroupAuthorities() {
        SpringSecurityBridgeProperties props = new SpringSecurityBridgeProperties(
                "PERM_",
                "ateng-job:group:",
                false,
                Map.of(
                        "ROLE_OPS", List.of("ateng-job:read", "ateng-job:execution:trigger"),
                        "ROLE_SUPER", List.of("*")
                )
        );
        SpringSecurityAtengJobAuthProvider provider = new SpringSecurityAtengJobAuthProvider(props);

        // 1. 前缀直配 + 角色映射 + 工作组数据域提取
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of(
                        new SimpleGrantedAuthority("ROLE_OPS"),
                        new SimpleGrantedAuthority("PERM_ateng-job:definition:write"),
                        new SimpleGrantedAuthority("ateng-job:group:orders"),
                        new SimpleGrantedAuthority("ateng-job:group:billing")
                )));
        Optional<JobPrincipal> ops = provider.resolve(new MockHttpServletRequest());
        assertThat(ops).isPresent();
        assertThat(ops.get().userId()).isEqualTo("alice");
        assertThat(ops.get().permissions()).containsExactlyInAnyOrder(
                JobPermission.READ, JobPermission.EXECUTION_TRIGGER, JobPermission.DEFINITION_WRITE);
        assertThat(ops.get().allowedWorkerGroups()).containsExactlyInAnyOrder("orders", "billing");
        assertThat(ops.get().isWorkerGroupAllowed("orders")).isTrue();
        assertThat(ops.get().isWorkerGroupAllowed("finance")).isFalse();

        // 2. "*" 通配符映射全部 6 项权限
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "n/a", List.of(
                        new SimpleGrantedAuthority("ROLE_SUPER")
                )));
        JobPrincipal admin = provider.resolve(new MockHttpServletRequest()).orElseThrow();
        assertThat(admin.permissions()).containsExactlyInAnyOrderElementsOf(JobPermission.all());
        assertThat(admin.allowedWorkerGroups()).isEmpty();
        assertThat(provider.mode()).isEqualTo("spring-security");
    }
}
