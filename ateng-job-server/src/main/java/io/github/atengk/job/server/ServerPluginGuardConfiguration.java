package io.github.atengk.job.server;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * {@code ateng-job-server} 内置插件组合启动期冲突守卫。
 *
 * <p>在插件 Bean 实例化之前校验互斥接缝配置（如接缝三 {@code JobLogStore} 的 Loki 与 S3/MinIO 不可同时开启），
 * 防止因自动装配加载顺序造成静默覆盖与运维预期偏差。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@Configuration(proxyBeanMethods = false)
public class ServerPluginGuardConfiguration {

    @Bean
    public static BeanFactoryPostProcessor atengJobServerPluginConflictGuard(Environment environment) {
        return beanFactory -> {
            Binder binder = Binder.get(environment);
            boolean lokiEnabled = binder.bind("ateng.job.log.loki.enabled", Boolean.class).orElse(false);
            boolean s3Enabled = binder.bind("ateng.job.log.s3.enabled", Boolean.class).orElse(false);
            if (lokiEnabled && s3Enabled) {
                throw new IllegalStateException(
                        "不能同时启用 Grafana Loki（ateng.job.log.loki.enabled=true）与 S3/MinIO（ateng.job.log.s3.enabled=true）"
                                + "日志存储插件；接缝三 JobLogStore 仅允许激活单一后端实现，请在 ATENG_JOB_LOG_LOKI_ENABLED 与 "
                                + "ATENG_JOB_LOG_S3_ENABLED 中二选一。");
            }
        };
    }
}
