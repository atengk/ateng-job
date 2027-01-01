package io.github.atengk.job.server;

import io.github.atengk.job.admin.sse.ExecutionLogStreamService;
import io.github.atengk.job.admin.web.AdminCalendarController;
import io.github.atengk.job.admin.web.AdminConsoleResourceWebMvcConfigurer;
import io.github.atengk.job.admin.web.AdminConsoleUiController;
import io.github.atengk.job.admin.web.AdminDefinitionController;
import io.github.atengk.job.admin.web.AdminExecutionController;
import io.github.atengk.job.admin.web.AdminSystemController;
import io.github.atengk.job.admin.web.AdminWorkflowController;
import io.github.atengk.job.admin.web.ScopedJsonWebMvcConfigurer;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.plugin.event.kafka.KafkaExecutionEventSink;
import io.github.atengk.job.plugin.event.kafka.spring.AtengJobKafkaEventAutoConfiguration;
import io.github.atengk.job.plugin.event.rabbitmq.RabbitMqExecutionEventSink;
import io.github.atengk.job.plugin.event.rabbitmq.spring.AtengJobRabbitMqEventAutoConfiguration;
import io.github.atengk.job.plugin.event.rocketmq.RocketMqExecutionEventSink;
import io.github.atengk.job.plugin.event.rocketmq.spring.AtengJobRocketMqEventAutoConfiguration;
import io.github.atengk.job.plugin.event.webhook.WebhookExecutionEventSink;
import io.github.atengk.job.plugin.event.webhook.spring.AtengJobWebhookEventAutoConfiguration;
import io.github.atengk.job.plugin.expr.cel.CelWorkflowConditionEvaluator;
import io.github.atengk.job.plugin.expr.cel.spring.AtengJobCelExpressionAutoConfiguration;
import io.github.atengk.job.plugin.log.clickhouse.ClickHouseJobLogStore;
import io.github.atengk.job.plugin.log.clickhouse.spring.AtengJobClickHouseLogAutoConfiguration;
import io.github.atengk.job.plugin.log.es.EsJobLogStore;
import io.github.atengk.job.plugin.log.es.spring.AtengJobEsLogAutoConfiguration;
import io.github.atengk.job.plugin.log.loki.LokiJobLogStore;
import io.github.atengk.job.plugin.log.loki.spring.AtengJobLokiLogAutoConfiguration;
import io.github.atengk.job.plugin.log.s3.S3JobLogStore;
import io.github.atengk.job.plugin.log.s3.spring.AtengJobS3LogAutoConfiguration;
import io.github.atengk.job.plugin.wakeup.redis.RedisScheduleWakeupNotifier;
import io.github.atengk.job.plugin.wakeup.redis.spring.AtengJobRedisWakeupAutoConfiguration;
import io.github.atengk.job.spring.AtengJobMode;
import io.github.atengk.job.spring.autoconfigure.AtengJobAdminWebAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobConsoleAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobConsoleRoleMarker;
import io.github.atengk.job.spring.autoconfigure.AtengJobLifecycle;
import io.github.atengk.job.spring.autoconfigure.AtengJobLogbackMdcAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerTracingAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobProperties;
import io.github.atengk.job.spring.autoconfigure.AtengJobSecurityBridgeAutoConfiguration;
import io.github.atengk.job.spring.logging.AtengJobLogbackMdcBridge;
import io.github.atengk.job.spring.observability.MicrometerJobObservationListener;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import io.github.atengk.job.transport.http.HttpJobClient;
import io.github.atengk.job.transport.http.HttpPullTransport;
import io.github.atengk.job.transport.http.HttpWorkflowClient;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerLifecycle;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerLogbackMdcAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerMicrometerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerMicrometerTracingAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerProperties;
import io.github.atengk.job.worker.spring.logging.WorkerLogbackMdcBridge;
import io.github.atengk.job.worker.spring.observability.WorkerMicrometerObservationListener;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperties;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 双 Starter 同类路径下 {@code ateng.job.mode}（{@code auto} / {@code embedded} / {@code remote}）
 * 全矩阵自动装配与防回归守卫测试（#173 / ADR-0010）。
 *
 * <p>同时加载嵌入式 Starter 全部 7 个自动配置类、零 DB Worker Starter 全部 4 个自动配置类及
 * 10 个官方扩展插件，在含 {@link DataSource} + Spring WebMVC + {@link MeterRegistry} + Logback 的真实场景中，
 * 验证三态切换、属性前缀零冲突、表迁移与过滤器零残留、观测 Bean 唯一不重复、前提缺失快速失败、
 * 独立 {@code ateng-job-server} 拒绝 {@code remote} 模式以及 Spring Boot 3.3.x 字节码兼容。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
