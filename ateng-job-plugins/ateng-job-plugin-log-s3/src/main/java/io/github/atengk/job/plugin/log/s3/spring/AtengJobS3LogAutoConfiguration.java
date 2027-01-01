package io.github.atengk.job.plugin.log.s3.spring;

import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.RetentionStore;
import io.github.atengk.job.plugin.log.s3.S3ArchivingRetentionStore;
import io.github.atengk.job.plugin.log.s3.S3JobLogStore;
import io.github.atengk.job.plugin.log.s3.S3LogStoreConfig;
import io.github.atengk.job.spring.AtengJobMode;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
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

import javax.sql.DataSource;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

/**
 * 接缝三 S3 / MinIO 纯 JDK 零 SDK 热缓冷归日志存储插件 Spring Boot 自动装配入口。
 *
 * <p>严格在 {@code AtengJobAutoConfiguration} 之前注册 {@link S3JobLogStore} 与 {@link S3ArchivingRetentionStore}，
 * 仅在存在 {@link DataSource}、全局 {@code ateng.job.enabled=true}、非 {@code ateng.job.mode=remote}
 * 且显式开启 {@code ateng.job.log.s3.enabled=true} 时生效；
 * 通过 {@link ObjectProvider} 懒解析 {@link ConnectionProvider}/{@link SqlDialect}/{@link Clock}，
 * 零循环依赖并自动挂载终态异步归档旁路监听与周期 Retention 宕机兜底补归。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@AutoConfiguration(
        afterName = "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        beforeName = "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration"
)
@ConditionalOnClass({JobLogStore.class, JdbcJobLogStore.class})
@ConditionalOnBean(DataSource.class)
@Conditional(AtengJobS3LogAutoConfiguration.S3LogEnabledCondition.class)
@EnableConfigurationProperties(AtengJobS3LogProperties.class)
public class AtengJobS3LogAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AtengJobS3LogAutoConfiguration.class);

    private static final String LOKI_ENABLED_PROPERTY = "ateng.job.log.loki.enabled";
    private static final String S3_ENABLED_PROPERTY = "ateng.job.log.s3.enabled";
    private static final String ES_ENABLED_PROPERTY = "ateng.job.log.es.enabled";
    private static final String CLICKHOUSE_ENABLED_PROPERTY = "ateng.job.log.clickhouse.enabled";

    /**
     * 在插件 Bean 实例化之前校验接缝三四款外置日志插件（Loki / S3 / ES / ClickHouse）互斥开关，
     * 防止嵌入式宿主或服务端因自动装配顺序发生静默覆盖。
     */
    @Bean
    public static BeanFactoryPostProcessor atengJobS3LogConflictGuard(Environment environment) {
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
    public S3JobLogStore atengJobS3JobLogStore(
            AtengJobS3LogProperties properties,
            ObjectProvider<ConnectionProvider> connectionProviderProvider,
            ObjectProvider<SqlDialect> sqlDialectProvider,
            ObjectProvider<Clock> clockProvider) {
        S3LogStoreConfig config = properties.toConfig();
        log.info("已启用 ateng-job S3/MinIO 热缓冷归日志存储插件 [endpoint={}, bucket={}, region={}, style={}, asyncArchive={}, segmentThreshold={}]",
                config.sanitizedEndpoint(), config.bucket(), config.region(), config.addressingStyle(),
                config.asyncArchiveEnabled(), config.segmentArchiveThreshold());
        return new S3JobLogStore(
                config,
                connectionProviderProvider::getObject,
                sqlDialectProvider::getIfAvailable,
                clockProvider::getIfAvailable
        );
    }

    @Bean
    @ConditionalOnBean(S3JobLogStore.class)
    @ConditionalOnMissingBean(RetentionStore.class)
    public RetentionStore atengJobS3ArchivingRetentionStore(
            S3JobLogStore s3JobLogStore,
            ObjectProvider<ConnectionProvider> connectionProviderProvider,
            ObjectProvider<SqlDialect> sqlDialectProvider) {
        return new S3ArchivingRetentionStore(s3JobLogStore, () -> {
            ConnectionProvider provider = connectionProviderProvider.getObject();
            SqlDialect dialect = sqlDialectProvider.getIfAvailable(() -> DialectDetector.detect(provider));
            return new JdbcRetentionStore(provider, dialect);
        });
    }

    @Bean(name = "atengJobS3ArchiveEventSink")
    @ConditionalOnBean(S3JobLogStore.class)
    @ConditionalOnMissingBean(name = "atengJobS3ArchiveEventSink")
    public ExecutionEventSink atengJobS3ArchiveEventSink(S3JobLogStore s3JobLogStore) {
        return s3JobLogStore.asTerminationEventSink();
    }

    static final class S3LogEnabledCondition extends SpringBootCondition implements ConfigurationCondition {

        @Override
        public ConfigurationPhase getConfigurationPhase() {
            return ConfigurationPhase.PARSE_CONFIGURATION;
        }

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            ConditionMessage.Builder message = ConditionMessage.forCondition("AtengJobS3Log");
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
            String pluginEnabled = binder.bind(S3_ENABLED_PROPERTY, String.class).orElse(null);
            if (pluginEnabled == null || !"true".equalsIgnoreCase(pluginEnabled.trim())) {
                return ConditionOutcome.noMatch(message.because(S3_ENABLED_PROPERTY + " != true"));
            }
            return ConditionOutcome.match(
                    message.because("ateng.job.mode=" + mode.configValue() + " 且 " + S3_ENABLED_PROPERTY + "=true"));
        }
    }
}
