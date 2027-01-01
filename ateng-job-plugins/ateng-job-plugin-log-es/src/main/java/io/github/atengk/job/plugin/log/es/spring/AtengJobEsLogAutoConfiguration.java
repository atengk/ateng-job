package io.github.atengk.job.plugin.log.es.spring;

import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.plugin.log.es.EsExecutionMetadataProvider;
import io.github.atengk.job.plugin.log.es.EsJobLogStore;
import io.github.atengk.job.plugin.log.es.EsLogStoreConfig;
import io.github.atengk.job.plugin.log.es.EsLogStoreMetrics;
import io.github.atengk.job.spring.AtengJobMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionMessage;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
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

import javax.net.ssl.SSLContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * 接缝三 Elasticsearch 8.x/9.x 与 OpenSearch 2.x/3.x 纯 JDK 零 SDK 日志存储插件 Spring Boot 自动装配入口。
 *
 * <p>严格在 {@code AtengJobAutoConfiguration} 之前注册 {@link EsJobLogStore}（同时实现 {@code SearchableJobLogStore}）
 * 与终态立即排空监听器 {@code atengJobEsLogFlushEventSink}；仅在全局 {@code ateng.job.enabled=true}、
 * 非 {@code ateng.job.mode=remote} 且显式开启 {@code ateng.job.log.es.enabled=true} 时生效，
 * 并在 Bean 实例化前拦截与其他外置日志插件的互斥冲突。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@AutoConfiguration(
        afterName = {
                "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
                "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration",
                "io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerAutoConfiguration"
        },
        beforeName = "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration"
)
@ConditionalOnClass(JobLogStore.class)
@Conditional(AtengJobEsLogAutoConfiguration.EsLogEnabledCondition.class)
@EnableConfigurationProperties(AtengJobEsLogProperties.class)
public class AtengJobEsLogAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AtengJobEsLogAutoConfiguration.class);
    private static final String METER_REGISTRY_CLASS = "io.micrometer.core.instrument.MeterRegistry";

    private static final String LOKI_ENABLED_PROPERTY = "ateng.job.log.loki.enabled";
    private static final String S3_ENABLED_PROPERTY = "ateng.job.log.s3.enabled";
    private static final String ES_ENABLED_PROPERTY = "ateng.job.log.es.enabled";
    private static final String CLICKHOUSE_ENABLED_PROPERTY = "ateng.job.log.clickhouse.enabled";

    /**
     * 在插件 Bean 实例化之前校验接缝三四款外置日志插件（Loki / S3 / ES / ClickHouse）互斥开关，
     * 防止因自动装配顺序发生静默覆盖。
     */
    @Bean
    public static BeanFactoryPostProcessor atengJobEsLogConflictGuard(Environment environment) {
        return beanFactory -> {
            Binder binder = Binder.get(environment);
            List<String> enabledBackends = new ArrayList<>(4);
            if (binder.bind(LOKI_ENABLED_PROPERTY, Boolean.class).orElse(false)) {
                enabledBackends.add("Grafana Loki (" + LOKI_ENABLED_PROPERTY + "=true / ATENG_JOB_LOG_LOKI_ENABLED)");
            }
            if (binder.bind(S3_ENABLED_PROPERTY, Boolean.class).orElse(false)) {
                enabledBackends.add("S3/MinIO (" + S3_ENABLED_PROPERTY + "=true / ATENG_JOB_LOG_S3_ENABLED)");
            }
            if (binder.bind(ES_ENABLED_PROPERTY, Boolean.class).orElse(false)) {
                enabledBackends.add("Elasticsearch/OpenSearch (" + ES_ENABLED_PROPERTY + "=true / ATENG_JOB_LOG_ES_ENABLED)");
            }
            if (binder.bind(CLICKHOUSE_ENABLED_PROPERTY, Boolean.class).orElse(false)) {
                enabledBackends.add("ClickHouse (" + CLICKHOUSE_ENABLED_PROPERTY + "=true / ATENG_JOB_LOG_CLICKHOUSE_ENABLED)");
            }
            if (enabledBackends.size() > 1) {
                throw new IllegalStateException(
                        "不能同时启用多个外置日志存储插件：" + String.join("、", enabledBackends)
                                + "；接缝三 JobLogStore 仅允许激活单一后端实现，请仅开启其中一项。");
            }
        };
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(JobLogStore.class)
    public EsJobLogStore atengJobEsJobLogStore(
            AtengJobEsLogProperties properties,
            Environment environment,
            ListableBeanFactory beanFactory,
            ObjectProvider<JobExecutionStore> executionStoreProvider,
            ObjectProvider<Clock> clockProvider,
            ObjectProvider<EsSslContextProvider> sslContextProvider,
            ObjectProvider<EsLogStoreMetrics> customMetricsProvider) {
        Binder binder = Binder.get(environment);
        boolean globalVirtualThreads = binder.bind("ateng.job.virtual-threads", Boolean.class).orElse(false);
        EsSslContextProvider tlsProvider = sslContextProvider.getIfAvailable();
        SSLContext customSslContext = tlsProvider != null ? tlsProvider.getSslContext() : null;
        EsLogStoreConfig config = properties.toConfig(globalVirtualThreads, customSslContext);

        EsExecutionMetadataProvider metadataProvider = EsExecutionMetadataProvider
                .fromExecutionStore(executionStoreProvider::getIfAvailable);
        EsLogStoreMetrics metrics = resolveMetrics(customMetricsProvider, binder, beanFactory);
        Clock lazyClock = new LazyDelegateClock(clockProvider);

        log.info("已启用 ateng-job Elasticsearch/OpenSearch 日志与全文检索插件 [endpoints={}, indexPrefix={}, "
                        + "rollover={}, auth={}, customTls={}, gzip={}, queueCapacity={}, bulkBatchSize={}]",
                config.sanitizedEndpointsSummary(), config.indexPrefix(), config.indexRolloverMode(),
                config.authMode(), config.sslContext() != null, config.gzipEnabled(),
                config.queueCapacity(), config.bulkBatchSize());
        return new EsJobLogStore(config, metadataProvider, metrics, lazyClock);
    }

    @Bean(name = "atengJobEsLogFlushEventSink")
    @ConditionalOnBean(EsJobLogStore.class)
    @ConditionalOnMissingBean(name = "atengJobEsLogFlushEventSink")
    public ExecutionEventSink atengJobEsLogFlushEventSink(EsJobLogStore esJobLogStore) {
        return esJobLogStore.asTerminationEventSink();
    }

    private static EsLogStoreMetrics resolveMetrics(ObjectProvider<EsLogStoreMetrics> customProvider,
                                                    Binder binder,
                                                    ListableBeanFactory beanFactory) {
        EsLogStoreMetrics custom = customProvider.getIfAvailable();
        if (custom != null) {
            return custom;
        }
        boolean metricsEnabled = binder.bind("ateng.job.metrics.enabled", Boolean.class).orElse(true);
        ClassLoader classLoader = resolveClassLoader(beanFactory);
        if (metricsEnabled && ClassUtils.isPresent(METER_REGISTRY_CLASS, classLoader)) {
            return EsMicrometerLogStoreMetrics.resolveFromBeanFactory(beanFactory);
        }
        return EsLogStoreMetrics.noop();
    }

    private static ClassLoader resolveClassLoader(ListableBeanFactory beanFactory) {
        if (beanFactory instanceof ConfigurableBeanFactory cbf && cbf.getBeanClassLoader() != null) {
            return cbf.getBeanClassLoader();
        }
        return ClassUtils.getDefaultClassLoader();
    }

    private static final class LazyDelegateClock extends Clock {

        private final ObjectProvider<Clock> clockProvider;

        private LazyDelegateClock(ObjectProvider<Clock> clockProvider) {
            this.clockProvider = clockProvider;
        }

        private Clock resolve() {
            Clock found = clockProvider.getIfAvailable();
            return found != null ? found : Clock.systemUTC();
        }

        @Override
        public ZoneId getZone() {
            return resolve().getZone();
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return resolve().withZone(zone == null ? ZoneOffset.UTC : zone);
        }

        @Override
        public Instant instant() {
            return resolve().instant();
        }
    }

    static final class EsLogEnabledCondition extends SpringBootCondition implements ConfigurationCondition {

        @Override
        public ConfigurationPhase getConfigurationPhase() {
            return ConfigurationPhase.PARSE_CONFIGURATION;
        }

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            ConditionMessage.Builder message = ConditionMessage.forCondition("AtengJobEsLog");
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
            String pluginEnabled = binder.bind(ES_ENABLED_PROPERTY, String.class).orElse(null);
            if (pluginEnabled == null || !"true".equalsIgnoreCase(pluginEnabled.trim())) {
                return ConditionOutcome.noMatch(message.because(ES_ENABLED_PROPERTY + " != true"));
            }
            return ConditionOutcome.match(
                    message.because("ateng.job.mode=" + mode.configValue() + " 且 " + ES_ENABLED_PROPERTY + "=true"));
        }
    }
}
