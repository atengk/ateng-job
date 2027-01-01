package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.springsecurity.SpringSecurityAtengJobAuthProvider;
import io.github.atengk.job.admin.security.springsecurity.SpringSecurityBridgeProperties;
import io.github.atengk.job.core.store.JobExecutionStore;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

/**
 * 可选零代码 Spring Security {@code GrantedAuthority} 权限软桥接自动装配类。
 *
 * <p>物理隔离于 {@link AtengJobAdminWebAutoConfiguration} 之前：仅在 Servlet Web 应用、
 * 类路径存在 {@code spring-security-core} 且显式开启
 * {@code ateng.job.console.auth.spring-security.enabled=true} 时注册；
 * 缺省或未引入 Spring Security 时零类加载错误。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@AutoConfiguration(
        after = {AtengJobAutoConfiguration.class, AtengJobConsoleAutoConfiguration.class},
        before = AtengJobAdminWebAutoConfiguration.class
)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(name = {
        "org.springframework.security.core.context.SecurityContextHolder",
        "jakarta.servlet.http.HttpServletRequest"
})
@ConditionalOnBean(JobExecutionStore.class)
@Conditional(AtengJobSecurityBridgeAutoConfiguration.SecurityBridgeEnabledCondition.class)
@EnableConfigurationProperties(AtengJobProperties.class)
public class AtengJobSecurityBridgeAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(AtengJobAuthProvider.class)
    public AtengJobAuthProvider atengJobSpringSecurityAuthProvider(AtengJobProperties properties) {
        AtengJobProperties.Console.Auth.SpringSecurity cfg = properties.getConsole().getAuth().getSpringSecurity();
        SpringSecurityBridgeProperties bridgeProps = new SpringSecurityBridgeProperties(
                cfg.getAuthorityPrefix(),
                cfg.getWorkerGroupAuthorityPrefix(),
                cfg.isAllowAnonymous(),
                cfg.getAuthorityMappings()
        );
        return new SpringSecurityAtengJobAuthProvider(bridgeProps);
    }

    /**
     * 三条件组合：同时满足嵌入式运行模式守卫（含全局开关与 {@code ateng.job.mode}）、控制台开关与
     * Spring Security 软桥接显式开启，避免叠写 {@code @ConditionalOnProperty} 合成 Spring Boot 3.4+ 专属容器注解（ADR-0002）。
     */
    static final class SecurityBridgeEnabledCondition extends AllNestedConditions {

        SecurityBridgeEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @Conditional(EmbeddedModeCondition.class)
        static class OnEmbeddedMode {
        }

        @ConditionalOnProperty(prefix = "ateng.job.console", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OnConsoleEnabled {
        }

        @ConditionalOnProperty(prefix = "ateng.job.console.auth.spring-security", name = "enabled", havingValue = "true")
        static class OnSpringSecurityBridgeEnabled {
        }
    }
}
