package io.github.atengk.job.plugin.event.rabbitmq.spring;

import com.rabbitmq.client.ConnectionFactory;
import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.plugin.event.rabbitmq.RabbitMqEventConfig;
import io.github.atengk.job.plugin.event.rabbitmq.RabbitMqExecutionEventSink;
import io.github.atengk.job.spring.AtengJobMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionMessage;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.ConfigurationCondition;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.ClassUtils;

/**
 * 接缝四 RabbitMQ 旁路事件插件 Spring Boot 自动装配入口。
 *
 * <p>默认关闭，仅在显式配置 {@code ateng.job.event.rabbitmq.enabled=true}、全局 {@code ateng.job.enabled}
 * 未关闭且非 {@code ateng.job.mode=remote} 时激活；在 {@code AtengJobAutoConfiguration} 之前注册
 * {@link RabbitMqExecutionEventSink} Bean，以便核心引擎自动将其聚合进 {@code CompositeExecutionEventSink}。</p>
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
@ConditionalOnClass({ExecutionEventSink.class, ConnectionFactory.class})
@Conditional(AtengJobRabbitMqEventAutoConfiguration.RabbitMqEventEnabledCondition.class)
@EnableConfigurationProperties(AtengJobRabbitMqEventProperties.class)
public class AtengJobRabbitMqEventAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AtengJobRabbitMqEventAutoConfiguration.class);
    private static final String METER_REGISTRY_CLASS = "io.micrometer.core.instrument.MeterRegistry";

    public static final String SINK_BEAN_NAME = "atengJobRabbitMqExecutionEventSink";

    @Bean(name = SINK_BEAN_NAME, destroyMethod = "close")
    @ConditionalOnMissingBean(RabbitMqExecutionEventSink.class)
    public RabbitMqExecutionEventSink atengJobRabbitMqExecutionEventSink(
            AtengJobRabbitMqEventProperties properties,
            Environment environment,
            ListableBeanFactory beanFactory,
            ObjectProvider<EventDeliveryMetrics> metricsProvider) {
        RabbitMqEventConfig config = properties.toConfig(environment);
        EventDeliveryMetrics metrics = resolveMetrics(metricsProvider, Binder.get(environment), beanFactory);
        log.info("已启用 ateng-job RabbitMQ 旁路事件插件 [endpoint={}, exchange={}, exchangeType={}, routingKeyTemplate={}, persistent={}, queueCapacity={}]",
                config.maskedEndpoint(), config.exchange(), config.exchangeType(),
                config.routingKeyTemplate().pattern(), config.persistent(), config.dispatchConfig().queueCapacity());
        return new RabbitMqExecutionEventSink(config, metrics);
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
            return RabbitMqMicrometerEventDeliveryMetrics.resolveFromBeanFactory(beanFactory);
        }
        return EventDeliveryMetrics.noop();
    }

    private static ClassLoader resolveClassLoader(ListableBeanFactory beanFactory) {
        if (beanFactory instanceof ConfigurableBeanFactory cbf && cbf.getBeanClassLoader() != null) {
            return cbf.getBeanClassLoader();
        }
        return ClassUtils.getDefaultClassLoader();
    }

    static final class RabbitMqEventEnabledCondition extends SpringBootCondition implements ConfigurationCondition {

        private static final String PLUGIN_ENABLED_PROPERTY = "ateng.job.event.rabbitmq.enabled";

        @Override
        public ConfigurationPhase getConfigurationPhase() {
            return ConfigurationPhase.PARSE_CONFIGURATION;
        }

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            ConditionMessage.Builder message = ConditionMessage.forCondition("AtengJobRabbitMqEvent");
            Binder binder = Binder.get(context.getEnvironment());
            String rawEnabled = binder.bind(AtengJobMode.ENABLED_PROPERTY_NAME, String.class).orElse(null);
            if (!AtengJobMode.isEnabledValue(rawEnabled)) {
                return ConditionOutcome.noMatch(message.because(AtengJobMode.ENABLED_PROPERTY_NAME + "=false"));
            }
            AtengJobMode mode = AtengJobMode.parse(
                    binder.bind(AtengJobMode.PROPERTY_NAME, String.class).orElse(null));
            if (!mode.allowsEmbedded()) {
                return ConditionOutcome.noMatch(message.because("ateng.job.mode=" + mode.configValue() + "，插件自动退让"));
            }
            String pluginEnabled = binder.bind(PLUGIN_ENABLED_PROPERTY, String.class).orElse(null);
            if (pluginEnabled == null || !"true".equalsIgnoreCase(pluginEnabled.trim())) {
                return ConditionOutcome.noMatch(message.because(PLUGIN_ENABLED_PROPERTY + " != true"));
            }
            return ConditionOutcome.match(
                    message.because("ateng.job.mode=" + mode.configValue() + " 且 " + PLUGIN_ENABLED_PROPERTY + "=true"));
        }
    }
}
