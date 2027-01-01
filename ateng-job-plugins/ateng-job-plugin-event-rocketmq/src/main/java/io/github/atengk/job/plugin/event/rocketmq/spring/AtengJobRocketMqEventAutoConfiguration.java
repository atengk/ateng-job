package io.github.atengk.job.plugin.event.rocketmq.spring;

import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.plugin.event.rocketmq.RocketMqEventConfig;
import io.github.atengk.job.plugin.event.rocketmq.RocketMqExecutionEventSink;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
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
 * 接缝四 Apache RocketMQ 5.x 旁路事件插件 Spring Boot 自动装配入口。
 *
 * <p>默认关闭，仅在显式配置 {@code ateng.job.event.rocketmq.enabled=true} 且全局 {@code ateng.job.enabled}
 * 未关闭时激活；在 {@code AtengJobAutoConfiguration} 之前注册 {@link RocketMqExecutionEventSink} Bean，
 * 以便核心引擎自动将其聚合进 {@code CompositeExecutionEventSink}。</p>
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
@ConditionalOnClass({ExecutionEventSink.class, Producer.class})
@Conditional(AtengJobRocketMqEventAutoConfiguration.RocketMqEventEnabledCondition.class)
@EnableConfigurationProperties(AtengJobRocketMqEventProperties.class)
public class AtengJobRocketMqEventAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AtengJobRocketMqEventAutoConfiguration.class);
    private static final String METER_REGISTRY_CLASS = "io.micrometer.core.instrument.MeterRegistry";

    public static final String SINK_BEAN_NAME = "atengJobRocketMqExecutionEventSink";

    @Bean(name = SINK_BEAN_NAME, destroyMethod = "close")
    @ConditionalOnMissingBean(RocketMqExecutionEventSink.class)
    public RocketMqExecutionEventSink atengJobRocketMqExecutionEventSink(
            AtengJobRocketMqEventProperties properties,
            Environment environment,
            ListableBeanFactory beanFactory,
            ObjectProvider<EventDeliveryMetrics> metricsProvider) {
        RocketMqEventConfig config = properties.toConfig(environment);
        EventDeliveryMetrics metrics = resolveMetrics(metricsProvider, Binder.get(environment), beanFactory);
        log.info("已启用 ateng-job RocketMQ 5.x 旁路事件插件 [endpoints={}, topic={}, namespace={}, sslEnabled={}, credentialsConfigured={}, queueCapacity={}]",
                config.endpoints(), config.topic(), config.namespace(),
                config.sslEnabled(), config.accessKey() != null, config.dispatchConfig().queueCapacity());
        return new RocketMqExecutionEventSink(config, metrics);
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
            return RocketMqMicrometerEventDeliveryMetrics.resolveFromBeanFactory(beanFactory);
        }
        return EventDeliveryMetrics.noop();
    }

    private static ClassLoader resolveClassLoader(ListableBeanFactory beanFactory) {
        if (beanFactory instanceof ConfigurableBeanFactory cbf && cbf.getBeanClassLoader() != null) {
            return cbf.getBeanClassLoader();
        }
        return ClassUtils.getDefaultClassLoader();
    }

    static final class RocketMqEventEnabledCondition extends AllNestedConditions {

        RocketMqEventEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "ateng.job", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OnJobEnabled {
        }

        @ConditionalOnProperty(prefix = "ateng.job.event.rocketmq", name = "enabled", havingValue = "true")
        static class OnRocketMqEventEnabled {
        }
    }
}
