package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.core.store.JobExecutionStore;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

/**
 * 控制台角色独立自动装配类（受 {@code ateng.job.enabled}、{@code ateng.job.mode}、
 * 嵌入式 {@link JobExecutionStore} 存在性与 {@code ateng.job.console.enabled} 控制）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@AutoConfiguration(after = AtengJobAutoConfiguration.class)
@Conditional(EmbeddedModeCondition.class)
@ConditionalOnBean(JobExecutionStore.class)
@EnableConfigurationProperties(AtengJobProperties.class)
public class AtengJobConsoleAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ateng.job.console", name = "enabled", havingValue = "true", matchIfMissing = true)
    public AtengJobConsoleRoleMarker atengJobConsoleRoleMarker(AtengJobProperties properties) {
        String basePath = properties.getConsole().getBasePath();
        String normalized = (basePath == null || basePath.isBlank()) ? "/ateng-job" : basePath.trim();
        return new AtengJobConsoleRoleMarker(normalized);
    }
}
