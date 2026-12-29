package io.github.atengk.job.plugin.event.rabbitmq.spring;

import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.LoggingAlertExecutionEventSink;
import io.github.atengk.job.plugin.event.rabbitmq.RabbitMqExecutionEventSink;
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
 * {@link AtengJobRabbitMqEventAutoConfiguration} 自动装配、宿主 {@code spring.rabbitmq.*} 复用、
 * Relaxed Binding、Starter 聚合与 Micrometer 软桥接单测。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AtengJobRabbitMqEventAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AtengJobRabbitMqEventAutoConfiguration.class));

    @Test
    void disabledByDefaultAndWhenGlobalJobDisabled() {
        contextRunner.run(ctx -> assertThat(ctx).doesNotHaveBean(RabbitMqExecutionEventSink.class));

        contextRunner
                .withPropertyValues(
                        "ateng.job.enabled=false",
                        "ateng.job.event.rabbitmq.enabled=true"
                )
                .run(ctx -> assertThat(ctx).doesNotHaveBean(RabbitMqExecutionEventSink.class));
    }

    @Test
    void reusesHostSpringRabbitMqPropertiesWithExplicitOverrideAndKeepsGaugeAliveAfterGc() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        contextRunner
                .withBean(MeterRegistry.class, () -> registry)
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of(
                                "ATENG_JOB_VIRTUAL_THREADS", "true",
                                "SPRING_RABBITMQ_VIRTUAL_HOST", "/orders-vhost"
                        ))))
                .withPropertyValues(
                        "ateng.job.event.rabbitmq.enabled=true",
                        "ateng.job.event.rabbitmq.exchange=ateng.custom.exchange",
                        "ateng.job.event.rabbitmq.routing-key-template=job.{tenantId}.{eventType}",
                        "ateng.job.event.rabbitmq.persistent=false",
                        "spring.rabbitmq.host=10.0.0.31",
                        "spring.rabbitmq.port=5673",
                        "spring.rabbitmq.username=host-user",
                        "spring.rabbitmq.password=HOST_SECRET_123",
                        "ateng.job.event.rabbitmq.port=5679"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(RabbitMqExecutionEventSink.class);
                    assertThat(ctx).hasSingleBean(ExecutionEventSink.class);

                    RabbitMqExecutionEventSink sink = ctx.getBean(RabbitMqExecutionEventSink.class);
                    assertThat(sink.dispatchConfig().virtualThreads()).isTrue();
                    assertThat(sink.config().host()).isEqualTo("10.0.0.31");
                    // 插件显式 port 覆盖宿主 spring.rabbitmq.port
                    assertThat(sink.config().port()).isEqualTo(5679);
                    assertThat(sink.config().virtualHost()).isEqualTo("/orders-vhost");
                    assertThat(sink.config().username()).isEqualTo("host-user");
                    assertThat(sink.config().password()).isEqualTo("HOST_SECRET_123");
                    assertThat(sink.config().exchange()).isEqualTo("ateng.custom.exchange");
                    assertThat(sink.config().routingKeyTemplate().pattern()).isEqualTo("job.{tenantId}.{eventType}");
                    assertThat(sink.config().persistent()).isFalse();

                    // GC 后队列水位 Gauge 保持有限值不退化为 NaN
                    System.gc();
                    Gauge queueGauge = registry.find("ateng.job.event.queue.size").tag("channel", "rabbitmq").gauge();
                    assertThat(queueGauge).isNotNull();
                    assertThat(Double.isFinite(queueGauge.value())).isTrue();
                });
    }

    @Test
    void integratesWithAtengJobAutoConfigurationAndSharesSingleStarterMicrometerMetricsBean() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_rabbitmq_spring_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        AtengJobMicrometerAutoConfiguration.class,
                        AtengJobRabbitMqEventAutoConfiguration.class,
                        AtengJobAutoConfiguration.class
                ))
                .withBean(DataSource.class, () -> ds)
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues(
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=false",
                        "ateng.job.event.rabbitmq.enabled=true",
                        "ateng.job.event.rabbitmq.host=127.0.0.1"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(EventDeliveryMetrics.class);
                    assertThat(ctx.getBeansOfType(ExecutionEventSink.class).values())
                            .anyMatch(LoggingAlertExecutionEventSink.class::isInstance)
                            .anyMatch(RabbitMqExecutionEventSink.class::isInstance);
                });
    }

    @Test
    void ignoresHostPropertiesWhenReuseDisabledAndHandlesUpperCaseAmqpsAddresses() {
        contextRunner
                .withClassLoader(new FilteredClassLoader(MeterRegistry.class))
                .withPropertyValues(
                        "ateng.job.event.rabbitmq.enabled=true",
                        "ateng.job.event.rabbitmq.reuse-host-properties=false",
                        "spring.rabbitmq.host=10.0.0.99",
                        "spring.rabbitmq.port=5699"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    RabbitMqExecutionEventSink sink = ctx.getBean(RabbitMqExecutionEventSink.class);
                    assertThat(sink.config().host()).isEqualTo("localhost");
                    assertThat(sink.config().port()).isEqualTo(5672);
                });

        // 大写 AMQPS:// addresses 正确识别为 URI 并叠加宿主/显式覆盖项且日志掩码密码
        contextRunner
                .withPropertyValues(
                        "ateng.job.event.rabbitmq.enabled=true",
                        "spring.rabbitmq.addresses=AMQPS://u1:SECRET_UPPER@mq.example.com:5671/vhost1",
                        "ateng.job.event.rabbitmq.username=override-u2"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    RabbitMqExecutionEventSink sink = ctx.getBean(RabbitMqExecutionEventSink.class);
                    assertThat(sink.config().uri()).isEqualTo("AMQPS://u1:SECRET_UPPER@mq.example.com:5671/vhost1");
                    assertThat(sink.config().maskedEndpoint()).doesNotContain("SECRET_UPPER");
                    assertThat(sink.config().toConnectionFactory().getUsername()).isEqualTo("override-u2");
                });
    }
}
