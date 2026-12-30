package io.github.atengk.job.plugin.expr.cel.spring;

import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.plugin.expr.cel.CelExpressionConfig;
import io.github.atengk.job.plugin.expr.cel.CelWorkflowConditionEvaluator;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AtengJobCelExpressionAutoConfiguration} 条件开关、全局总开关联动、配置属性绑定、
 * 自定义覆写退让以及与 {@link JobEngine} 双引擎装配联动测试。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class AtengJobCelExpressionAutoConfigurationTest {

    private final ApplicationContextRunner baseRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtengJobCelExpressionAutoConfiguration.class,
                    AtengJobAutoConfiguration.class))
            .withUserConfiguration(TestDataSourceConfig.class)
            .withPropertyValues(
                    "ateng.job.console.enabled=false",
                    "ateng.job.scheduler.enabled=false",
                    "ateng.job.worker.enabled=false");

    @Test
    void staysDisabledByDefaultAndRespectsGlobalToggle() {
        baseRunner.run(context -> {
            assertThat(context).doesNotHaveBean(CelWorkflowConditionEvaluator.class);
            JobEngine engine = context.getBean(JobEngine.class);
            assertThat(engine.supportsConditionExpression(ConditionExpressionType.RULE_TREE)).isTrue();
            assertThat(engine.supportsConditionExpression(ConditionExpressionType.CEL)).isFalse();
        });

        baseRunner.withPropertyValues(
                "ateng.job.enabled=false",
                "ateng.job.expr.cel.enabled=true"
        ).run(context -> {
            assertThat(context).doesNotHaveBean(CelWorkflowConditionEvaluator.class);
            assertThat(context).doesNotHaveBean(JobEngine.class);
        });
    }

    @Test
    void registersEvaluatorWithCustomQuotasAndWiresIntoJobEngine() {
        baseRunner.withPropertyValues(
                "ateng.job.expr.cel.enabled=true",
                "ateng.job.expr.cel.max-expression-length=1024",
                "ateng.job.expr.cel.max-ast-depth=24",
                "ateng.job.expr.cel.max-comprehension-nesting=1",
                "ateng.job.expr.cel.max-comprehension-iterations=300",
                "ateng.job.expr.cel.max-evaluation-steps=800",
                "ateng.job.expr.cel.max-compile-cache-size=128"
        ).run(context -> {
            assertThat(context).hasSingleBean(CelWorkflowConditionEvaluator.class);
            CelWorkflowConditionEvaluator evaluator = context.getBean(CelWorkflowConditionEvaluator.class);
            CelExpressionConfig cfg = evaluator.config();
            assertThat(cfg.maxExpressionLength()).isEqualTo(1024);
            assertThat(cfg.maxAstDepth()).isEqualTo(24);
            assertThat(cfg.maxComprehensionNesting()).isEqualTo(1);
            assertThat(cfg.maxComprehensionIterations()).isEqualTo(300);
            assertThat(cfg.maxEvaluationSteps()).isEqualTo(800);
            assertThat(cfg.maxCompileCacheSize()).isEqualTo(128);

            JobEngine engine = context.getBean(JobEngine.class);
            assertThat(engine.supportsConditionExpression(ConditionExpressionType.RULE_TREE)).isTrue();
            assertThat(engine.supportsConditionExpression(ConditionExpressionType.CEL)).isTrue();
            assertThat(engine.workflowConditionEvaluators()).contains(evaluator);
        });
    }

    @Test
    void backsOffWhenUserRegistersCustomCelEvaluator() {
        CelWorkflowConditionEvaluator custom = new CelWorkflowConditionEvaluator(
                CelExpressionConfig.builder().maxEvaluationSteps(1234).build());
        baseRunner.withBean(CelWorkflowConditionEvaluator.class, () -> custom)
                .withPropertyValues("ateng.job.expr.cel.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(CelWorkflowConditionEvaluator.class);
                    assertThat(context.getBean(CelWorkflowConditionEvaluator.class)).isSameAs(custom);
                    assertThat(context.getBean(WorkflowConditionEvaluator.class)).isSameAs(custom);
                    assertThat(context.getBean(JobEngine.class)
                            .supportsConditionExpression(ConditionExpressionType.CEL)).isTrue();
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class TestDataSourceConfig {

        @Bean
        DataSource dataSource() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:ateng_job_cel_auto_" + UUID.randomUUID().toString().replace("-", "")
                    + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            return ds;
        }
    }
}
