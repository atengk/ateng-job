package io.github.atengk.job.plugin.event.kafka.spring;

import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.plugin.event.kafka.KafkaEventConfig;
import io.github.atengk.job.plugin.event.kafka.KafkaExecutionEventSink;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;

/**
 * 接缝四 Apache Kafka 旁路事件插件 Spring Boot 自动装配入口。
 *
 * <p>在 {@code AtengJobAutoConfiguration} 之前注册 {@link KafkaExecutionEventSink} Bean，
 * 以便核心引擎自动将其聚合进 {@code CompositeExecutionEventSink}；默认按需复用宿主
 * {@code spring.kafka.*} 集群与安全属性，指标解析优先复用宿主自定义或 Starter 共享注册的
 * {@link EventDeliveryMetrics} Bean，完全移除 {@code micrometer-core} 亦零报错优雅降级。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@AutoConfiguration(
        afterName = {
                "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
                "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration",
                "io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerAutoConfiguration"
        },
        beforeName = "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration"
)
@ConditionalOnClass({ExecutionEventSink.class, KafkaProducer.class})
@Conditional(AtengJobKafkaEventAutoConfiguration.KafkaEventEnabledCondition.class)
@EnableConfigurationProperties(AtengJobKafkaEventProperties.class)
public class AtengJobKafkaEventAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AtengJobKafkaEventAutoConfiguration.class);
    private static final String METER_REGISTRY_CLASS = "io.micrometer.core.instrument.MeterRegistry";

    public static final String SINK_BEAN_NAME = "atengJobKafkaExecutionEventSink";

    @Bean(name = SINK_BEAN_NAME, destroyMethod = "close")
    @ConditionalOnMissingBean(KafkaExecutionEventSink.class)
    public KafkaExecutionEventSink atengJobKafkaExecutionEventSink(
            AtengJobKafkaEventProperties properties,
            Environment environment,
            ListableBeanFactory beanFactory,
            ObjectProvider<EventDeliveryMetrics> metricsProvider) {
        KafkaEventConfig config = properties.toConfig(environment);
        EventDeliveryMetrics metrics = resolveMetrics(metricsProvider, Binder.get(environment), beanFactory);
        log.info("已启用 ateng-job Kafka 旁路事件插件 [bootstrapServers={}, topic={}, keyStrategy={}, acks={}, queueCapacity={}]",
                config.bootstrapServers(), config.topic(), config.partitionKeyStrategy(),
                config.acks(), config.dispatchConfig().queueCapacity());
        return new KafkaExecutionEventSink(config, metrics);
    }

    private static EventDeliveryMetrics resolveMetrics(ObjectProvider<EventDeliveryMetrics> metricsProvider,
                                                       Binder binder,
                                                       ListableBeanFactory beanFactory) {
        EventDeliveryMetrics existing = metricsProvider.getIfAvailable();
        if (existing != null) {
            return existing;
        }
        boolean metricsEnabled = binder.bind("ateng.job.metrics.enabled", Boolean.class).orElse(true);
        ClassLoader classLoader = resolveClassLoader(beanFactory);
        if (metricsEnabled && ClassUtils.isPresent(METER_REGISTRY_CLASS, classLoader)) {
            return KafkaMicrometerEventDeliveryMetrics.resolveFromBeanFactory(beanFactory);
        }
        return EventDeliveryMetrics.noop();
    }

    private static ClassLoader resolveClassLoader(ListableBeanFactory beanFactory) {
        if (beanFactory instanceof ConfigurableBeanFactory cbf && cbf.getBeanClassLoader() != null) {
            return cbf.getBeanClassLoader();
        }
        return ClassUtils.getDefaultClassLoader();
    }

    static final class KafkaEventEnabledCondition extends AllNestedConditions {

        KafkaEventEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "ateng.job", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OnJobEnabled {
        }

        @ConditionalOnProperty(prefix = "ateng.job.event.kafka", name = "enabled", havingValue = "true")
        static class OnKafkaEventEnabled {
        }
    }
}
