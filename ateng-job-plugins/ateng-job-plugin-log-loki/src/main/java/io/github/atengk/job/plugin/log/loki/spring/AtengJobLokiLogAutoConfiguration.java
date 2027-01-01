package io.github.atengk.job.plugin.log.loki.spring;

import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.plugin.log.loki.LokiExecutionMetadataProvider;
import io.github.atengk.job.plugin.log.loki.LokiJobLogStore;
import io.github.atengk.job.plugin.log.loki.LokiLogStoreConfig;
import io.github.atengk.job.spring.AtengJobMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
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

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * 接缝三 Grafana Loki 3.0+ 纯 JDK 零 SDK 日志存储插件 Spring Boot 自动装配入口。
 *
 * <p>严格在 {@code AtengJobAutoConfiguration} 之前注册 {@link LokiJobLogStore}，
 * 仅在全局 {@code ateng.job.enabled=true}、非 {@code ateng.job.mode=remote} 且显式开启
 * {@code ateng.job.log.loki.enabled=true} 时生效；
 * 通过懒加载 {@link ObjectProvider}{@code <JobExecutionStore>} 零循环依赖地获取低基数工作组标签与执行终态探测能力。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@AutoConfiguration(beforeName = "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration")
@ConditionalOnClass(JobLogStore.class)
@Conditional(AtengJobLokiLogAutoConfiguration.LokiLogEnabledCondition.class)
@EnableConfigurationProperties(AtengJobLokiLogProperties.class)
public class AtengJobLokiLogAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AtengJobLokiLogAutoConfiguration.class);

    private static final String LOKI_ENABLED_PROPERTY = "ateng.job.log.loki.enabled";
    private static final String S3_ENABLED_PROPERTY = "ateng.job.log.s3.enabled";
    private static final String ES_ENABLED_PROPERTY = "ateng.job.log.es.enabled";
    private static final String CLICKHOUSE_ENABLED_PROPERTY = "ateng.job.log.clickhouse.enabled";

    /**
     * 在插件 Bean 实例化之前校验接缝三四款外置日志插件（Loki / S3 / ES / ClickHouse）互斥开关，
     * 防止嵌入式宿主或服务端因自动装配顺序发生静默覆盖。
     */
    @Bean
    public static BeanFactoryPostProcessor atengJobLokiLogConflictGuard(Environment environment) {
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
    public LokiJobLogStore atengJobLokiJobLogStore(
            AtengJobLokiLogProperties properties,
            ObjectProvider<JobExecutionStore> executionStoreProvider,
            ObjectProvider<Clock> clockProvider) {
        LokiLogStoreConfig config = properties.toConfig();
        LokiExecutionMetadataProvider metadataProvider = LokiExecutionMetadataProvider
                .fromExecutionStore(executionStoreProvider::getIfAvailable);
        Clock lazyClock = new LazyDelegateClock(clockProvider);
        log.info("已启用 ateng-job Grafana Loki 3.0+ 日志存储插件 [endpoint={}, gzip={}, wsTail={}, auth={}]",
                config.sanitizedEndpoint(), config.gzipEnabled(), config.websocketTailEnabled(), config.authMode());
        return new LokiJobLogStore(config, metadataProvider, lazyClock);
    }

    /**
     * 懒委托集群 {@link Clock}（复用 {@code DatabaseSyncedClock} 避免节点时钟偏移影响查询与回溯窗，且不引入循环依赖）。
     */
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

    static final class LokiLogEnabledCondition extends SpringBootCondition implements ConfigurationCondition {

        @Override
        public ConfigurationPhase getConfigurationPhase() {
            return ConfigurationPhase.PARSE_CONFIGURATION;
        }

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            ConditionMessage.Builder message = ConditionMessage.forCondition("AtengJobLokiLog");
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
            String pluginEnabled = binder.bind(LOKI_ENABLED_PROPERTY, String.class).orElse(null);
            if (pluginEnabled == null || !"true".equalsIgnoreCase(pluginEnabled.trim())) {
                return ConditionOutcome.noMatch(message.because(LOKI_ENABLED_PROPERTY + " != true"));
            }
            return ConditionOutcome.match(
                    message.because("ateng.job.mode=" + mode.configValue() + " 且 " + LOKI_ENABLED_PROPERTY + "=true"));
        }
    }
}
