package io.github.atengk.job.server;

import io.github.atengk.job.spring.AtengJobMode;
import org.springframework.boot.autoconfigure.condition.ConditionMessage;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.ConfigurationCondition;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 独立调度中心 {@code ateng-job-server} 运行模式防误配守卫条件（{@code PARSE_CONFIGURATION} 阶段）。
 *
 * <p>{@code ateng-job-server} 作为数据库驱动的独立调度与控制台发行壳，仅支持 {@code auto} 或 {@code embedded}；
 * 若运维误配 {@code ateng.job.mode=remote}（或非法取值），在任何控制面 Bean 实例化之前立即快速失败，
 * 避免因嵌入式自动装配退让引发模糊的 {@code NoSuchBeanDefinitionException}。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
final class ServerModeGuardCondition extends SpringBootCondition implements ConfigurationCondition {

    @Override
    public ConfigurationPhase getConfigurationPhase() {
        return ConfigurationPhase.PARSE_CONFIGURATION;
    }

    @Override
    public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
        ConditionMessage.Builder message = ConditionMessage.forCondition("AtengJobServerModeGuard");
        Binder binder = Binder.get(context.getEnvironment());
        String rawEnabled = binder.bind(AtengJobMode.ENABLED_PROPERTY_NAME, String.class).orElse(null);
        if (!AtengJobMode.isEnabledValue(rawEnabled)) {
            return ConditionOutcome.match(message.because(AtengJobMode.ENABLED_PROPERTY_NAME + "=false，跳过模式守卫"));
        }

        AtengJobMode mode = AtengJobMode.parse(
                binder.bind(AtengJobMode.PROPERTY_NAME, String.class).orElse(null));
        if (mode == AtengJobMode.REMOTE) {
            throw new IllegalStateException(
                    "独立调度中心 ateng-job-server 仅支持嵌入式/数据库调度中心模式（auto 或 embedded），"
                            + "严禁配置 ateng.job.mode=remote；如需接入远程执行器，请在服务端开启 "
                            + "ateng.job.server.worker-transport.enabled=true 并在业务微服务侧引入 "
                            + "ateng-job-worker-spring-boot-starter");
        }
        return ConditionOutcome.match(message.because("ateng.job.mode=" + mode.configValue()));
    }
}
