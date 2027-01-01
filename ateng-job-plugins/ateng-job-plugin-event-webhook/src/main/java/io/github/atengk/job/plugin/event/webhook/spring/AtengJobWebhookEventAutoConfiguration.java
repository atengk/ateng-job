package io.github.atengk.job.plugin.event.webhook.spring;

import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.security.DnsResolver;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.plugin.event.webhook.WebhookEventConfig;
import io.github.atengk.job.plugin.event.webhook.WebhookExecutionEventSink;
import io.github.atengk.job.spring.AtengJobMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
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
 * 接缝四纯 JDK Webhook 旁路事件插件 Spring Boot 自动装配入口。
 *
 * <p>仅在全局 {@code ateng.job.enabled=true}、非 {@code ateng.job.mode=remote} 且显式开启
 * {@code ateng.job.event.webhook.enabled=true} 时激活；在 {@code AtengJobAutoConfiguration} 之前注册
 * {@link WebhookExecutionEventSink} Bean，以便核心引擎自动将其聚合进 {@code CompositeExecutionEventSink}；
 * 指标解析优先复用宿主自定义或 Starter 共享注册的 {@link EventDeliveryMetrics} Bean，脱离 Starter 使用且类路径存在
 * {@code MeterRegistry} 时按需软桥接，完全移除 {@code micrometer-core} 亦零报错优雅降级。</p>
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
@ConditionalOnClass(ExecutionEventSink.class)
@Conditional(AtengJobWebhookEventAutoConfiguration.WebhookEventEnabledCondition.class)
@EnableConfigurationProperties(AtengJobWebhookEventProperties.class)
public class AtengJobWebhookEventAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AtengJobWebhookEventAutoConfiguration.class);
    private static final String METER_REGISTRY_CLASS = "io.micrometer.core.instrument.MeterRegistry";

    public static final String SINK_BEAN_NAME = "atengJobWebhookExecutionEventSink";

    @Bean(name = SINK_BEAN_NAME, destroyMethod = "close")
    @ConditionalOnMissingBean(WebhookExecutionEventSink.class)
    public WebhookExecutionEventSink atengJobWebhookExecutionEventSink(
            AtengJobWebhookEventProperties properties,
            Environment environment,
            ListableBeanFactory beanFactory,
            ObjectProvider<DnsResolver> dnsResolverProvider,
            ObjectProvider<EventDeliveryMetrics> metricsProvider) {
        Binder binder = Binder.get(environment);
        boolean globalVirtualThreads = binder.bind("ateng.job.virtual-threads", Boolean.class).orElse(false);
        WebhookEventConfig config = properties.toConfig(
                globalVirtualThreads,
                dnsResolverProvider.getIfAvailable(DnsResolver::systemDefault)
        );
        EventDeliveryMetrics metrics = resolveMetrics(metricsProvider, binder, beanFactory);
        log.info("已启用 ateng-job Webhook 旁路事件插件 [url={}, method={}, signed={}, queueCapacity={}, events={}]",
                config.sanitizedUrl(), config.method(), config.hasSigningSecret(),
                config.dispatchConfig().queueCapacity(), config.dispatchConfig().includedEvents().size());
        return new WebhookExecutionEventSink(config, metrics);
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
            return WebhookMicrometerEventDeliveryMetrics.resolveFromBeanFactory(beanFactory);
        }
        return EventDeliveryMetrics.noop();
    }

    private static ClassLoader resolveClassLoader(ListableBeanFactory beanFactory) {
        if (beanFactory instanceof ConfigurableBeanFactory cbf && cbf.getBeanClassLoader() != null) {
            return cbf.getBeanClassLoader();
        }
        return ClassUtils.getDefaultClassLoader();
    }

    static final class WebhookEventEnabledCondition extends SpringBootCondition implements ConfigurationCondition {

        private static final String PLUGIN_ENABLED_PROPERTY = "ateng.job.event.webhook.enabled";

        @Override
        public ConfigurationPhase getConfigurationPhase() {
            return ConfigurationPhase.PARSE_CONFIGURATION;
        }

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            ConditionMessage.Builder message = ConditionMessage.forCondition("AtengJobWebhookEvent");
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
