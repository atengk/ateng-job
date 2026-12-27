package io.github.atengk.job.spring.autoconfigure;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 控制台角色独立自动装配类（仅受 {@code ateng.job.enabled} 与 {@code ateng.job.console.enabled} 控制）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@AutoConfiguration(after = AtengJobAutoConfiguration.class)
@ConditionalOnProperty(prefix = "ateng.job", name = "enabled", havingValue = "true", matchIfMissing = true)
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
