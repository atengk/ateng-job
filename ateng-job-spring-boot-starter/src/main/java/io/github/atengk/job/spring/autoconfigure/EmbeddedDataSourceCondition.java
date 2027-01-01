package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.spring.AtengJobMode;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.condition.ConditionMessage;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.ConfigurationCondition;
import org.springframework.core.type.AnnotatedTypeMetadata;

import javax.sql.DataSource;

/**
 * 嵌入式核心数据源就绪条件（{@link ConfigurationPhase#REGISTER_BEAN} 阶段，晚于 {@code DataSourceAutoConfiguration}）。
 *
 * <p>容器存在可用 {@link DataSource} 时放行装配；缺失 {@link DataSource} 时区分模式行为：
 * {@code auto} 模式下静默退让（供零 DB 远程 Worker 接管），{@code embedded} 模式下立即快速失败并给出明确修复指引。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
final class EmbeddedDataSourceCondition extends SpringBootCondition implements ConfigurationCondition {

    @Override
    public ConfigurationPhase getConfigurationPhase() {
        return ConfigurationPhase.REGISTER_BEAN;
    }

    @Override
    public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
        ConditionMessage.Builder message = ConditionMessage.forCondition("AtengJobEmbeddedDataSource");
        Binder binder = Binder.get(context.getEnvironment());
        String rawEnabled = binder.bind(AtengJobMode.ENABLED_PROPERTY_NAME, String.class).orElse(null);
        if (!AtengJobMode.isEnabledValue(rawEnabled)) {
            return ConditionOutcome.noMatch(message.because(AtengJobMode.ENABLED_PROPERTY_NAME + "=false"));
        }

        AtengJobMode mode = AtengJobMode.parse(
                binder.bind(AtengJobMode.PROPERTY_NAME, String.class).orElse(null));
        if (!mode.allowsEmbedded()) {
            return ConditionOutcome.noMatch(message.because("ateng.job.mode=" + mode.configValue() + "，嵌入式自动装配主动退让"));
        }

        ConfigurableListableBeanFactory beanFactory = context.getBeanFactory();
        if (hasAutowireCandidateDataSource(beanFactory)) {
            return ConditionOutcome.match(message.because("检测到可用 javax.sql.DataSource Bean"));
        }

        if (mode == AtengJobMode.EMBEDDED) {
            throw new IllegalStateException(
                    "已显式配置 ateng.job.mode=embedded，但容器中未检测到可用的 javax.sql.DataSource Bean；"
                            + "请配置数据库连接（多数据源可注册名为 atengJobDataSource 的专用 Bean），"
                            + "或切换为 ateng.job.mode=remote（需引入 ateng-job-worker-spring-boot-starter）");
        }
        return ConditionOutcome.noMatch(message.because("ateng.job.mode=auto 且容器未检测到 DataSource，嵌入式自动装配主动退让"));
    }

    private static boolean hasAutowireCandidateDataSource(ConfigurableListableBeanFactory beanFactory) {
        if (beanFactory == null) {
            return false;
        }
        String[] names = BeanFactoryUtils.beanNamesForTypeIncludingAncestors(
                beanFactory, DataSource.class, true, false);
        for (String name : names) {
            if (!beanFactory.containsBeanDefinition(name)
                    || beanFactory.getBeanDefinition(name).isAutowireCandidate()) {
                return true;
            }
        }
        return false;
    }
}
