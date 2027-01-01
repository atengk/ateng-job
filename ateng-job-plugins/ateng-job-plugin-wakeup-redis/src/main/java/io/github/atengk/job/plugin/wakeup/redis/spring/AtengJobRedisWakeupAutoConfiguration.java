package io.github.atengk.job.plugin.wakeup.redis.spring;

import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.plugin.wakeup.redis.RedisScheduleWakeupNotifier;
import io.github.atengk.job.plugin.wakeup.redis.RedisWakeupConfig;
import io.github.atengk.job.spring.AtengJobMode;
import io.lettuce.core.RedisClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ConfigurationCondition;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Optional;

/**
 * 接缝二 Redis 无状态 Pub/Sub 唤醒插件 Spring Boot 自动装配入口。
 *
 * <p>严格按 {@code RedisAutoConfiguration -> AtengJobRedisWakeupAutoConfiguration -> AtengJobAutoConfiguration}
 * 顺序装配：仅当全局 {@code ateng.job.enabled=true}、非 {@code ateng.job.mode=remote} 且显式设置
 * {@code ateng.job.wakeup.redis.enabled=true} 时生效，
 * 在默认 {@code InMemoryScheduleWakeupNotifier} / {@code PostgresListenWakeupNotifier} 之前注册
 * {@link RedisScheduleWakeupNotifier}，并在宿主存在 {@code LettuceConnectionFactory} 时支持自动复用连接配置。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@AutoConfiguration(
        afterName = "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
        beforeName = {
                "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration",
                "io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration"
        }
)
@ConditionalOnClass({ScheduleWakeupNotifier.class, RedisClient.class})
@Conditional(AtengJobRedisWakeupAutoConfiguration.RedisWakeupEnabledCondition.class)
@EnableConfigurationProperties(AtengJobRedisWakeupProperties.class)
public class AtengJobRedisWakeupAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AtengJobRedisWakeupAutoConfiguration.class);

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(ScheduleWakeupNotifier.class)
    public RedisScheduleWakeupNotifier atengJobRedisScheduleWakeupNotifier(
            AtengJobRedisWakeupProperties properties,
            ObjectProvider<RedisWakeupHostConnectionResolver> hostResolverProvider) {
        RedisWakeupHostConnectionResolver resolver = hostResolverProvider.getIfAvailable();
        Optional<RedisWakeupHostConnectionResolver.ResolvedHostConnection> resolved = resolver == null
                ? Optional.empty()
                : resolver.resolve(properties);

        RedisScheduleWakeupNotifier notifier;
        if (resolved.isPresent()) {
            RedisWakeupHostConnectionResolver.ResolvedHostConnection host = resolved.get();
            log.info("已启用 ateng-job Redis 无状态唤醒插件（复用宿主 LettuceConnectionFactory 配置: {}, sharedClientResources={}）",
                    host.config().sanitizedEndpointSummary(), host.sharedClientResources() != null);
            notifier = new RedisScheduleWakeupNotifier(host.config(), host.sharedClientResources());
        } else {
            RedisWakeupConfig config = properties.toIndependentConfig();
            log.info("已启用 ateng-job Redis 无状态唤醒插件（使用独立连接配置: {}）",
                    config.sanitizedEndpointSummary());
            notifier = new RedisScheduleWakeupNotifier(config);
        }
        notifier.start();
        return notifier;
    }

    /**
     * 仅在类路径存在 Spring Data Redis {@code LettuceConnectionFactory} 时激活的宿主连接复用桥接配置。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory")
    static class SpringDataRedisHostReuseConfiguration {

        @Bean
        @ConditionalOnMissingBean(RedisWakeupHostConnectionResolver.class)
        RedisWakeupHostConnectionResolver springDataRedisHostConnectionResolver(
                ObjectProvider<org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory> factoryProvider) {
            return new SpringDataRedisHostConnectionResolver(factoryProvider);
        }
    }

    static final class RedisWakeupEnabledCondition extends SpringBootCondition implements ConfigurationCondition {

        private static final String PLUGIN_ENABLED_PROPERTY = "ateng.job.wakeup.redis.enabled";

        @Override
        public ConfigurationPhase getConfigurationPhase() {
            return ConfigurationPhase.PARSE_CONFIGURATION;
        }

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            ConditionMessage.Builder message = ConditionMessage.forCondition("AtengJobRedisWakeup");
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
