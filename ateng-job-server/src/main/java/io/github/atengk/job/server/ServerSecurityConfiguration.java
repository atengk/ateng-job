package io.github.atengk.job.server;

import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.server.worker.WorkerTransportService;
import io.github.atengk.job.spring.autoconfigure.AtengJobLifecycle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.Map;

/**
 * {@code ateng-job-server} 安全鉴权、可选多租户、健康探针与启动安全守卫装配类。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@Configuration
@EnableConfigurationProperties(ServerAuthProperties.class)
public class ServerSecurityConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ServerSecurityConfiguration.class);
    private static final int MIN_RECOMMENDED_TOKEN_LENGTH = 16;

    @Bean
    @ConditionalOnMissingBean(AtengJobAuthProvider.class)
    public ServerAuthProvider serverAuthProvider(ServerAuthProperties properties) {
        return new ServerAuthProvider(properties);
    }

    @Bean
    @ConditionalOnMissingBean(TenantScopeResolver.class)
    @ConditionalOnProperty(prefix = "ateng.job.server.multi-tenant", name = "enabled", havingValue = "true")
    public TenantScopeResolver headerTenantScopeResolver(ServerAuthProperties properties) {
        return new HeaderTenantScopeResolver(
                properties.getAuth().getTrustedHeader().getTenantHeader(),
                properties.getMultiTenant().getAvailableTenants()
        );
    }

    @Bean
    @ConditionalOnMissingBean(name = "atengJobEngineHealthIndicator")
    public AtengJobEngineHealthIndicator atengJobEngineHealthIndicator(
            AtengJobLifecycle lifecycle,
            JobEngine jobEngine,
            AtengJobAuthProvider authProvider,
            ListableBeanFactory beanFactory,
            ObjectProvider<ScheduleWakeupNotifier> wakeupNotifierProvider,
            ObjectProvider<JobLogStore> logStoreProvider,
            ObjectProvider<HttpJobHandler> httpJobHandlerProvider,
            ObjectProvider<WorkerTransportService> workerTransportServiceProvider) {
        Map<String, Object> plugins = ServerPluginSummaryResolver.resolve(
                beanFactory,
                wakeupNotifierProvider,
                logStoreProvider,
                httpJobHandlerProvider,
                workerTransportServiceProvider
        );
        return new AtengJobEngineHealthIndicator(lifecycle, jobEngine, authProvider.mode(), plugins);
    }

    @Bean
    ApplicationRunner serverSecurityStartupGuard(ServerAuthProperties properties, Environment env) {
        return args -> {
            ServerAuthMode mode = properties.getAuth().getMode();
            if (mode == ServerAuthMode.NONE) {
                log.warn("""
                        \n================================================================================
                        [SECURITY WARNING] ateng-job-server 当前处于 NONE 免鉴权模式！
                        任何人均可读取任务、查看日志并触发/修改调度定义，严禁直接暴露至生产或公网环境！
                        生产部署请设置 ATENG_JOB_SERVER_AUTH_MODE=STATIC_TOKEN（并注入强令牌）
                        或 ATENG_JOB_SERVER_AUTH_MODE=TRUSTED_HEADER（置于可信网关之后）。
                        ================================================================================""");
            } else if (mode == ServerAuthMode.STATIC_TOKEN) {
                String staticToken = properties.getAuth().getStaticToken();
                if (staticToken == null || staticToken.trim().length() < MIN_RECOMMENDED_TOKEN_LENGTH) {
                    log.warn("[SECURITY WARNING] STATIC_TOKEN 长度低于建议值 {} 位，请更换高熵随机令牌。",
                            MIN_RECOMMENDED_TOKEN_LENGTH);
                }
            } else if (mode == ServerAuthMode.TRUSTED_HEADER) {
                String sharedSecret = properties.getAuth().getTrustedHeader().getSharedSecret();
                if (sharedSecret == null || sharedSecret.isBlank()) {
                    log.warn("[SECURITY WARNING] TRUSTED_HEADER 未配置 shared-secret，请确保仅允许可信网关访问本服务入站端口，防止伪造身份头。");
                }
            }

            String jdbcUrl = env.getProperty("spring.datasource.url", "");
            if (jdbcUrl.startsWith("jdbc:h2:mem:")) {
                log.warn("[SECURITY WARNING] 当前使用 H2 内存数据库 ({})，进程重启后数据将丢失；多副本与生产部署请切换为 PostgreSQL / MySQL 8+ / MariaDB / 国产信创库。",
                        jdbcUrl);
            }
        };
    }
}
