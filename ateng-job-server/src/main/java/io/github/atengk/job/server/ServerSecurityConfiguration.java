package io.github.atengk.job.server;

import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.server.token.AccessTokenModeCondition;
import io.github.atengk.job.server.token.AccessTokenStore;
import io.github.atengk.job.server.token.JdbcAccessTokenStore;
import io.github.atengk.job.server.token.ServerAccessTokenService;
import io.github.atengk.job.server.token.ServerAuthSchemaLifecycle;
import io.github.atengk.job.server.token.ServerAuthSchemaMigrationProvider;
import io.github.atengk.job.server.worker.WorkerTransportService;
import io.github.atengk.job.spring.autoconfigure.AtengJobLifecycle;
import io.github.atengk.job.spring.autoconfigure.AtengJobProperties;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Clock;
import java.util.Map;

/**
 * {@code ateng-job-server} 安全鉴权、可选托管 {@code AccessToken}、多租户、健康探针与启动安全守卫装配类。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@Configuration
@Conditional(ServerModeGuardCondition.class)
@EnableConfigurationProperties(ServerAuthProperties.class)
public class ServerSecurityConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ServerSecurityConfiguration.class);
    private static final int MIN_RECOMMENDED_TOKEN_LENGTH = 16;

    @Bean
    @Conditional(AccessTokenModeCondition.class)
    @ConditionalOnMissingBean
    public ServerAuthSchemaMigrationProvider serverAuthSchemaMigrationProvider() {
        return new ServerAuthSchemaMigrationProvider();
    }

    @Bean
    @Conditional(AccessTokenModeCondition.class)
    @ConditionalOnMissingBean
    public ServerAuthSchemaLifecycle serverAuthSchemaLifecycle(
            JdbcSchemaMigrator schemaMigrator,
            ServerAuthSchemaMigrationProvider migrationProvider) {
        return new ServerAuthSchemaLifecycle(schemaMigrator, migrationProvider);
    }

    @Bean
    @Conditional(AccessTokenModeCondition.class)
    @ConditionalOnMissingBean(AccessTokenStore.class)
    public AccessTokenStore serverAccessTokenStore(ConnectionProvider connectionProvider,
                                                   SqlDialect sqlDialect,
                                                   JobJsonCodec jsonCodec) {
        return new JdbcAccessTokenStore(connectionProvider, sqlDialect, jsonCodec);
    }

    @Bean
    @Conditional(AccessTokenModeCondition.class)
    @ConditionalOnMissingBean
    public ServerAccessTokenService serverAccessTokenService(AccessTokenStore accessTokenStore,
                                                             ServerAuthProperties properties,
                                                             ObjectProvider<Clock> clockProvider) {
        return new ServerAccessTokenService(
                accessTokenStore,
                properties,
                clockProvider.getIfAvailable(Clock::systemUTC)
        );
    }

    @Bean
    @ConditionalOnMissingBean(AtengJobAuthProvider.class)
    public ServerAuthProvider serverAuthProvider(ServerAuthProperties properties,
                                                 ObjectProvider<AccessTokenStore> accessTokenStoreProvider,
                                                 ObjectProvider<Clock> clockProvider) {
        return new ServerAuthProvider(
                properties,
                accessTokenStoreProvider.getIfAvailable(),
                clockProvider.getIfAvailable(Clock::systemUTC)
        );
    }

    @Bean
    @ConditionalOnMissingBean(TenantScopeResolver.class)
    @ConditionalOnProperty(prefix = "ateng.job.server.multi-tenant", name = "enabled", havingValue = "true")
    public TenantScopeResolver headerTenantScopeResolver(ServerAuthProperties properties) {
        return new HeaderTenantScopeResolver(
                properties.getAuth().getTrustedHeader().getTenantHeader(),
                properties.getAuth().getTrustedHeader().getAvailableTenantsHeader(),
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
    ApplicationRunner serverSecurityStartupGuard(ServerAuthProperties properties,
                                                 AtengJobProperties jobProperties,
                                                 ObjectProvider<HttpJobHandler> httpJobHandlerProvider,
                                                 Environment env) {
        return args -> {
            ServerAuthMode mode = properties.getAuth().getMode();
            if (mode == ServerAuthMode.NONE) {
                log.warn("""
                        \n================================================================================
                        [SECURITY WARNING] ateng-job-server 当前处于 NONE 免鉴权模式！
                        任何人均可读取任务、查看日志并触发/修改调度定义，严禁直接暴露至生产或公网环境！
                        生产部署请设置 ATENG_JOB_SERVER_AUTH_MODE=ACCESS_TOKEN / STATIC_TOKEN（并注入强令牌）
                        或 ATENG_JOB_SERVER_AUTH_MODE=TRUSTED_HEADER（置于可信网关之后）。
                        ================================================================================""");
            } else if (mode == ServerAuthMode.STATIC_TOKEN || mode.supportsAccessTokens()) {
                String staticToken = properties.getAuth().getStaticToken();
                if (staticToken == null || staticToken.trim().length() < MIN_RECOMMENDED_TOKEN_LENGTH) {
                    log.warn("[SECURITY WARNING] {} 令牌长度低于建议值 {} 位，请更换高熵随机令牌。",
                            mode.name(), MIN_RECOMMENDED_TOKEN_LENGTH);
                }
                if (mode == ServerAuthMode.TRUSTED_HEADER_OR_ACCESS_TOKEN) {
                    String sharedSecret = properties.getAuth().getTrustedHeader().getSharedSecret();
                    if (sharedSecret == null || sharedSecret.trim().length() < MIN_RECOMMENDED_TOKEN_LENGTH) {
                        log.warn("[SECURITY WARNING] TRUSTED_HEADER_OR_ACCESS_TOKEN 代理共享密钥长度低于建议值 {} 位，请更换高熵随机密钥。",
                                MIN_RECOMMENDED_TOKEN_LENGTH);
                    }
                }
                if (properties.getMultiTenant().isEnabled()) {
                    log.info("[AtengJob][Server] 当前同时启用了 {} 与多租户隔离："
                                    + "经令牌直连认证的请求将自动忽略入站 {} 与 {} 并默认落入 default 域，"
                                    + "仅持有 ateng-job:tenant:admin 的令牌可通过控制面租户覆盖头切换租户。",
                            mode.name(),
                            properties.getAuth().getTrustedHeader().getTenantHeader(),
                            properties.getAuth().getTrustedHeader().getAvailableTenantsHeader());
                }
            } else if (mode == ServerAuthMode.TRUSTED_HEADER) {
                String sharedSecret = properties.getAuth().getTrustedHeader().getSharedSecret();
                if (sharedSecret == null || sharedSecret.isBlank()) {
                    log.warn("[SECURITY WARNING] TRUSTED_HEADER 未配置 shared-secret，请确保仅允许可信网关访问本服务入站端口，防止伪造身份头。");
                }
            }

            HttpJobHandler httpJobHandler = httpJobHandlerProvider.getIfAvailable();
            if (httpJobHandler != null && jobProperties.getWorker().isEnabled()) {
                log.warn("[SECURITY WARNING] ateng-job-server 当前同时开启了内置 HttpJob（ateng.http）与本地 Worker 执行角色"
                                + "（ateng.job.http-job.env.allowed-prefixes={}）；由于中心进程持有数据库密码与根令牌等高敏环境变量，"
                                + "生产环境建议通过独立零密钥远程 Worker（ateng-job-worker-spring-boot-starter）承载 ateng.http "
                                + "并严格收窄环境变量白名单前缀。",
                        httpJobHandler.config().allowedEnvPrefixes());
            }

            String jdbcUrl = env.getProperty("spring.datasource.url", "");
            if (jdbcUrl.startsWith("jdbc:h2:mem:")) {
                log.warn("[SECURITY WARNING] 当前使用 H2 内存数据库 ({})，进程重启后数据将丢失；多副本与生产部署请切换为 PostgreSQL / MySQL 8+ / MariaDB / 国产信创库。",
                        jdbcUrl);
            }
        };
    }
}
