package io.github.atengk.job.plugin.event.kafka.spring;

import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.LoggingAlertExecutionEventSink;
import io.github.atengk.job.plugin.event.kafka.KafkaExecutionEventSink;
import io.github.atengk.job.plugin.event.kafka.KafkaPartitionKeyStrategy;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerAutoConfiguration;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AtengJobKafkaEventAutoConfiguration} 自动装配、宿主 {@code spring.kafka.*} 复用、
 * Relaxed Binding、Starter 聚合与 Micrometer 软桥接单测。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AtengJobKafkaEventAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AtengJobKafkaEventAutoConfiguration.class));

    @Test
    void disabledByDefaultAndWhenGlobalJobDisabled() {
        contextRunner.run(ctx -> assertThat(ctx).doesNotHaveBean(KafkaExecutionEventSink.class));

        contextRunner
                .withPropertyValues(
                        "ateng.job.enabled=false",
                        "ateng.job.event.kafka.enabled=true",
                        "ateng.job.event.kafka.bootstrap-servers=127.0.0.1:9092"
                )
                .run(ctx -> assertThat(ctx).doesNotHaveBean(KafkaExecutionEventSink.class));
    }

    @Test
    void reusesHostSpringKafkaPropertiesWithRelaxedBindingPriorityAndKeepsGaugeAliveAfterGc(@TempDir Path tempDir) throws Exception {
        Path dummyTrustStore = tempDir.resolve("truststore.jks");
        Files.writeString(dummyTrustStore, "placeholder");
        String fileUri = dummyTrustStore.toUri().toString();

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        contextRunner
                .withBean(MeterRegistry.class, () -> registry)
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("test-env", Map.of(
                                "ATENG_JOB_VIRTUAL_THREADS", "true",
                                "SPRING_KAFKA_SECURITY_PROTOCOL", "PLAINTEXT"
                        ))))
                .withPropertyValues(
                        "ateng.job.event.kafka.enabled=true",
                        "ateng.job.event.kafka.topic=ateng.job.custom-events",
                        "ateng.job.event.kafka.partition-key-strategy=EXECUTION_ID",
                        "spring.kafka.bootstrap-servers=10.0.0.11:9092,10.0.0.12:9092",
                        "spring.kafka.properties.batch.size=32768",
                        "spring.kafka.properties.retries=3",
                        "spring.kafka.producer.ssl.trust-store-location=" + fileUri,
                        "spring.kafka.producer.properties.linger.ms=10",
                        "ateng.job.event.kafka.producer-properties.linger.ms=5"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(KafkaExecutionEventSink.class);
                    assertThat(ctx).hasSingleBean(ExecutionEventSink.class);

                    KafkaExecutionEventSink sink = ctx.getBean(KafkaExecutionEventSink.class);
                    assertThat(sink.dispatchConfig().virtualThreads()).isTrue();
                    assertThat(sink.config().bootstrapServers()).isEqualTo("10.0.0.11:9092,10.0.0.12:9092");
                    assertThat(sink.config().topic()).isEqualTo("ateng.job.custom-events");
                    assertThat(sink.config().partitionKeyStrategy()).isEqualTo(KafkaPartitionKeyStrategy.EXECUTION_ID);
                    assertThat(sink.config().producerProperties()).containsEntry("security.protocol", "PLAINTEXT");
                    assertThat(sink.config().producerProperties()).containsEntry("batch.size", "32768");
                    assertThat(sink.config().producerProperties()).containsEntry("retries", "3");
                    // file: 前缀已规范化为原生 Kafka 可识别的本地绝对路径
                    assertThat(sink.config().producerProperties().get("ssl.truststore.location"))
                            .isEqualTo(dummyTrustStore.toAbsolutePath().toString());
                    // 插件显式项覆盖宿主 spring.kafka.producer.properties 同名项
                    assertThat(sink.config().producerProperties()).containsEntry("linger.ms", "5");

                    // GC 后队列水位 Gauge 保持有限值不退化为 NaN
                    System.gc();
                    Gauge queueGauge = registry.find("ateng.job.event.queue.size").tag("channel", "kafka").gauge();
                    assertThat(queueGauge).isNotNull();
                    assertThat(Double.isFinite(queueGauge.value())).isTrue();
                });
    }

    @Test
    void integratesWithAtengJobAutoConfigurationAndSharesSingleStarterMicrometerMetricsBean() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_kafka_spring_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        AtengJobMicrometerAutoConfiguration.class,
                        AtengJobKafkaEventAutoConfiguration.class,
                        AtengJobAutoConfiguration.class
                ))
                .withBean(DataSource.class, () -> ds)
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues(
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=false",
                        "ateng.job.event.kafka.enabled=true",
                        "ateng.job.event.kafka.bootstrap-servers=127.0.0.1:9092"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(EventDeliveryMetrics.class);
                    assertThat(ctx.getBeansOfType(ExecutionEventSink.class).values())
                            .anyMatch(LoggingAlertExecutionEventSink.class::isInstance)
                            .anyMatch(KafkaExecutionEventSink.class::isInstance);
                });
    }

    @Test
    void failsWhenBootstrapServersMissingAndHostReuseDisabled() {
        contextRunner
                .withPropertyValues(
                        "ateng.job.event.kafka.enabled=true",
                        "ateng.job.event.kafka.reuse-host-properties=false",
                        "spring.kafka.bootstrap-servers=10.0.0.11:9092"
                )
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void startsCleanlyWhenMicrometerIsAbsentFromClasspath() {
        contextRunner
                .withClassLoader(new FilteredClassLoader(MeterRegistry.class))
                .withPropertyValues(
                        "ateng.job.event.kafka.enabled=true",
                        "ateng.job.event.kafka.bootstrap-servers=127.0.0.1:9092"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(KafkaExecutionEventSink.class);
                });
    }
}
