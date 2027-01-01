package io.github.atengk.job.spring;

import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.sse.ExecutionLogStreamService;
import io.github.atengk.job.admin.web.AdminConsoleResourceWebMvcConfigurer;
import io.github.atengk.job.admin.web.AdminConsoleUiController;
import io.github.atengk.job.admin.web.AdminDefinitionController;
import io.github.atengk.job.admin.web.AdminExecutionController;
import io.github.atengk.job.admin.web.AdminSystemController;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.spi.JobObservationListener;
import io.github.atengk.job.core.spi.TraceContextProvider;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.autoconfigure.AtengJobAdminWebAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobConsoleAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobConsoleRoleMarker;
import io.github.atengk.job.spring.autoconfigure.AtengJobLogbackMdcAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerTracingAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobProperties;
import io.github.atengk.job.spring.autoconfigure.AtengJobSecurityBridgeAutoConfiguration;
import io.github.atengk.job.spring.logging.AtengJobLogbackMdcBridge;
import io.github.atengk.job.spring.observability.MicrometerJobObservationListener;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring Boot 3.5 Starter 自动装配契约测试：三正交角色开关、{@code auto-migrate=false}、
 * 无 {@code Micrometer} 优雅启动与默认关闭 Logback MDC 桥接。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class AtengJobAutoConfigurationTest {

    private final ApplicationContextRunner baseRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DataSourceAutoConfiguration.class,
                    DataSourceTransactionManagerAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    AtengJobMicrometerAutoConfiguration.class,
                    AtengJobMicrometerTracingAutoConfiguration.class,
                    AtengJobLogbackMdcAutoConfiguration.class,
                    AtengJobAutoConfiguration.class,
                    AtengJobConsoleAutoConfiguration.class
            ));

    private String uniqueH2Url() {
        return "jdbc:h2:mem:ac_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    }

    @Test
    void enforcesAllThreeOrthogonalRoleSwitchCombinations() {
        // 1. 默认全开
        baseRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(JobEngine.class);
                    assertThat(ctx).hasSingleBean(JobClient.class);
                    assertThat(ctx).hasSingleBean(AtengJobConsoleRoleMarker.class);
                    JobEngine engine = ctx.getBean(JobEngine.class);
                    assertThat(engine.config().schedulerEnabled()).isTrue();
                    assertThat(engine.config().workerEnabled()).isTrue();
                    assertThat(engine.config().consoleEnabled()).isTrue();
                });

        // 2. 仅调度
        baseRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.scheduler.enabled=true",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=false",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).doesNotHaveBean(AtengJobConsoleRoleMarker.class);
                    JobEngine engine = ctx.getBean(JobEngine.class);
                    assertThat(engine.config().schedulerEnabled()).isTrue();
                    assertThat(engine.config().workerEnabled()).isFalse();
                    assertThat(engine.config().consoleEnabled()).isFalse();
                });

        // 3. 仅执行
        baseRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=true",
                        "ateng.job.console.enabled=false",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).doesNotHaveBean(AtengJobConsoleRoleMarker.class);
                    JobEngine engine = ctx.getBean(JobEngine.class);
                    assertThat(engine.config().schedulerEnabled()).isFalse();
                    assertThat(engine.config().workerEnabled()).isTrue();
                    assertThat(engine.config().consoleEnabled()).isFalse();
                });

        // 4. 仅控制台（断言不注册调度/执行线程，且跳过本地 Handler 扫描建档）
        baseRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=true",
                        "ateng.job.console.base-path=/ops/job",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(AtengJobConsoleRoleMarker.class);
                    assertThat(ctx.getBean(AtengJobConsoleRoleMarker.class).basePath()).isEqualTo("/ops/job");
                    JobEngine engine = ctx.getBean(JobEngine.class);
                    assertThat(engine.config().schedulerEnabled()).isFalse();
                    assertThat(engine.config().workerEnabled()).isFalse();
                    assertThat(engine.config().consoleEnabled()).isTrue();
                    assertThat(engine.handlerRegistry().all()).isEmpty();
                    assertThat(hasThreadWithPrefix("ateng-job-sched-")).isFalse();
                    assertThat(hasThreadWithPrefix("ateng-job-pull-")).isFalse();
                });

        // 5. 总开关关闭
        baseRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).doesNotHaveBean(JobEngine.class);
                    assertThat(ctx).doesNotHaveBean(AtengJobConsoleRoleMarker.class);
                });
    }

    @Test
    void skipsDdlWhenAutoMigrateFalseAndIsolatesOptionalDependencies() {
        // 彻底屏蔽全部 io.micrometer.* 与 ch.qos.logback.*（同时开启 mdc-bridge-enabled 亦应零报错）
        baseRunner
                .withClassLoader(new FilteredClassLoader("io.micrometer.", "ch.qos.logback."))
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.schema.auto-migrate=false",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=true",
                        "ateng.job.log.mdc-bridge-enabled=true",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(JobEngine.class);
                    assertThat(ctx).doesNotHaveBean(MicrometerJobObservationListener.class);
                    assertThat(ctx).doesNotHaveBean(AtengJobLogbackMdcBridge.class);
                    assertThat(ctx).hasBean("atengJobTraceMdcObservationListener");
                    assertThat(ctx.getBean("atengJobTraceMdcObservationListener")).isInstanceOf(JobObservationListener.class);

                    JdbcTemplate jdbc = new JdbcTemplate(ctx.getBean(javax.sql.DataSource.class));
                    Integer tableCount = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'ATENG_JOB_DEFINITION'",
                            Integer.class);
                    assertThat(tableCount).isZero();
                });

        // 仅含 micrometer-core 但缺失 micrometer-tracing 时自动注册指标监听器且零类加载错误
        baseRunner
                .withClassLoader(new FilteredClassLoader("io.micrometer.tracing."))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=true",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(MicrometerJobObservationListener.class);
                    assertThat(ctx).doesNotHaveBean(AtengJobLogbackMdcBridge.class);
                    assertThat(AtengJobLogbackMdcBridge.isAppenderAttached()).isFalse();
                });

        // 显式关闭指标开关时不注册 MicrometerJobObservationListener，但仍保留 traceparent MDC 透传
        baseRunner
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.metrics.enabled=false",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=true",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(MicrometerJobObservationListener.class);
                    assertThat(ctx).hasBean("atengJobTraceMdcObservationListener");
                });
    }

    private static boolean hasThreadWithPrefix(String prefix) {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.isAlive() && t.getName().startsWith(prefix));
    }

    @Test
    void mountsAdminWebControllersOnlyWhenConsoleEnabledAndIsolatesMissingSecurity() {
        WebApplicationContextRunner webRunner = new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        DataSourceAutoConfiguration.class,
                        DataSourceTransactionManagerAutoConfiguration.class,
                        JacksonAutoConfiguration.class,
                        DispatcherServletAutoConfiguration.class,
                        WebMvcAutoConfiguration.class,
                        AtengJobAutoConfiguration.class,
                        AtengJobConsoleAutoConfiguration.class,
                        AtengJobSecurityBridgeAutoConfiguration.class,
                        AtengJobAdminWebAutoConfiguration.class
                ));

        // 1. 控制台开启 + 缺失 spring-security-core（同步过滤其 SPI 描述符）时正常装配控制面端点且零报错
        FilteredClassLoader withoutSecurity = new FilteredClassLoader("org.springframework.security.") {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                Enumeration<URL> resources = super.getResources(name);
                if (!"META-INF/services/io.micrometer.context.ThreadLocalAccessor".equals(name)) {
                    return resources;
                }
                List<URL> filtered = new ArrayList<>();
                while (resources.hasMoreElements()) {
                    URL url = resources.nextElement();
                    if (!url.toString().contains("spring-security")) {
                        filtered.add(url);
                    }
                }
                return Collections.enumeration(filtered);
            }
        };
        webRunner.withClassLoader(withoutSecurity)
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=true",
                        "ateng.job.console.auth.spring-security.enabled=true",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(AdminSystemController.class);
                    assertThat(ctx).hasSingleBean(AdminDefinitionController.class);
                    assertThat(ctx).hasSingleBean(AdminExecutionController.class);
                    assertThat(ctx).hasSingleBean(ExecutionLogStreamService.class);
                    assertThat(ctx).hasSingleBean(AdminConsoleUiController.class);
                    assertThat(ctx).hasSingleBean(AdminConsoleResourceWebMvcConfigurer.class);
                    assertThat(ctx).hasBean("atengJobConsoleSecurityFilterRegistration");
                });

        // 2. console.enabled=false 时绝不挂载控制面控制器与安全过滤器
        webRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=false",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(AdminSystemController.class);
                    assertThat(ctx).doesNotHaveBean(AdminDefinitionController.class);
                    assertThat(ctx).doesNotHaveBean(AdminExecutionController.class);
                    assertThat(ctx).doesNotHaveBean(ExecutionLogStreamService.class);
                    assertThat(ctx).doesNotHaveBean(AdminConsoleUiController.class);
                    assertThat(ctx).doesNotHaveBean(AdminConsoleResourceWebMvcConfigurer.class);
                    assertThat(ctx).doesNotHaveBean("atengJobConsoleSecurityFilterRegistration");
                });

        // 3. 非 Web 宿主缺失 spring-webmvc 与 jakarta.servlet 时零报错启动且不挂载 Web 控制器
        baseRunner.withConfiguration(AutoConfigurations.of(
                        AtengJobSecurityBridgeAutoConfiguration.class,
                        AtengJobAdminWebAutoConfiguration.class))
                .withClassLoader(new FilteredClassLoader("org.springframework.web.servlet.", "jakarta.servlet."))
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=true",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(JobEngine.class);
                    assertThat(ctx).doesNotHaveBean(AdminSystemController.class);
                    assertThat(ctx).doesNotHaveBean(AdminDefinitionController.class);
                    assertThat(ctx).doesNotHaveBean(AdminExecutionController.class);
                    assertThat(ctx).doesNotHaveBean(ExecutionLogStreamService.class);
                    assertThat(ctx).doesNotHaveBean(AdminConsoleUiController.class);
                    assertThat(ctx).doesNotHaveBean(AdminConsoleResourceWebMvcConfigurer.class);
                    assertThat(ctx).doesNotHaveBean("atengJobConsoleSecurityFilterRegistration");
                });
    }

    @Test
    void handlesModeValidationFailFastAndZeroResidueAutoBackoffWithoutDataSource() {
        WebApplicationContextRunner noDsWebRunner = new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        JacksonAutoConfiguration.class,
                        DispatcherServletAutoConfiguration.class,
                        WebMvcAutoConfiguration.class,
                        AtengJobMicrometerAutoConfiguration.class,
                        AtengJobMicrometerTracingAutoConfiguration.class,
                        AtengJobLogbackMdcAutoConfiguration.class,
                        AtengJobAutoConfiguration.class,
                        AtengJobConsoleAutoConfiguration.class,
                        AtengJobSecurityBridgeAutoConfiguration.class,
                        AtengJobAdminWebAutoConfiguration.class
                ))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(Tracer.class, () -> Tracer.NOOP);

        // 1. mode=auto 且无 DataSource：嵌入式 7 类全部零残留退让（含 Spring Security 桥接与三类可观测 Bean）
        noDsWebRunner.withPropertyValues(
                        "ateng.job.console.enabled=true",
                        "ateng.job.console.auth.spring-security.enabled=true",
                        "ateng.job.log.mdc-bridge-enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(AtengJobProperties.class);
                    assertThat(ctx).doesNotHaveBean(JobEngine.class);
                    assertThat(ctx).doesNotHaveBean(AtengJobConsoleRoleMarker.class);
                    assertThat(ctx).doesNotHaveBean(AtengJobAuthProvider.class);
                    assertThat(ctx).doesNotHaveBean(AdminSystemController.class);
                    assertThat(ctx).doesNotHaveBean(MicrometerJobObservationListener.class);
                    assertThat(ctx).doesNotHaveBean(TraceContextProvider.class);
                    assertThat(ctx).doesNotHaveBean(AtengJobLogbackMdcBridge.class);
                });

        // 2. mode=embedded 但无 DataSource：启动期立即快速失败
        noDsWebRunner.withPropertyValues("ateng.job.mode=embedded")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .rootCause()
                            .hasMessageContaining("ateng.job.mode=embedded")
                            .hasMessageContaining("DataSource");
                });

        // 3. 单引嵌入式 Starter 且配置 mode=remote：缺失 Worker Starter 立即快速失败
        baseRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.mode=remote")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .rootCause()
                            .hasMessageContaining("ateng-job-worker-spring-boot-starter");
                });

        // 4. 非法 mode 立即快速失败，但 enabled=false 时短路跳过校验
        baseRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.mode=unknown")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class)
                            .rootCause()
                            .hasMessageContaining("unknown");
                });

        baseRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.enabled=false",
                        "ateng.job.mode=unknown")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(JobEngine.class);
                    assertThat(ctx).doesNotHaveBean(AtengJobProperties.class);
                });
    }
}