@ExtendWith(OutputCaptureExtension.class)
class DualStarterModeSwitchingTest {

    private static final Class<?>[] DUAL_STARTER_AUTO_CONFIGS = {
            // 嵌入式 Starter（7 类）
            AtengJobMicrometerAutoConfiguration.class,
            AtengJobMicrometerTracingAutoConfiguration.class,
            AtengJobLogbackMdcAutoConfiguration.class,
            AtengJobAutoConfiguration.class,
            AtengJobConsoleAutoConfiguration.class,
            AtengJobSecurityBridgeAutoConfiguration.class,
            AtengJobAdminWebAutoConfiguration.class,
            // 远程 Worker Starter（4 类）
            AtengJobWorkerMicrometerAutoConfiguration.class,
            AtengJobWorkerMicrometerTracingAutoConfiguration.class,
            AtengJobWorkerLogbackMdcAutoConfiguration.class,
            AtengJobWorkerAutoConfiguration.class
    };

    private static final Class<?>[] ALL_TEN_PLUGIN_AUTO_CONFIGS = {
            AtengJobRedisWakeupAutoConfiguration.class,
            AtengJobLokiLogAutoConfiguration.class,
            AtengJobS3LogAutoConfiguration.class,
            AtengJobEsLogAutoConfiguration.class,
            AtengJobClickHouseLogAutoConfiguration.class,
            AtengJobCelExpressionAutoConfiguration.class,
            AtengJobWebhookEventAutoConfiguration.class,
            AtengJobKafkaEventAutoConfiguration.class,
            AtengJobRabbitMqEventAutoConfiguration.class,
            AtengJobRocketMqEventAutoConfiguration.class
    };

