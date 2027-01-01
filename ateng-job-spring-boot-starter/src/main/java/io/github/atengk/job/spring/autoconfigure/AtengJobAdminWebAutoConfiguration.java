package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.admin.json.AtengJobJacksonSupport;
import io.github.atengk.job.admin.openapi.AdminOpenApiDocumentBuilder;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AllowAllAtengJobAuthProvider;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.AtengJobConsoleSecurityFilter;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.admin.service.AdminControlPlaneService;
import io.github.atengk.job.admin.service.AdminWorkflowService;
import io.github.atengk.job.admin.sse.ExecutionLogStreamService;
import io.github.atengk.job.admin.web.AdminApiControllerMarker;
import io.github.atengk.job.admin.web.AdminCalendarController;
import io.github.atengk.job.admin.web.AdminConsoleResourceWebMvcConfigurer;
import io.github.atengk.job.admin.web.AdminConsoleUiController;
import io.github.atengk.job.admin.web.AdminDefinitionController;
import io.github.atengk.job.admin.web.AdminExceptionHandler;
import io.github.atengk.job.admin.web.AdminExecutionController;
import io.github.atengk.job.admin.web.AdminSystemController;
import io.github.atengk.job.admin.web.AdminWorkflowController;
import io.github.atengk.job.admin.web.ScopedJsonWebMvcConfigurer;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.engine.JobEngine;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.Ordered;

