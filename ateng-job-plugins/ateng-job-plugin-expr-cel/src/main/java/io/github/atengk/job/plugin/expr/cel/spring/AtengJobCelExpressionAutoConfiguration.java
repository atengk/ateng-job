package io.github.atengk.job.plugin.expr.cel.spring;

import dev.cel.bundle.Cel;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.plugin.expr.cel.CelExpressionConfig;
import io.github.atengk.job.plugin.expr.cel.CelWorkflowConditionEvaluator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

/**
 * {@code cel-java} 沙箱高级表达式插件 Spring Boot 自动装配入口。
 *
 * <p>严格在 {@code AtengJobAutoConfiguration} 之前装配：仅当全局 {@code ateng.job.enabled=true}
 * 且显式设置 {@code ateng.job.expr.cel.enabled=true} 时注册 {@link CelWorkflowConditionEvaluator}，
 * 随后由 {@code AtengJobAutoConfiguration} 经 {@code ObjectProvider<WorkflowConditionEvaluator>}
 * 自动收集并注入 {@code JobEngine}，同时联动控制面 {@code GET /bootstrap} 暴露
 * {@code capabilities.celExpression = true}。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@AutoConfiguration(beforeName = "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration")
@ConditionalOnClass({WorkflowConditionEvaluator.class, Cel.class})
@Conditional(AtengJobCelExpressionAutoConfiguration.CelExpressionEnabledCondition.class)
@EnableConfigurationProperties(AtengJobCelExpressionProperties.class)
public class AtengJobCelExpressionAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AtengJobCelExpressionAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean(CelWorkflowConditionEvaluator.class)
    public CelWorkflowConditionEvaluator atengJobCelWorkflowConditionEvaluator(
            AtengJobCelExpressionProperties properties) {
        CelExpressionConfig config = properties.toConfig();
        log.info("已启用 ateng-job cel-java 沙箱表达式插件 [maxLength={}, maxAstDepth={}, maxCompNesting={}, "
                        + "maxCompIterations={}, maxEvalSteps={}, cacheSize={}]",
                config.maxExpressionLength(),
                config.maxAstDepth(),
                config.maxComprehensionNesting(),
                config.maxComprehensionIterations(),
                config.maxEvaluationSteps(),
                config.maxCompileCacheSize());
        return new CelWorkflowConditionEvaluator(config);
    }

    static final class CelExpressionEnabledCondition extends AllNestedConditions {

        CelExpressionEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "ateng.job", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OnJobEnabled {
        }

        @ConditionalOnProperty(prefix = "ateng.job.expr.cel", name = "enabled", havingValue = "true")
        static class OnCelExpressionEnabled {
        }
    }
}