    private static String uniqueH2Url(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    private WebApplicationContextRunner dualStarterWebRunnerWithDataSource() {
        return new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        DataSourceAutoConfiguration.class,
                        DataSourceTransactionManagerAutoConfiguration.class,
                        JacksonAutoConfiguration.class,
                        DispatcherServletAutoConfiguration.class,
                        WebMvcAutoConfiguration.class
                ))
                .withConfiguration(AutoConfigurations.of(DUAL_STARTER_AUTO_CONFIGS))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new);
    }

    private WebApplicationContextRunner dualStarterWebRunnerWithoutDataSource() {
        return new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        JacksonAutoConfiguration.class,
                        DispatcherServletAutoConfiguration.class,
                        WebMvcAutoConfiguration.class
                ))
                .withConfiguration(AutoConfigurations.of(DUAL_STARTER_AUTO_CONFIGS))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new);
    }

    @Test
    void autoModeWithDataSourceActivatesEmbeddedAndBacksOffWorkerCompletely(CapturedOutput output) {
        // 默认未配置、空串与真实含空格未裁剪空白串（兼容 ${ATENG_JOB_MODE:}）均等价于 auto，有 DataSource 时装配嵌入式
        for (String configuredMode : new String[]{null, "", "   "}) {
            WebApplicationContextRunner runner = dualStarterWebRunnerWithDataSource()
                    .withPropertyValues(
                            "spring.datasource.url=" + uniqueH2Url("auto_ds"),
                            "ateng.job.scheduler.enabled=false",
                            "ateng.job.worker.enabled=false",
                            "ateng.job.console.enabled=true",
                            "ateng.job.retention.enabled=false",
                            "ateng.job.log.mdc-bridge-enabled=true",
                            "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                    );
            if (configuredMode != null) {
                // 使用 MapPropertySource 保留原始空白字符，绕开 withPropertyValues 预裁剪以验证真实 Spring 绑定语义
                runner = runner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("raw-mode-source", Map.of("ateng.job.mode", configuredMode))));
            }
            runner.run(ctx -> {
                assertThat(ctx).hasNotFailed();
                assertThat(ctx).hasSingleBean(AtengJobProperties.class);
                assertThat(ctx.getBean(AtengJobProperties.class).getMode()).isEqualTo(AtengJobMode.AUTO);
                assertThat(ctx).doesNotHaveBean(AtengJobWorkerProperties.class);

                assertThat(ctx).hasSingleBean(JdbcJobExecutionStore.class);
                assertThat(ctx).hasSingleBean(DirectJdbcTransport.class);
                assertThat(ctx).hasSingleBean(JobEngine.class);
                assertThat(ctx).hasSingleBean(JobClient.class);
                assertThat(ctx).hasSingleBean(WorkflowClient.class);
                assertThat(ctx).hasSingleBean(AtengJobConsoleRoleMarker.class);
                assertThat(ctx).hasSingleBean(AdminSystemController.class);
                assertThat(ctx).hasSingleBean(AdminDefinitionController.class);
                assertThat(ctx).hasSingleBean(AdminExecutionController.class);
                assertThat(ctx).hasSingleBean(AdminConsoleResourceWebMvcConfigurer.class);
                assertThat(ctx).hasSingleBean(ScopedJsonWebMvcConfigurer.class);
                assertThat(ctx).hasBean("atengJobConsoleSecurityFilterRegistration");
                assertThat(ctx).hasSingleBean(MicrometerJobObservationListener.class);
                assertThat(ctx).hasSingleBean(AtengJobLogbackMdcBridge.class);

                assertThat(ctx).doesNotHaveBean(HttpPullTransport.class);
                assertThat(ctx).doesNotHaveBean(HttpJobClient.class);
                assertThat(ctx).doesNotHaveBean(HttpWorkflowClient.class);
                assertThat(ctx).doesNotHaveBean(WorkerMicrometerObservationListener.class);
                assertThat(ctx).doesNotHaveBean(WorkerLogbackMdcBridge.class);
                assertThat(ctx).doesNotHaveBean(AtengJobWorkerLifecycle.class);
            });
        }
        assertThat(output.getAll()).contains("runMode=EMBEDDED(configured=auto)");
    }

    @Test
    void autoModeWithoutDataSourceBacksOffAllEmbeddedConfigsWithZeroResidueAndActivatesWorker(CapturedOutput output) {
        dualStarterWebRunnerWithoutDataSource()
                .withPropertyValues(
                        "ateng.job.worker-group=orders",
                        "ateng.job.console.enabled=true",
                        "ateng.job.log.mdc-bridge-enabled=true",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080",
                        "ateng.job.remote.fail-fast-on-startup-register=false"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(DataSource.class);

                    // 嵌入式 7 类零残留退让（含 Properties、ConsoleRoleMarker、Web 控制器/过滤器与观测 Bean）
                    assertNoEmbeddedBeans(ctx);

                    // 远程 Worker 4 类完整接管且观测 Bean 唯一
                    assertThat(ctx).hasSingleBean(AtengJobWorkerProperties.class);
                    assertThat(ctx.getBean(AtengJobWorkerProperties.class).getMode()).isEqualTo(AtengJobMode.AUTO);
                    assertThat(ctx).hasSingleBean(HttpPullTransport.class);
                    assertThat(ctx).hasSingleBean(HttpJobClient.class);
                    assertThat(ctx).hasSingleBean(HttpWorkflowClient.class);
                    assertThat(ctx).hasSingleBean(JobClient.class);
                    assertThat(ctx).hasSingleBean(WorkflowClient.class);
                    assertThat(ctx).hasSingleBean(JobEngine.class);
                    assertThat(ctx).hasSingleBean(WorkerMicrometerObservationListener.class);
                    assertThat(ctx).hasSingleBean(WorkerLogbackMdcBridge.class);
                    assertThat(ctx).hasSingleBean(AtengJobWorkerLifecycle.class);
                });
        assertThat(output.getAll())
                .contains("mode=REMOTE_HTTP_PULL")
                .contains("runMode=REMOTE(configured=auto)");
    }

    @Test
    void embeddedModeLocksEmbeddedAndSupportsCaseInsensitiveEnvRelaxedBinding(CapturedOutput output) {
        dualStarterWebRunnerWithDataSource()
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("test-env", Map.of("ATENG_JOB_MODE", "EMBEDDED"))))
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("locked_embedded"),
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=true",
                        "ateng.job.retention.enabled=false",
                        "ateng.job.log.mdc-bridge-enabled=true"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(AtengJobProperties.class);
                    assertThat(ctx.getBean(AtengJobProperties.class).getMode()).isEqualTo(AtengJobMode.EMBEDDED);
                    assertThat(ctx).hasSingleBean(JdbcJobExecutionStore.class);
                    assertThat(ctx).hasSingleBean(MicrometerJobObservationListener.class);
                    assertThat(ctx).hasSingleBean(AtengJobLogbackMdcBridge.class);

                    assertThat(ctx).doesNotHaveBean(AtengJobWorkerProperties.class);
                    assertThat(ctx).doesNotHaveBean(HttpPullTransport.class);
                    assertThat(ctx).doesNotHaveBean(WorkerMicrometerObservationListener.class);
                    assertThat(ctx).doesNotHaveBean(WorkerLogbackMdcBridge.class);
                });
        assertThat(output.getAll()).contains("runMode=EMBEDDED(configured=embedded)");
    }

    @Test
    void remoteModeWithDataSourceWebMvcAndAllTenPluginsEnabledBacksOffEmbeddedAndPluginsCompletely(CapturedOutput output) {
        String h2Url = uniqueH2Url("remote_with_ds_and_plugins");
        dualStarterWebRunnerWithDataSource()
                .withConfiguration(AutoConfigurations.of(ALL_TEN_PLUGIN_AUTO_CONFIGS))
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("test-env", Map.of("ATENG_JOB_MODE", "ReMoTe"))))
                .withPropertyValues(
                        "spring.datasource.url=" + h2Url,
                        "ateng.job.worker-group=billing",
                        "ateng.job.console.enabled=true",
                        "ateng.job.log.mdc-bridge-enabled=true",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080",
                        "ateng.job.remote.fail-fast-on-startup-register=false",
                        // 刻意同时打开全部 10 个官方插件（含四款互斥日志插件），验证 remote 模式下全部在解析期静默退让
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.uri=redis://127.0.0.1:16379/0",
                        "ateng.job.log.loki.enabled=true",
                        "ateng.job.log.loki.endpoint=http://127.0.0.1:3100",
                        "ateng.job.log.s3.enabled=true",
                        "ateng.job.log.s3.bucket=test-bucket",
                        "ateng.job.log.s3.access-key=ak",
                        "ateng.job.log.s3.secret-key=sk",
                        "ateng.job.log.es.enabled=true",
                        "ateng.job.log.es.endpoint=http://127.0.0.1:9200",
                        "ateng.job.log.clickhouse.enabled=true",
                        "ateng.job.log.clickhouse.endpoint=http://127.0.0.1:8123",
                        "ateng.job.expr.cel.enabled=true",
                        "ateng.job.event.webhook.enabled=true",
                        "ateng.job.event.webhook.url=https://hooks.example.com/ateng-job",
                        "ateng.job.event.kafka.enabled=true",
                        "ateng.job.event.kafka.bootstrap-servers=127.0.0.1:9092",
                        "ateng.job.event.rabbitmq.enabled=true",
                        "ateng.job.event.rabbitmq.host=127.0.0.1",
                        "ateng.job.event.rocketmq.enabled=true",
                        "ateng.job.event.rocketmq.endpoints=127.0.0.1:8081"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(DataSource.class);

                    // 1. 宿主数据库内严禁执行任何 ateng-job 表迁移
                    JdbcTemplate jdbc = new JdbcTemplate(ctx.getBean(DataSource.class));
                    Integer atengTables = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME LIKE 'ATENG_JOB_%'",
                            Integer.class);
                    assertThat(atengTables).isZero();

                    // 2. 嵌入式侧全部 7 个自动配置类零残留退让
                    assertNoEmbeddedBeans(ctx);

                    // 3. 全部 10 个官方扩展插件零残留退让
                    assertThat(ctx).doesNotHaveBean(RedisScheduleWakeupNotifier.class);
                    assertThat(ctx).doesNotHaveBean(LokiJobLogStore.class);
                    assertThat(ctx).doesNotHaveBean(S3JobLogStore.class);
                    assertThat(ctx).doesNotHaveBean(EsJobLogStore.class);
                    assertThat(ctx).doesNotHaveBean(ClickHouseJobLogStore.class);
                    assertThat(ctx).doesNotHaveBean(CelWorkflowConditionEvaluator.class);
                    assertThat(ctx).doesNotHaveBean(WebhookExecutionEventSink.class);
                    assertThat(ctx).doesNotHaveBean(KafkaExecutionEventSink.class);
                    assertThat(ctx).doesNotHaveBean(RabbitMqExecutionEventSink.class);
                    assertThat(ctx).doesNotHaveBean(RocketMqExecutionEventSink.class);

                    // 4. 远程 Worker 4 类正常激活且 Bean 唯一
                    assertThat(ctx).hasSingleBean(AtengJobWorkerProperties.class);
                    assertThat(ctx.getBean(AtengJobWorkerProperties.class).getMode()).isEqualTo(AtengJobMode.REMOTE);
                    assertThat(ctx).hasSingleBean(HttpPullTransport.class);
                    assertThat(ctx).hasSingleBean(HttpJobClient.class);
                    assertThat(ctx).hasSingleBean(HttpWorkflowClient.class);
                    assertThat(ctx).hasSingleBean(JobClient.class);
                    assertThat(ctx).hasSingleBean(WorkflowClient.class);
                    assertThat(ctx).hasSingleBean(JobEngine.class);
                    assertThat(ctx).hasSingleBean(WorkerMicrometerObservationListener.class);
                    assertThat(ctx).hasSingleBean(WorkerLogbackMdcBridge.class);
                    assertThat(ctx).hasSingleBean(AtengJobWorkerLifecycle.class);
                });
        assertThat(output.getAll())
                .contains("mode=REMOTE_HTTP_PULL")
                .contains("runMode=REMOTE(configured=remote)");
    }

    @Test
    void remoteModeSupportsRemoteClientOnlyWhenWorkerLoopDisabled(CapturedOutput output) {
        dualStarterWebRunnerWithDataSource()
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("remote_client_only"),
                        "ateng.job.mode=remote",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertNoEmbeddedBeans(ctx);
                    assertThat(ctx).hasSingleBean(HttpJobClient.class);
                    assertThat(ctx).hasSingleBean(HttpWorkflowClient.class);
                    assertThat(ctx).doesNotHaveBean(JobEngine.class);
                });
        assertThat(output.getAll())
                .contains("mode=REMOTE_CLIENT_ONLY")
                .contains("runMode=REMOTE(configured=remote)");
    }

    @Test
    void failsFastOnInvalidModeAndShortCircuitsWhenGlobalDisabled() {
        // 1. 非法取值在条件求值阶段立即快速失败
        dualStarterWebRunnerWithDataSource()
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("invalid_mode"),
                        "ateng.job.mode=hybrid"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class)
                            .rootCause()
                            .hasMessageContaining("ateng.job.mode")
                            .hasMessageContaining("hybrid");
                });

        // 2. 总开关 ateng.job.enabled=false 直接短路，不校验 mode 且零 Bean 装配
        dualStarterWebRunnerWithDataSource()
                .withConfiguration(AutoConfigurations.of(ALL_TEN_PLUGIN_AUTO_CONFIGS))
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("disabled_short_circuit"),
                        "ateng.job.enabled=false",
                        "ateng.job.mode=invalid-ignored",
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.expr.cel.enabled=true"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertNoEmbeddedBeans(ctx);
                    assertThat(ctx).doesNotHaveBean(AtengJobWorkerProperties.class);
                    assertThat(ctx).doesNotHaveBean(JobEngine.class);
                    assertThat(ctx).doesNotHaveBean(JobClient.class);
                    assertThat(ctx).doesNotHaveBean(RedisScheduleWakeupNotifier.class);
                    assertThat(ctx).doesNotHaveBean(CelWorkflowConditionEvaluator.class);
                });
    }

    @Test
    void failsFastWhenExplicitModePrerequisitesAreMissing() {
        // 1. mode=embedded 但容器无可用 DataSource（含仅有 autowireCandidate=false 非候选 Bean）-> 启动期明确快速失败
        dualStarterWebRunnerWithoutDataSource()
                .withPropertyValues("ateng.job.mode=embedded")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .rootCause()
                            .hasMessageContaining("ateng.job.mode=embedded")
                            .hasMessageContaining("DataSource");
                });

        dualStarterWebRunnerWithoutDataSource()
                .withBean("nonCandidateDs", DataSource.class, () -> {
                    org.h2.jdbcx.JdbcDataSource ds = new org.h2.jdbcx.JdbcDataSource();
                    ds.setURL(uniqueH2Url("non_candidate"));
                    return ds;
                }, bd -> bd.setAutowireCandidate(false))
                .withPropertyValues("ateng.job.mode=embedded")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .rootCause()
                            .hasMessageContaining("ateng.job.mode=embedded")
                            .hasMessageContaining("DataSource");
                });

        // 2. mode=remote 但类路径缺少 Worker Starter -> 启动期明确快速失败
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader(AtengJobWorkerAutoConfiguration.class))
                .withConfiguration(AutoConfigurations.of(
                        DataSourceAutoConfiguration.class,
                        AtengJobAutoConfiguration.class
                ))
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("missing_worker_starter"),
                        "ateng.job.mode=remote"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .rootCause()
                            .hasMessageContaining("ateng.job.mode=remote")
                            .hasMessageContaining("ateng-job-worker-spring-boot-starter");
                });

        // 3. mode=embedded 但类路径缺少嵌入式 Starter -> 启动期明确快速失败
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader(AtengJobAutoConfiguration.class))
                .withConfiguration(AutoConfigurations.of(
                        JacksonAutoConfiguration.class,
                        AtengJobWorkerAutoConfiguration.class
                ))
                .withPropertyValues(
                        "ateng.job.mode=embedded",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .rootCause()
                            .hasMessageContaining("ateng.job.mode=embedded")
                            .hasMessageContaining("ateng-job-spring-boot-starter");
                });
    }

    @Test
    void standaloneServerRejectsRemoteModeFailFastAndAllowsEmbeddedOrAuto() {
        // 独立服务端误配 ateng.job.mode=remote 时立即快速失败
        new WebApplicationContextRunner()
                .withUserConfiguration(ServerSecurityConfiguration.class)
                .withConfiguration(AutoConfigurations.of(
                        DataSourceAutoConfiguration.class,
                        DataSourceTransactionManagerAutoConfiguration.class,
                        JacksonAutoConfiguration.class,
                        DispatcherServletAutoConfiguration.class,
                        WebMvcAutoConfiguration.class
                ))
                .withConfiguration(AutoConfigurations.of(DUAL_STARTER_AUTO_CONFIGS))
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("server_reject_remote"),
                        "ateng.job.mode=remote",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .rootCause()
                            .hasMessageContaining("ateng-job-server")
                            .hasMessageContaining("ateng.job.mode=remote");
                });

        // 独立服务端配置 ateng.job.mode=auto 或 embedded 时均正常启动
        for (String allowedMode : new String[]{"auto", "embedded"}) {
            new WebApplicationContextRunner()
                    .withUserConfiguration(ServerSecurityConfiguration.class)
                    .withConfiguration(AutoConfigurations.of(
                            DataSourceAutoConfiguration.class,
                            DataSourceTransactionManagerAutoConfiguration.class,
                            JacksonAutoConfiguration.class,
                            DispatcherServletAutoConfiguration.class,
                            WebMvcAutoConfiguration.class
                    ))
                    .withConfiguration(AutoConfigurations.of(DUAL_STARTER_AUTO_CONFIGS))
                    .withPropertyValues(
                            "spring.datasource.url=" + uniqueH2Url("server_allow_" + allowedMode),
                            "ateng.job.mode=" + allowedMode,
                            "ateng.job.scheduler.enabled=false",
                            "ateng.job.worker.enabled=false",
                            "ateng.job.retention.enabled=false"
                    )
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        assertThat(ctx).hasSingleBean(AtengJobEngineHealthIndicator.class);
                        assertThat(ctx).hasSingleBean(JdbcJobExecutionStore.class);
                        assertThat(ctx).doesNotHaveBean(AtengJobWorkerProperties.class);
                    });
        }
    }

    @Test
    void supportsDualStarterSwitchingUnderSimulatedSpringBoot33ClassLoader() {
        // 屏蔽 Spring Boot 3.4+ ConditionalOnProperties，模拟 Spring Boot 3.3.x 宿主运行期
        dualStarterWebRunnerWithDataSource()
                .withClassLoader(new FilteredClassLoader(ConditionalOnProperties.class))
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("boot33_remote"),
                        "ateng.job.mode=remote",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080",
                        "ateng.job.remote.fail-fast-on-startup-register=false"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertNoEmbeddedBeans(ctx);
                    assertThat(ctx).hasSingleBean(HttpPullTransport.class);
                    assertThat(ctx).hasSingleBean(WorkerMicrometerObservationListener.class);
                });

        dualStarterWebRunnerWithDataSource()
                .withClassLoader(new FilteredClassLoader(ConditionalOnProperties.class))
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("boot33_embedded"),
                        "ateng.job.mode=embedded",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.retention.enabled=false"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(JdbcJobExecutionStore.class);
                    assertThat(ctx).hasSingleBean(AdminSystemController.class);
                    assertThat(ctx).doesNotHaveBean(AtengJobWorkerProperties.class);
                });
    }

    @Test
    void dualStarterAndPluginImportsCatalogAreFullyCoveredByMatrixTest() throws IOException {
        Set<String> declared = SpringBoot33CompatBytecodeGuardTest.discoverAtengJobAutoConfigurationImports();
        Set<String> covered = new LinkedHashSet<>();
        Arrays.stream(DUAL_STARTER_AUTO_CONFIGS).map(Class::getName).collect(Collectors.toCollection(() -> covered));
        Arrays.stream(ALL_TEN_PLUGIN_AUTO_CONFIGS).map(Class::getName).collect(Collectors.toCollection(() -> covered));

        assertThat(covered)
                .as("所有已发布的双 Starter 与官方插件自动装配类必须全部纳入双模切换矩阵测试，防止后续新增类漏加模式条件")
                .containsExactlyInAnyOrderElementsOf(declared);
    }

    private static void assertNoEmbeddedBeans(org.springframework.boot.test.context.assertj.AssertableWebApplicationContext ctx) {
        assertThat(ctx).doesNotHaveBean(AtengJobProperties.class);
        assertThat(ctx).doesNotHaveBean(JdbcSchemaMigrator.class);
        assertThat(ctx).doesNotHaveBean(JobExecutionStore.class);
        assertThat(ctx).doesNotHaveBean(DirectJdbcTransport.class);
        assertThat(ctx).doesNotHaveBean(AtengJobLifecycle.class);
        assertThat(ctx).doesNotHaveBean(AtengJobConsoleRoleMarker.class);
        assertThat(ctx).doesNotHaveBean(AdminSystemController.class);
        assertThat(ctx).doesNotHaveBean(AdminDefinitionController.class);
        assertThat(ctx).doesNotHaveBean(AdminExecutionController.class);
        assertThat(ctx).doesNotHaveBean(AdminCalendarController.class);
        assertThat(ctx).doesNotHaveBean(AdminWorkflowController.class);
        assertThat(ctx).doesNotHaveBean(AdminConsoleUiController.class);
        assertThat(ctx).doesNotHaveBean(ExecutionLogStreamService.class);
        assertThat(ctx).doesNotHaveBean(AdminConsoleResourceWebMvcConfigurer.class);
        assertThat(ctx).doesNotHaveBean(ScopedJsonWebMvcConfigurer.class);
        assertThat(ctx).doesNotHaveBean("atengJobConsoleSecurityFilterRegistration");
        assertThat(ctx).doesNotHaveBean(MicrometerJobObservationListener.class);
        assertThat(ctx).doesNotHaveBean(AtengJobLogbackMdcBridge.class);
    }
}
