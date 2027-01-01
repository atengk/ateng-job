package io.github.atengk.job.worker.spring.autoconfigure;

import io.github.atengk.job.spring.AtengJobMode;
import org.springframework.boot.autoconfigure.condition.ConditionMessage;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.ConfigurationCondition;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.ClassUtils;

/**
 * 零 DB 远程 Worker Starter 通用启用与模式守卫条件（{@code PARSE_CONFIGURATION} 阶段）。
 *
 * <p>求值顺序：</p>
 * <ol>
 *   <li>先检查 {@code ateng.job.enabled}，关闭时直接短路退让并跳过 {@code ateng.job.mode} 校验；</li>
 *   <li>再解析 {@code ateng.job.mode}（支持 {@code ATENG_JOB_MODE} 环境变量宽松绑定、空白回落 {@code auto}、
 *       非法值立即快速失败）；</li>
 *   <li>当显式锁定 {@code embedded} 时，若类路径缺失 {@code ateng-job-spring-boot-starter} 则立即快速失败，
 *       否则让远程 Worker 侧全部自动配置类整体退让。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2027-01-01
 */
final class WorkerModeCondition extends SpringBootCondition implements ConfigurationCondition {

    static final String EMBEDDED_AUTO_CONFIGURATION_CLASS =
            "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration";

    @Override
    public ConfigurationPhase getConfigurationPhase() {
        return ConfigurationPhase.PARSE_CONFIGURATION;
    }

    @Override
    public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
        ConditionMessage.Builder message = ConditionMessage.forCondition("AtengJobWorkerMode");
        Binder binder = Binder.get(context.getEnvironment());
        String rawEnabled = binder.bind(AtengJobMode.ENABLED_PROPERTY_NAME, String.class).orElse(null);
        if (!AtengJobMode.isEnabledValue(rawEnabled)) {
            return ConditionOutcome.noMatch(message.because(AtengJobMode.ENABLED_PROPERTY_NAME + "=false"));
        }

        AtengJobMode mode = AtengJobMode.parse(
                binder.bind(AtengJobMode.PROPERTY_NAME, String.class).orElse(null));
        if (mode == AtengJobMode.EMBEDDED) {
            ClassLoader classLoader = context.getClassLoader() != null
                    ? context.getClassLoader()
                    : ClassUtils.getDefaultClassLoader();
            if (!ClassUtils.isPresent(EMBEDDED_AUTO_CONFIGURATION_CLASS, classLoader)) {
                throw new IllegalStateException(
                        "已显式配置 ateng.job.mode=embedded，但类路径未引入嵌入式 Starter（ateng-job-spring-boot-starter）；"
                                + "请引入该依赖，或切换为 ateng.job.mode=remote / auto");
            }
            return ConditionOutcome.noMatch(message.because("ateng.job.mode=embedded，远程 Worker 自动装配整体退让"));
        }
        return ConditionOutcome.match(message.because("ateng.job.mode=" + mode.configValue()));
    }
}
