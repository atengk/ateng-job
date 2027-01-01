package io.github.atengk.job.spring.autoconfigure;

import ch.qos.logback.classic.LoggerContext;
import io.github.atengk.job.spring.logging.AtengJobLogbackMdcBridge;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

import javax.sql.DataSource;

/**
 * 可选 Logback MDC 日志桥接自动装配类（默认关闭零开销，仅显式配置
 * {@code ateng.job.log.mdc-bridge-enabled=true} 且存在 Logback 时激活）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@AutoConfiguration(
        afterName = "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        before = AtengJobAutoConfiguration.class
)
@ConditionalOnClass(LoggerContext.class)
@Conditional(EmbeddedModeCondition.class)
@ConditionalOnBean(DataSource.class)
public class AtengJobLogbackMdcAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ateng.job.log", name = "mdc-bridge-enabled", havingValue = "true")
    public AtengJobLogbackMdcBridge atengJobLogbackMdcBridge() {
        return new AtengJobLogbackMdcBridge();
    }
}