/**
 * 控制面 REST API、RFC 9457 全局异常处理、零表权限委派与 {@code CSP: frame-ancestors}
 * 安全响应头自动装配类。
 *
 * <p>严格受限于 Servlet Web 应用且 {@code ateng.job.console.enabled=true}；不引用任何
 * {@code spring-security-core} 类型，确保无 Security 宿主零报错运行。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@AutoConfiguration(after = {AtengJobAutoConfiguration.class, AtengJobConsoleAutoConfiguration.class})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(name = {
        "org.springframework.web.servlet.DispatcherServlet",
        "jakarta.servlet.http.HttpServletRequest"
})
@ConditionalOnBean({JobEngine.class, JobExecutionStore.class})
@Conditional(AtengJobAdminWebAutoConfiguration.AdminWebEnabledCondition.class)
@EnableConfigurationProperties(AtengJobProperties.class)
public class AtengJobAdminWebAutoConfiguration {

    private static final String DEFAULT_VERSION = "1.1.0-SNAPSHOT";

    @Bean
    @ConditionalOnMissingBean(AtengJobAuthProvider.class)
    public AtengJobAuthProvider atengJobAllowAllAuthProvider() {
        return new AllowAllAtengJobAuthProvider();
    }

    @Bean
    @ConditionalOnMissingBean
    public AtengJobAuthDiagnostic atengJobAuthDiagnostic(AtengJobAuthProvider authProvider) {
        return new AtengJobAuthDiagnostic(
                authProvider.mode(),
                authProvider instanceof AllowAllAtengJobAuthProvider
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminContextResolver atengJobAdminContextResolver(
            AtengJobAuthProvider authProvider,
            ObjectProvider<TenantScopeResolver> tenantScopeResolverProvider,
            JobEngine jobEngine,
            AtengJobProperties properties) {
        return new AdminContextResolver(
                authProvider,
                tenantScopeResolverProvider.getIfAvailable(),
                jobEngine.definitionStore(),
                properties.getConsole().getTenantHeader()
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminControlPlaneService atengJobAdminControlPlaneService(
            JobEngine jobEngine,
            AdminContextResolver contextResolver,
            AtengJobConsoleRoleMarker roleMarker) {
        String version = AdminControlPlaneService.class.getPackage().getImplementationVersion();
        return new AdminControlPlaneService(
                jobEngine,
                contextResolver,
                roleMarker.basePath(),
                version == null || version.isBlank() ? DEFAULT_VERSION : version
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminWorkflowService atengJobAdminWorkflowService(
            JobEngine jobEngine,
            AdminContextResolver contextResolver) {
        return new AdminWorkflowService(jobEngine, contextResolver);
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminWorkflowController atengJobAdminWorkflowController(
            AdminWorkflowService workflowService,
            AdminContextResolver contextResolver) {
        return new AdminWorkflowController(workflowService, contextResolver);
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminOpenApiDocumentBuilder atengJobAdminOpenApiDocumentBuilder(AtengJobProperties properties) {
        String version = AdminOpenApiDocumentBuilder.class.getPackage().getImplementationVersion();
        return new AdminOpenApiDocumentBuilder(
                AtengJobJacksonSupport.createCleanObjectMapper(),
                version == null || version.isBlank() ? DEFAULT_VERSION : version,
                properties.getConsole().getTenantHeader()
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminSystemController atengJobAdminSystemController(
            AdminControlPlaneService service,
            AdminContextResolver contextResolver,
            AdminOpenApiDocumentBuilder openApiBuilder,
            AtengJobProperties properties) {
        return new AdminSystemController(
                service,
                contextResolver,
                openApiBuilder,
                properties.getConsole().isOpenapiEnabled()
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminDefinitionController atengJobAdminDefinitionController(
            AdminControlPlaneService service,
            AdminContextResolver contextResolver) {
        return new AdminDefinitionController(service, contextResolver);
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminCalendarController atengJobAdminCalendarController(
            AdminControlPlaneService service,
            AdminContextResolver contextResolver) {
        return new AdminCalendarController(service, contextResolver);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public ExecutionLogStreamService atengJobExecutionLogStreamService(
            JobEngine jobEngine,
            AtengJobProperties properties) {
        return new ExecutionLogStreamService(
                jobEngine,
                properties.getConsole().getSseHeartbeatInterval(),
                properties.getConsole().getSseStreamTimeout(),
                properties.isVirtualThreads(),
                properties.getConsole().getSseMaxActiveStreams()
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminExecutionController atengJobAdminExecutionController(
            AdminControlPlaneService service,
            AdminContextResolver contextResolver,
            ExecutionLogStreamService logStreamService) {
        return new AdminExecutionController(service, contextResolver, logStreamService);
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminConsoleUiController atengJobAdminConsoleUiController(
            AtengJobConsoleRoleMarker roleMarker,
            AtengJobProperties properties,
            AtengJobAuthProvider authProvider) {
        return new AdminConsoleUiController(
                roleMarker.basePath(),
                properties.getConsole().getFrameAncestors(),
                authProvider.mode(),
                properties.getConsole().getTenantHeader()
        );
    }

    @Bean(name = "atengJobAdminJsonWebMvcConfigurer")
    @ConditionalOnMissingBean(name = "atengJobAdminJsonWebMvcConfigurer")
    public ScopedJsonWebMvcConfigurer atengJobAdminJsonWebMvcConfigurer() {
        return new ScopedJsonWebMvcConfigurer(
                AtengJobJacksonSupport.createCleanObjectMapper(),
                type -> AdminApiControllerMarker.class.isAssignableFrom(type)
                        || AdminExceptionHandler.class.isAssignableFrom(type)
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminConsoleResourceWebMvcConfigurer atengJobAdminConsoleResourceWebMvcConfigurer(
            AtengJobConsoleRoleMarker roleMarker) {
        return new AdminConsoleResourceWebMvcConfigurer(roleMarker.basePath());
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminExceptionHandler atengJobAdminExceptionHandler() {
        return new AdminExceptionHandler();
    }

    @Bean
    @ConditionalOnMissingBean(name = "atengJobConsoleSecurityFilterRegistration")
    public FilterRegistrationBean<AtengJobConsoleSecurityFilter> atengJobConsoleSecurityFilterRegistration(
            AtengJobConsoleRoleMarker roleMarker,
            AtengJobProperties properties) {
        AtengJobConsoleSecurityFilter filter = new AtengJobConsoleSecurityFilter(
                roleMarker.basePath(),
                properties.getConsole().getFrameAncestors()
        );
        FilterRegistrationBean<AtengJobConsoleSecurityFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setName("atengJobConsoleSecurityFilter");
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        return registration;
    }

    /**
     * 组合条件：同时满足嵌入式运行模式守卫（含 {@code ateng.job.enabled} 与 {@code ateng.job.mode}）
     * 与 {@code ateng.job.console.enabled}，使用 {@link AllNestedConditions} 保持 Spring Boot 3.0 ~ 3.5.x 字节码兼容（ADR-0002）。
     */
    static final class AdminWebEnabledCondition extends AllNestedConditions {

        AdminWebEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @Conditional(EmbeddedModeCondition.class)
        static class OnEmbeddedMode {
        }

        @ConditionalOnProperty(prefix = "ateng.job.console", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OnConsoleEnabled {
        }
    }
}
