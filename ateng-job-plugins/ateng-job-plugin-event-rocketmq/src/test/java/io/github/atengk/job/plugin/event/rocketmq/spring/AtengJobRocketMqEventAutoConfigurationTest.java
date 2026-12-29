package io.github.atengk.job.plugin.event.rocketmq.spring;

import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.LoggingAlertExecutionEventSink;
import io.github.atengk.job.plugin.event.rocketmq.RocketMqExecutionEventSink;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerAutoConfiguration;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AtengJobRocketMqEventAutoConfiguration} 自动装配、Relaxed Binding、
 * Starter 聚合、Micrometer 软桥接与缺失 Proxy 地址 fail-fast 单测。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AtengJobRocketMqEventAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AtengJobRocketMqEventAutoConfiguration.class));

    @Test
    void disabledByDefaultAndWhenGlobalJobDisabled() {
        contextRunner.run(ctx -> assertThat(ctx).doesNotHaveBean(RocketMqExecutionEventSink.class));

        contextRunner
                .withPropertyValues(
                        "ateng.job.enabled=false",
                        "ateng.job.event.rocketmq.enabled=true",
                        "ateng.job.event.rocketmq.endpoints=127.0.0.1:8081"
                )
                .run(ctx -> assertThat(ctx).doesNotHaveBean(RocketMqExecutionEventSink.class));
    }

    @Test
    void bindsRelaxedEnvPropertiesTagMappingsAndKeepsGaugeAliveAfterGc() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        contextRunner
                .withBean(MeterRegistry.class, () -> registry)
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of(
                                "ATENG_JOB_VIRTUAL_THREADS", "true",
                                "ATENG_JOB_EVENT_ROCKETMQ_ENDPOINTS", "10.0.2.10:8081;10.0.2.11:8081"
                        ))))
                .withPropertyValues(
                        "ateng.job.event.rocketmq.enabled=true",
                        "ateng.job.event.rocketmq.topic=ateng-job-custom-events",
                        "ateng.job.event.rocketmq.namespace=prod-ns",
                        "ateng.job.event.rocketmq.tag-prefix=job_",
                        "ateng.job.event.rocketmq.tag-mappings.ALERT_TRIGGERED=alert_high",
                        "ateng.job.event.rocketmq.access-key=AK_SAMPLE",
                        "ateng.job.event.rocketmq.secret-key=SK_SAMPLE_SECRET"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(RocketMqExecutionEventSink.class);
                    assertThat(ctx).hasSingleBean(ExecutionEventSink.class);

                    RocketMqExecutionEventSink sink = ctx.getBean(RocketMqExecutionEventSink.class);
                    assertThat(sink.dispatchConfig().virtualThreads()).isTrue();
                    assertThat(sink.config().endpoints()).isEqualTo("10.0.2.10:8081;10.0.2.11:8081");
                    assertThat(sink.config().topic()).isEqualTo("ateng-job-custom-events");
                    assertThat(sink.config().namespace()).isEqualTo("prod-ns");
                    assertThat(sink.config().resolveTag(ExecutionEventType.EXECUTION_SUCCEEDED))
                            .isEqualTo("job_EXECUTION_SUCCEEDED");
                    assertThat(sink.config().resolveTag(ExecutionEventType.ALERT_TRIGGERED))
                            .isEqualTo("alert_high");

                    // GC 后队列水位 Gauge 保持有限值不退化为 NaN
                    System.gc();
                    Gauge queueGauge = registry.find("ateng.job.event.queue.size").tag("channel", "rocketmq").gauge();
                    assertThat(queueGauge).isNotNull();
                    assertThat(Double.isFinite(queueGauge.value())).isTrue();
                });
    }

    @Test
    void integratesWithAtengJobAutoConfigurationAndSharesSingleStarterMicrometerMetricsBean() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_rocketmq_spring_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        AtengJobMicrometerAutoConfiguration.class,
                        AtengJobRocketMqEventAutoConfiguration.class,
                        AtengJobAutoConfiguration.class
                ))
                .withBean(DataSource.class, () -> ds)
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues(
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=false",
                        "ateng.job.event.rocketmq.enabled=true",
                        "ateng.job.event.rocketmq.endpoints=127.0.0.1:8081"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(EventDeliveryMetrics.class);
                    assertThat(ctx.getBeansOfType(ExecutionEventSink.class).values())
                            .anyMatch(LoggingAlertExecutionEventSink.class::isInstance)
                            .anyMatch(RocketMqExecutionEventSink.class::isInstance);
                });
    }

    @Test
    void failsFastWhenEndpointsMissingAcceptsEmptyTagMappingsAndStartsCleanlyWithoutMicrometer() {
        AtengJobRocketMqEventProperties props = new AtengJobRocketMqEventProperties();
        props.setEndpoints("127.0.0.1:8081");
        props.setTagMappings(Map.of());
        assertThat(props.toConfig(null).tagMappings()).isEmpty();

        contextRunner
                .withPropertyValues("ateng.job.event.rocketmq.enabled=true")
                .run(ctx -> assertThat(ctx).hasFailed());

        contextRunner
                .withClassLoader(new FilteredClassLoader(MeterRegistry.class))
                .withPropertyValues(
                        "ateng.job.event.rocketmq.enabled=true",
                        "ateng.job.event.rocketmq.endpoints=127.0.0.1:8081"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(RocketMqExecutionEventSink.class);
                });
    }
}
