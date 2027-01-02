package io.github.atengk.job.worker.spring.autoconfigure;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.http.HttpJobConfig;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.NodeIdentitySupport;
import io.github.atengk.job.core.security.DnsResolver;
import io.github.atengk.job.core.security.SsrfGuard;
import io.github.atengk.job.core.security.SsrfPolicy;
import io.github.atengk.job.core.spi.CompositeJobObservationListener;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobSchemaGenerator;
import io.github.atengk.job.core.spi.JobObservationListener;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.TraceContextProvider;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.transport.http.HttpJobClient;
import io.github.atengk.job.transport.http.HttpPullTransport;
import io.github.atengk.job.transport.http.HttpPullTransportConfig;
import io.github.atengk.job.transport.http.HttpWorkflowClient;
import io.github.atengk.job.transport.http.WorkerAuthConfig;
import io.github.atengk.job.transport.http.WorkerHttpClient;
import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;
import io.github.atengk.job.worker.spring.handler.WorkerJobHandlerRegistrar;
import io.github.atengk.job.worker.spring.json.WorkerJacksonJobJsonCodec;
import io.github.atengk.job.worker.spring.observability.WorkerW3cTraceContextSupport;
import io.github.atengk.job.worker.spring.schema.WorkerVictoolsJobSchemaGenerator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code ateng-job-worker-spring-boot-starter} 零数据库连接跨库执行端自动装配类。
 *
 * <p>核心职责：</p>
 * <ol>
 *   <li>当同 JVM 已启用嵌入式/服务端数据库存储（存在 {@link JobExecutionStore} Bean）时自动整体退让，
 *       避免与嵌入式 {@code ateng-job-spring-boot-starter} 或 {@code ateng-job-server} 产生 Bean 冲突；</li>
 *   <li>默认基于纯 JDK 17 {@code HttpClient} 装配 {@link HttpPullTransport} 以及共享连接池/熔断器的
 *       {@link HttpJobClient}（{@link JobClient}）与 {@link HttpWorkflowClient}（{@link WorkflowClient}）；
 *       若业务宿主自定义了 {@link ExecutionTransport} Bean，仍保留零 DB {@link JobEngine}、{@code @AtengJob}
 *       扫描与 {@code SmartLifecycle} 完整装配；</li>
 *   <li>当 {@code ateng.job.worker.enabled=true}（默认）时装配零 DB 纯远程 Worker 模式 {@link JobEngine}；
 *       当 {@code ateng.job.worker.enabled=false} 时自动切换为轻量纯远程客户端模式（仅暴露 {@link JobClient}
 *       与 {@link WorkflowClient}）。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration",
        "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration"
})
@Conditional(WorkerModeCondition.class)
@ConditionalOnMissingBean(JobExecutionStore.class)
@EnableConfigurationProperties(AtengJobWorkerProperties.class)
public class AtengJobWorkerAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public JobJsonCodec atengJobWorkerJsonCodec() {
        return new WorkerJacksonJobJsonCodec(WorkerJacksonJobJsonCodec.createCleanObjectMapper());
    }

    @Bean
    @ConditionalOnMissingBean
    public JobSchemaGenerator atengJobWorkerSchemaGenerator() {
        return new WorkerVictoolsJobSchemaGenerator(WorkerJacksonJobJsonCodec.createCleanObjectMapper());
    }

    @Bean
    @ConditionalOnMissingBean
    public TraceContextProvider atengJobWorkerTraceContextProvider() {
        return WorkerW3cTraceContextSupport::extractFromMdc;
    }

    @Bean(name = "atengJobWorkerTraceMdcObservationListener")
    @ConditionalOnMissingBean(name = "atengJobWorkerTraceMdcObservationListener")
    public JobObservationListener atengJobWorkerTraceMdcObservationListener() {
        return new JobObservationListener() {
            @Override
            public ExecutionScope beforeExecute(io.github.atengk.job.core.handler.JobContext context) {
                return WorkerW3cTraceContextSupport.bindMdc(context.traceParent());
            }
        };
    }

    @Bean
    @ConditionalOnMissingBean
    public Clock atengJobWorkerClock() {
        return Clock.systemUTC();
    }

    @Bean
    @ConditionalOnMissingBean
    public ScheduleWakeupNotifier atengJobWorkerScheduleWakeupNotifier() {
        return new InMemoryScheduleWakeupNotifier();
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ateng.job.worker", name = "enabled", havingValue = "true", matchIfMissing = true)
    public SsrfPolicy atengJobWorkerSsrfPolicy(AtengJobWorkerProperties properties) {
        AtengJobWorkerProperties.Ssrf ssrf = properties.getHttpJob().getSsrf();
        return SsrfPolicy.builder()
                .allowCidrs(ssrf.getAllowCidrs())
                .allowHosts(ssrf.getAllowHosts())
                .blockCloudMetadata(ssrf.isBlockCloudMetadata())
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ateng.job.worker", name = "enabled", havingValue = "true", matchIfMissing = true)
    public SsrfGuard atengJobWorkerSsrfGuard(SsrfPolicy ssrfPolicy,
                                             ObjectProvider<DnsResolver> dnsResolverProvider) {
        DnsResolver resolver = dnsResolverProvider.getIfAvailable(DnsResolver::systemDefault);
        return new SsrfGuard(ssrfPolicy, resolver);
    }

    @Bean
    @ConditionalOnBean(SsrfGuard.class)
    @ConditionalOnMissingBean(HttpJobHandler.class)
    @Conditional(WorkerHttpJobEnabledCondition.class)
    public HttpJobHandler atengJobWorkerHttpJobHandler(AtengJobWorkerProperties properties,
                                                       SsrfGuard ssrfGuard) {
        AtengJobWorkerProperties.HttpJob httpJob = properties.getHttpJob();
        HttpJobConfig config = HttpJobConfig.builder()
                .workerGroup(httpJob.getWorkerGroup())
                .ssrfGuard(ssrfGuard)
                .defaultConnectTimeout(httpJob.getConnectTimeout())
                .maxConnectTimeout(httpJob.getMaxConnectTimeout())
                .defaultReadTimeout(httpJob.getReadTimeout())
                .maxReadTimeout(httpJob.getMaxReadTimeout())
                .maxRedirects(httpJob.getMaxRedirects())
                .maxResponseBodyBytes(httpJob.getMaxResponseBodyBytes())
                .logBodyPreviewChars(httpJob.getLogBodyPreviewChars())
                .allowedEnvPrefixes(httpJob.getEnv().getAllowedPrefixes())
                .build();
        return new HttpJobHandler(config);
    }

    /**
     * 默认跨库 HTTP 传输与远程 {@link HttpJobClient}/{@link HttpWorkflowClient} 装配区块；
     * 仅在容器尚未提供自定义 {@link ExecutionTransport} 时激活并强制校验 {@code ateng.job.remote.server-urls}。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(ExecutionTransport.class)
    static class DefaultHttpTransportConfiguration {

        @Bean
        @ConditionalOnMissingBean
        public HttpPullTransportConfig atengJobWorkerTransportConfig(AtengJobWorkerProperties properties,
                                                                     JobJsonCodec jsonCodec,
                                                                     Clock clock) {
            validateNodeAndGroup(properties);
            AtengJobWorkerProperties.Remote remote = properties.getRemote();
            String joinedUrls = resolveServerUrls(remote.getServerUrls());
            validateLongPollWait(remote.getLongPollWait());
            WorkerAuthConfig authConfig = buildAuthConfig(remote.getAuth());

            HttpPullTransportConfig config = HttpPullTransportConfig.builder(joinedUrls)
                    .defaultWorkerGroup(properties.getWorkerGroup())
                    .authConfig(authConfig)
                    .connectTimeout(remote.getConnectTimeout())
                    .requestTimeout(remote.getRequestTimeout())
                    .maxRetries(remote.getMaxRetries())
                    .retryInitialBackoff(remote.getRetryInitialBackoff())
                    .retryMaxBackoff(remote.getRetryMaxBackoff())
                    .circuitBreakerFailureThreshold(remote.getCircuitBreakerFailureThreshold())
                    .circuitBreakerOpenDuration(remote.getCircuitBreakerOpenDuration())
                    .gzipLogsEnabled(remote.isGzipLogsEnabled())
                    .gzipMinBytes(remote.getGzipMinBytes())
                    .authClock(clock)
                    .jsonCodec(jsonCodec)
                    .build();

            // 启动期 fail-fast 核验默认工作组具备可用 HMAC 密钥，防止运行期首次请求才抛 IllegalStateException
            if (authConfig.mode() == WorkerAuthMode.HMAC_SHA256) {
                String defaultAuthGroup = authConfig.resolveAuthWorkerGroup(config.defaultWorkerGroup());
                authConfig.resolveHmacSecret(defaultAuthGroup);
            }
            return config;
        }

        @Bean
        @ConditionalOnMissingBean
        public WorkerHttpClient atengJobWorkerHttpClient(HttpPullTransportConfig transportConfig) {
            return new WorkerHttpClient(transportConfig);
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(ExecutionTransport.class)
        public HttpPullTransport atengJobWorkerHttpPullTransport(HttpPullTransportConfig transportConfig,
                                                                 WorkerHttpClient workerHttpClient) {
            return new HttpPullTransport(transportConfig, workerHttpClient);
        }

        @Bean
        @ConditionalOnMissingBean(JobClient.class)
        public HttpJobClient atengJobWorkerHttpJobClient(HttpPullTransportConfig transportConfig,
                                                         WorkerHttpClient workerHttpClient,
                                                         TraceContextProvider traceContextProvider) {
            return new HttpJobClient(transportConfig, workerHttpClient, traceContextProvider);
        }

        @Bean
        @ConditionalOnMissingBean(WorkflowClient.class)
        public HttpWorkflowClient atengJobWorkerHttpWorkflowClient(HttpPullTransportConfig transportConfig,
                                                                   WorkerHttpClient workerHttpClient) {
            return new HttpWorkflowClient(transportConfig, workerHttpClient);
        }
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ateng.job.worker", name = "enabled", havingValue = "true", matchIfMissing = true)
    public JobEngineConfig atengJobWorkerEngineConfig(AtengJobWorkerProperties properties,
                                                      Environment environment,
                                                      ApplicationContext applicationContext) {
        validateNodeAndGroup(properties);
        AtengJobWorkerProperties.Worker worker = properties.getWorker();
        AtengJobWorkerProperties.Log logProps = properties.getLog();
        AtengJobWorkerProperties.Sharding sharding = properties.getSharding();
        Duration longPollWait = validateLongPollWait(properties.getRemote().getLongPollWait());
        boolean webApp = isWebApplicationContext(applicationContext);
        Integer fixedWebPort = NodeIdentitySupport.resolveFixedWebPort(environment.getProperty("server.port"), webApp);
        String resolvedNodeId = NodeIdentitySupport.resolveDefaultNodeId(
                properties.getNodeId(), properties.getWorkerGroup(), null, fixedWebPort);
        String appName = environment.getProperty("spring.application.name");
        String appVersion = environment.getProperty("info.app.version");
        boolean virtualThreadsActive = properties.isVirtualThreads() && Runtime.version().feature() >= 21;
        String runtimeMetadata = NodeIdentitySupport.buildRuntimeMetadataJson(
                appName, appVersion, null, fixedWebPort, virtualThreadsActive);

        JobEngineConfig.Builder builder = JobEngineConfig.builder()
                .nodeId(resolvedNodeId)
                .workerGroup(properties.getWorkerGroup())
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .maxConcurrency(worker.getMaxConcurrency())
                .claimBatchSize(worker.getClaimBatchSize())
                .leaseDuration(worker.getLeaseDuration())
                .heartbeatInterval(worker.getHeartbeatInterval())
                .timeoutGracePeriod(worker.getTimeoutGracePeriod())
                .pollMinBackoff(worker.getPollMinBackoff())
                .pollMaxBackoff(worker.getPollMaxBackoff())
                .shutdownTimeout(worker.getShutdownTimeout())
                .removeNodeOnGracefulShutdown(worker.isRemoveNodeOnGracefulShutdown())
                .runtimeMetadata(runtimeMetadata)
                .maxOutputBytes(worker.getMaxOutputBytes())
                .shardingMaxShards(sharding.getMaxShards())
                .shardingMaxShardPayloadBytes(sharding.getMaxShardPayloadBytes())
                .shardingDispatchBatchSize(sharding.getDispatchBatchSize())
                .shardingReducePageSize(sharding.getReducePageSize())
                .virtualThreads(properties.isVirtualThreads())
                .logBatchSize(logProps.getBatchSize())
                .logFlushInterval(logProps.getFlushInterval())
                .logMaxLinesPerExecution(logProps.getMaxLinesPerExecution())
                .mirrorLogToSlf4j(logProps.isMirrorToSlf4j())
                .claimLongPollWait(longPollWait)
                .failFastOnStartupRegister(properties.getRemote().isFailFastOnStartupRegister());
        if (!worker.getFatalExceptions().isEmpty()) {
            builder.fatalExceptions(worker.getFatalExceptions());
        }
        return builder.build();
    }

    private static boolean isWebApplicationContext(ApplicationContext applicationContext) {
        if (applicationContext == null) {
            return false;
        }
        if (applicationContext instanceof org.springframework.boot.web.context.WebServerApplicationContext) {
            return true;
        }
        ClassLoader cl = applicationContext.getClassLoader();
        if (org.springframework.util.ClassUtils.isPresent(
                "org.springframework.web.context.WebApplicationContext", cl)) {
            try {
                Class<?> webCtx = org.springframework.util.ClassUtils.forName(
                        "org.springframework.web.context.WebApplicationContext", cl);
                return webCtx.isInstance(applicationContext);
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ateng.job.worker", name = "enabled", havingValue = "true", matchIfMissing = true)
    public JobEngine atengJobWorkerEngine(Clock clock,
                                          JobEngineConfig engineConfig,
                                          ExecutionTransport executionTransport,
                                          ScheduleWakeupNotifier wakeupNotifier,
                                          ObjectProvider<JobClient> jobClientProvider,
                                          ObjectProvider<WorkflowClient> workflowClientProvider,
                                          JobJsonCodec jsonCodec,
                                          JobSchemaGenerator schemaGenerator,
                                          TraceContextProvider traceContextProvider,
                                          ObjectProvider<JobObservationListener> observationListeners) {
        List<JobObservationListener> listeners = observationListeners.orderedStream().toList();
        JobEngine.Builder builder = JobEngine.builder()
                .clock(clock)
                .config(engineConfig)
                .executionTransport(executionTransport)
                .wakeupNotifier(wakeupNotifier)
                .jsonCodec(jsonCodec)
                .schemaGenerator(schemaGenerator)
                .traceContextProvider(traceContextProvider)
                .observationListener(CompositeJobObservationListener.of(listeners));
        JobClient client = jobClientProvider.getIfAvailable();
        if (client != null) {
            builder.jobClient(client);
        }
        WorkflowClient workflowClient = workflowClientProvider.getIfAvailable();
        if (workflowClient != null) {
            builder.workflowClient(workflowClient);
        }
        return builder.build();
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ateng.job.worker", name = "enabled", havingValue = "true", matchIfMissing = true)
    public WorkerJobHandlerRegistrar atengJobWorkerHandlerRegistrar(ApplicationContext applicationContext,
                                                                    Environment environment,
                                                                    JobJsonCodec jsonCodec,
                                                                    AtengJobWorkerProperties properties) {
        validateNodeAndGroup(properties);
        return new WorkerJobHandlerRegistrar(
                applicationContext, environment, jsonCodec, properties.getWorkerGroup());
    }

    @Bean
    @ConditionalOnMissingBean
    public AtengJobWorkerLifecycle atengJobWorkerLifecycle(
            ObjectProvider<WorkerJobHandlerRegistrar> registrarProvider,
            ObjectProvider<JobEngine> jobEngineProvider,
            ExecutionTransport executionTransport,
            ScheduleWakeupNotifier wakeupNotifier,
            ObjectProvider<HttpPullTransportConfig> transportConfigProvider,
            AtengJobWorkerProperties properties) {
        AtengJobWorkerStartupDiagnosticReporter reporter =
                new AtengJobWorkerStartupDiagnosticReporter(transportConfigProvider.getIfAvailable(), properties);
        return new AtengJobWorkerLifecycle(
                registrarProvider.getIfAvailable(),
                jobEngineProvider.getIfAvailable(),
                executionTransport,
                wakeupNotifier,
                reporter
        );
    }

    static void validateNodeAndGroup(AtengJobWorkerProperties properties) {
        HttpPullTransportConfig.rejectControlChars(properties.getNodeId(), "ateng.job.node-id");
        NodeIdentitySupport.validateExplicitNodeId(properties.getNodeId());
        HttpPullTransportConfig.rejectControlChars(properties.getWorkerGroup(), "ateng.job.worker-group");
        String workerGroup = properties.getWorkerGroup();
        if (workerGroup != null && workerGroup.trim().length() > JobInputValidator.MAX_WORKER_GROUP_LENGTH) {
            throw new IllegalArgumentException(
                    "ateng.job.worker-group 长度不能超过 " + JobInputValidator.MAX_WORKER_GROUP_LENGTH
                            + " 个字符（当前 " + workerGroup.trim().length() + "）");
        }
    }

    static String resolveServerUrls(List<String> rawEntries) {
        if (rawEntries == null || rawEntries.isEmpty()) {
            throw new IllegalStateException(
                    "启用 ateng-job-worker-spring-boot-starter 时必须配置 ateng.job.remote.server-urls"
                            + "（环境变量 ATENG_JOB_REMOTE_SERVER_URLS，例如 http://hub1:8080,http://hub2:8080）");
        }
        List<String> parts = new ArrayList<>();
        for (String entry : rawEntries) {
            if (entry == null) {
                continue;
            }
            HttpPullTransportConfig.rejectControlChars(entry, "ateng.job.remote.server-urls");
            String trimmed = entry.trim();
            if (!trimmed.isEmpty()) {
                parts.add(trimmed);
            }
        }
        if (parts.isEmpty()) {
            throw new IllegalStateException(
                    "启用 ateng-job-worker-spring-boot-starter 时必须配置非空的 ateng.job.remote.server-urls");
        }
        return String.join(",", parts);
    }

    static Duration validateLongPollWait(Duration longPollWait) {
        Duration effective = longPollWait == null ? AtengJobWorkerProperties.DEFAULT_LONG_POLL_WAIT : longPollWait;
        if (effective.isNegative() || effective.compareTo(AtengJobWorkerProperties.MAX_LONG_POLL_WAIT) > 0) {
            throw new IllegalArgumentException(
                    "ateng.job.remote.long-poll-wait 必须在 [0s, 30s] 范围内（ADR-0010 长轮询护栏），实际值: " + effective);
        }
        return effective;
    }

    static WorkerAuthConfig buildAuthConfig(AtengJobWorkerProperties.Auth auth) {
        if (auth == null || auth.getMode() == null || auth.getMode() == WorkerAuthMode.NONE) {
            return WorkerAuthConfig.none();
        }
        if (auth.getMode() == WorkerAuthMode.STATIC_TOKEN) {
            String rawToken = auth.getStaticToken();
            HttpPullTransportConfig.rejectControlChars(rawToken, "ateng.job.remote.auth.static-token");
            String token = trimToNull(rawToken);
            if (token == null) {
                throw new IllegalStateException(
                        "ateng.job.remote.auth.mode=STATIC_TOKEN 时必须配置非空 ateng.job.remote.auth.static-token"
                                + "（环境变量 ATENG_JOB_REMOTE_AUTH_STATIC_TOKEN）");
            }
            return WorkerAuthConfig.staticToken(token);
        }
        AtengJobWorkerProperties.Hmac hmac = auth.getHmac();
        HttpPullTransportConfig.rejectControlChars(hmac.getSecret(), "ateng.job.remote.auth.hmac.secret");
        HttpPullTransportConfig.rejectControlChars(hmac.getGlobalSecret(), "ateng.job.remote.auth.hmac.global-secret");
        HttpPullTransportConfig.rejectControlChars(
                hmac.getFixedWorkerGroup(), "ateng.job.remote.auth.hmac.fixed-worker-group");

        String secret = trimToNull(hmac.getSecret());
        String globalSecret = trimToNull(hmac.getGlobalSecret());
        if (secret != null && globalSecret != null && !secret.equals(globalSecret)) {
            throw new IllegalArgumentException(
                    "ateng.job.remote.auth.hmac.secret 与 global-secret 不能同时配置为不同值");
        }
        String effectiveGlobal = secret != null ? secret : globalSecret;

        Map<String, String> cleanedGroups = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : hmac.getGroupSecrets().entrySet()) {
            HttpPullTransportConfig.rejectControlChars(
                    entry.getKey(), "ateng.job.remote.auth.hmac.group-secrets.key");
            HttpPullTransportConfig.rejectControlChars(
                    entry.getValue(), "ateng.job.remote.auth.hmac.group-secrets.value");
            String groupKey = trimToNull(entry.getKey());
            String groupVal = trimToNull(entry.getValue());
            if (groupKey == null || groupVal == null) {
                throw new IllegalStateException(
                        "ateng.job.remote.auth.hmac.group-secrets 中的工作组名与密钥均不可为空白");
            }
            cleanedGroups.put(groupKey, groupVal);
        }

        String fixedGroup = trimToNull(hmac.getFixedWorkerGroup());
        if (fixedGroup != null) {
            String fixedSecret = cleanedGroups.getOrDefault(fixedGroup, effectiveGlobal);
            if (fixedSecret == null) {
                throw new IllegalStateException(
                        "ateng.job.remote.auth.hmac.fixed-worker-group=[" + fixedGroup
                                + "] 未找到对应密钥，请配置 secret、global-secret 或 group-secrets[" + fixedGroup + "]");
            }
            return WorkerAuthConfig.hmacSha256ForGroup(fixedGroup, fixedSecret);
        }

        if (effectiveGlobal == null && cleanedGroups.isEmpty()) {
            throw new IllegalStateException(
                    "ateng.job.remote.auth.mode=HMAC_SHA256 时必须至少配置 secret、global-secret 或 group-secrets");
        }
        return WorkerAuthConfig.hmacSha256(effectiveGlobal, cleanedGroups);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 组合条件：仅在启用远程 Worker 且显式开启 {@code ateng.job.http-job.enabled=true} 时激活内置
     * {@link HttpJobHandler}，避免叠写 {@code @ConditionalOnProperty} 合成 Spring Boot 3.4+ 专属容器注解（ADR-0002）。
     *
     * <p>因标注于 {@code @Bean} 方法上，Spring 仅在 {@link ConfigurationPhase#REGISTER_BEAN} 阶段求值，
     * 故必须声明为 {@code REGISTER_BEAN}（而非 {@code PARSE_CONFIGURATION}）。</p>
     */
    static final class WorkerHttpJobEnabledCondition extends AllNestedConditions {

        WorkerHttpJobEnabledCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "ateng.job.worker", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OnWorkerEnabled {
        }

        @ConditionalOnProperty(prefix = "ateng.job.http-job", name = "enabled", havingValue = "true")
        static class OnHttpJobEnabled {
        }
    }
}
