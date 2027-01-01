package io.github.atengk.job.plugin.event.webhook.spring;

import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.security.DnsResolver;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.plugin.event.webhook.WebhookEventConfig;
import io.github.atengk.job.plugin.event.webhook.WebhookExecutionEventSink;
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
 * 接缝四纯 JDK Webhook 旁路事件插件 Spring Boot 自动装配入口。
 *
 * <p>在 {@code AtengJobAutoConfiguration} 之前注册 {@link WebhookExecutionEventSink} Bean，
 * 以便核心引擎自动将其聚合进 {@code CompositeExecutionEventSink}；指标解析优先复用宿主自定义
 * 或 Starter 共享注册的 {@link EventDeliveryMetrics} Bean，脱离 Starter 使用且类路径存在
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

    static final class WebhookEventEnabledCondition extends AllNestedConditions {

        WebhookEventEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "ateng.job", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OnJobEnabled {
        }

        @ConditionalOnProperty(prefix = "ateng.job.event.webhook", name = "enabled", havingValue = "true")
        static class OnWebhookEventEnabled {
        }
    }
}
