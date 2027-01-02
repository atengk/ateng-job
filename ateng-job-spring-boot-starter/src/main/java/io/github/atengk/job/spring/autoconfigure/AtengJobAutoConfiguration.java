package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.admin.json.AtengJobJacksonSupport;
import io.github.atengk.job.admin.schema.VictoolsJobSchemaGenerator;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.clock.DatabaseSyncedClock;
import io.github.atengk.job.core.http.HttpJobConfig;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.model.NodeIdentitySupport;
import io.github.atengk.job.core.security.DnsResolver;
import io.github.atengk.job.core.security.SsrfGuard;
import io.github.atengk.job.core.security.SsrfPolicy;
import io.github.atengk.job.core.spi.CompositeExecutionEventSink;
import io.github.atengk.job.core.spi.CompositeJobObservationListener;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.JobObservationListener;
import io.github.atengk.job.core.spi.JobSchemaGenerator;
import io.github.atengk.job.core.spi.LoggingAlertExecutionEventSink;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.TraceContextProvider;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.core.store.DefinitionRevisionStore;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.RetentionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import io.github.atengk.job.core.store.WorkflowRevisionStore;
import io.github.atengk.job.core.store.WorkflowRunStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.spring.handler.AtengJobHandlerRegistrar;
import io.github.atengk.job.spring.json.JacksonJobJsonCodec;
import io.github.atengk.job.spring.observability.W3cTraceContextSupport;
import io.github.atengk.job.spring.tx.SpringDataSourceConnectionProvider;
import io.github.atengk.job.storage.jdbc.clock.JdbcDatabaseTimeSource;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import io.github.atengk.job.storage.jdbc.repository.JdbcDefinitionRevisionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcExclusionCalendarStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowRevisionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowRunStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import io.github.atengk.job.storage.jdbc.wakeup.PostgresListenWakeupNotifier;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

/**
 * {@code ateng-job} Spring Boot 3.5 嵌入式核心自动装配类。
 *
 * <p>复用宿主 {@link DataSource} 与 Spring {@code @Transactional} 连接，默认以独立干净 Jackson 2
 * {@code ObjectMapper} 隔离宿主全局序列化定制（ADR-0002 / #165），装配 {@code victools} Draft 2020-12
 * Schema 推导器、四大插件接缝默认实现与三正交角色开关。
 * 所有 {@code Micrometer} / {@code Logback} 软依赖严格隔离在各自独立的自动配置类中。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        "org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration"
})
@Conditional({EmbeddedModeCondition.class, EmbeddedDataSourceCondition.class})
@EnableConfigurationProperties(AtengJobProperties.class)
public class AtengJobAutoConfiguration {

    /**
     * 多数据源宿主中优先绑定的专用 {@link DataSource} Bean 名称。
     */
    public static final String DEDICATED_DATA_SOURCE_BEAN_NAME = "atengJobDataSource";

    @Bean
    @ConditionalOnMissingBean
    public ConnectionProvider atengJobConnectionProvider(ListableBeanFactory beanFactory,
                                                         ObjectProvider<DataSource> dataSourceProvider) {
        return new SpringDataSourceConnectionProvider(resolveAtengJobDataSource(beanFactory, dataSourceProvider));
    }

    @Bean
    @ConditionalOnMissingBean
    public SqlDialect atengJobSqlDialect(ConnectionProvider connectionProvider,
                                         AtengJobProperties properties) {
        AtengJobProperties.Storage storage = properties.getStorage();
        return DialectDetector.resolve(
                storage.getDialect(),
                connectionProvider,
                storage.getDialectDetectTimeout(),
                storage.getDialectDetectRetryInterval()
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public SchemaMigrationConfig atengJobSchemaMigrationConfig(AtengJobProperties properties) {
        return new SchemaMigrationConfig(properties.getSchema().isAutoMigrate());
    }

    @Bean
    @ConditionalOnMissingBean
    public JdbcSchemaMigrator atengJobSchemaMigrator(ConnectionProvider connectionProvider,
                                                     SqlDialect sqlDialect,
                                                     Clock clock,
                                                     SchemaMigrationConfig migrationConfig) {
        return new JdbcSchemaMigrator(connectionProvider, sqlDialect, clock, migrationConfig);
    }

    @Bean
    @ConditionalOnMissingBean
    public JobJsonCodec atengJobJsonCodec() {
        return new JacksonJobJsonCodec(AtengJobJacksonSupport.createCleanObjectMapper());
    }

    @Bean
    @ConditionalOnMissingBean
    public JobSchemaGenerator atengJobSchemaGenerator() {
        return new VictoolsJobSchemaGenerator(AtengJobJacksonSupport.createCleanObjectMapper());
    }

    @Bean
    @ConditionalOnMissingBean
    public Clock atengJobClock(ConnectionProvider connectionProvider,
                              SqlDialect sqlDialect,
                              AtengJobProperties properties) {
        if (!properties.getClock().isDbSynced()) {
            return Clock.systemUTC();
        }
        return DatabaseSyncedClock.builder(new JdbcDatabaseTimeSource(connectionProvider, sqlDialect))
                .syncInterval(properties.getClock().getRefreshInterval())
                .maxJumpThreshold(properties.getClock().getMaxJumpThreshold())
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    public JobDefinitionStore atengJobDefinitionStore(ConnectionProvider connectionProvider,
                                                      SqlDialect sqlDialect,
                                                      JobJsonCodec jsonCodec,
                                                      Clock clock) {
        return new JdbcJobDefinitionStore(connectionProvider, sqlDialect, jsonCodec, clock);
    }

    @Bean
    @ConditionalOnMissingBean
    public JobExecutionStore atengJobExecutionStore(ConnectionProvider connectionProvider,
                                                    SqlDialect sqlDialect,
                                                    JobJsonCodec jsonCodec,
                                                    Clock clock) {
        return new JdbcJobExecutionStore(connectionProvider, sqlDialect, jsonCodec, clock);
    }

    @Bean
    @ConditionalOnMissingBean
    public JobLogStore atengJobLogStore(ConnectionProvider connectionProvider,
                                        SqlDialect sqlDialect,
                                        AtengJobProperties properties) {
        Duration tailPollInterval = properties.getLog().getTailPollInterval() != null
                ? properties.getLog().getTailPollInterval()
                : JdbcJobLogStore.DEFAULT_TAIL_POLL_INTERVAL;
        return JdbcJobLogStore.builder(connectionProvider)
                .dialect(sqlDialect)
                .maxLinesPerExecution(properties.getLog().getMaxLinesPerExecution())
                .tailPollInterval(tailPollInterval)
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    public WorkerNodeStore atengJobWorkerNodeStore(ConnectionProvider connectionProvider,
                                                   JobJsonCodec jsonCodec) {
        return new JdbcWorkerNodeStore(connectionProvider, jsonCodec);
    }

    @Bean
    @ConditionalOnMissingBean
    public RetentionStore atengJobRetentionStore(ConnectionProvider connectionProvider,
                                                 SqlDialect sqlDialect) {
        return new JdbcRetentionStore(connectionProvider, sqlDialect);
    }

    @Bean
    @ConditionalOnMissingBean
    public ExclusionCalendarStore atengJobExclusionCalendarStore(ConnectionProvider connectionProvider,
                                                                 SqlDialect sqlDialect) {
        return new JdbcExclusionCalendarStore(connectionProvider, sqlDialect);
    }

    @Bean
    @ConditionalOnMissingBean
    public DefinitionRevisionStore atengJobDefinitionRevisionStore(ConnectionProvider connectionProvider,
                                                                   SqlDialect sqlDialect) {
        return new JdbcDefinitionRevisionStore(connectionProvider, sqlDialect);
    }

    @Bean
    @ConditionalOnMissingBean
    public WorkflowDefinitionStore atengJobWorkflowDefinitionStore(ConnectionProvider connectionProvider,
                                                                   SqlDialect sqlDialect,
                                                                   JobJsonCodec jsonCodec) {
        return new JdbcWorkflowDefinitionStore(connectionProvider, sqlDialect, jsonCodec);
    }

    @Bean
    @ConditionalOnMissingBean
    public WorkflowRevisionStore atengJobWorkflowRevisionStore(ConnectionProvider connectionProvider,
                                                               SqlDialect sqlDialect) {
        return new JdbcWorkflowRevisionStore(connectionProvider, sqlDialect);
    }

    @Bean
    @ConditionalOnMissingBean
    public WorkflowRunStore atengJobWorkflowRunStore(ConnectionProvider connectionProvider,
                                                     SqlDialect sqlDialect,
                                                     JobJsonCodec jsonCodec,
                                                     Clock clock) {
        return new JdbcWorkflowRunStore(connectionProvider, sqlDialect, jsonCodec, clock);
    }

    @Bean
    @ConditionalOnMissingBean
    public ExecutionTransport atengJobExecutionTransport(ConnectionProvider connectionProvider,
                                                         SqlDialect sqlDialect,
                                                         JobLogStore logStore,
                                                         JobJsonCodec jsonCodec,
                                                         Clock clock,
                                                         AtengJobProperties properties,
                                                         Environment environment) {
        // 中心侧通过 ateng.job.server.worker-transport.max-output-bytes 放宽上限时，同步抬高本地 DirectJdbcTransport 护栏，避免误拒合法远程输出
        int effectiveMaxOutputBytes = Math.max(
                properties.getWorker().getMaxOutputBytes(),
                resolveServerTransportMaxOutputBytes(environment));
        return new DirectJdbcTransport(
                connectionProvider, sqlDialect, logStore, jsonCodec, clock, effectiveMaxOutputBytes);
    }

    private static int resolveServerTransportMaxOutputBytes(Environment environment) {
        if (environment == null) {
            return 0;
        }
        Integer configured = Binder.get(environment)
                .bind("ateng.job.server.worker-transport.max-output-bytes", Integer.class)
                .orElse(null);
        return configured != null && configured > 0 ? configured : 0;
    }

    @Bean
    @ConditionalOnMissingBean
    public ScheduleWakeupNotifier atengJobScheduleWakeupNotifier(ListableBeanFactory beanFactory,
                                                                 ObjectProvider<DataSource> dataSourceProvider,
                                                                 SqlDialect sqlDialect,
                                                                 AtengJobProperties properties) {
        if (properties.getWakeup().isPostgresListenEnabled() && "postgresql".equals(sqlDialect.name())) {
            return PostgresListenWakeupNotifier.builder(resolveAtengJobDataSource(beanFactory, dataSourceProvider))
                    .channel(properties.getWakeup().getPostgresChannel())
                    .build();
        }
        return new InMemoryScheduleWakeupNotifier();
    }

    @Bean(name = "atengJobAlertLoggingEventSink")
    @ConditionalOnMissingBean(name = "atengJobAlertLoggingEventSink")
    @ConditionalOnProperty(prefix = "ateng.job.alert", name = "log-enabled", havingValue = "true", matchIfMissing = true)
    public ExecutionEventSink atengJobAlertLoggingEventSink() {
        return new LoggingAlertExecutionEventSink();
    }

    @Bean
    @ConditionalOnMissingBean
    public SsrfPolicy atengJobSsrfPolicy(AtengJobProperties properties) {
        AtengJobProperties.Ssrf ssrf = properties.getHttpJob().getSsrf();
        return SsrfPolicy.builder()
                .allowCidrs(ssrf.getAllowCidrs())
                .allowHosts(ssrf.getAllowHosts())
                .blockCloudMetadata(ssrf.isBlockCloudMetadata())
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    public SsrfGuard atengJobSsrfGuard(SsrfPolicy ssrfPolicy,
                                       ObjectProvider<DnsResolver> dnsResolverProvider) {
        DnsResolver resolver = dnsResolverProvider.getIfAvailable(DnsResolver::systemDefault);
        return new SsrfGuard(ssrfPolicy, resolver);
    }

    @Bean
    @ConditionalOnMissingBean(HttpJobHandler.class)
    @ConditionalOnProperty(prefix = "ateng.job.http-job", name = "enabled", havingValue = "true")
    public HttpJobHandler atengJobHttpJobHandler(AtengJobProperties properties,
                                                 SsrfGuard ssrfGuard) {
        AtengJobProperties.HttpJob httpJob = properties.getHttpJob();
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

    private static DataSource resolveAtengJobDataSource(ListableBeanFactory beanFactory,
                                                        ObjectProvider<DataSource> dataSourceProvider) {
        if (beanFactory.containsBean(DEDICATED_DATA_SOURCE_BEAN_NAME)) {
            Object candidate = beanFactory.getBean(DEDICATED_DATA_SOURCE_BEAN_NAME);
            if (candidate instanceof DataSource dedicated) {
                return dedicated;
            }
            throw new IllegalStateException("名为 " + DEDICATED_DATA_SOURCE_BEAN_NAME
                    + " 的 Bean 必须实现 javax.sql.DataSource，实际类型: "
                    + (candidate == null ? "null" : candidate.getClass().getName()));
        }
        return dataSourceProvider.getObject();
    }

    @Bean
    @ConditionalOnMissingBean
    public TraceContextProvider atengJobTraceContextProvider() {
        return W3cTraceContextSupport::extractFromMdc;
    }

    /**
     * 独立于 {@code Micrometer} 的轻量 W3C {@code trace_parent} 执行线程 MDC 透传监听器，
     * 确保类路径移除 {@code micrometer-core} 或关闭指标时仍能恢复跨线程追踪上下文。
     */
    @Bean
    @ConditionalOnMissingBean(name = "atengJobTraceMdcObservationListener")
    public JobObservationListener atengJobTraceMdcObservationListener() {
        return new JobObservationListener() {
            @Override
            public ExecutionScope beforeExecute(io.github.atengk.job.core.handler.JobContext context) {
                return W3cTraceContextSupport.bindMdc(context.traceParent());
            }
        };
    }

    @Bean
    @ConditionalOnMissingBean
    public JobEngineConfig atengJobEngineConfig(AtengJobProperties properties,
                                                Environment environment,
                                                ApplicationContext applicationContext) {
        AtengJobProperties.Scheduler sched = properties.getScheduler();
        AtengJobProperties.Worker worker = properties.getWorker();
        AtengJobProperties.Retention ret = properties.getRetention();
        AtengJobProperties.Log logProps = properties.getLog();
        AtengJobProperties.Sharding sharding = properties.getSharding();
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
                .schedulerEnabled(sched.isEnabled())
                .workerEnabled(worker.isEnabled())
                .consoleEnabled(properties.getConsole().isEnabled())
                .schedulerScanInterval(sched.getScanInterval())
                .schedulerBatchSize(sched.getBatchSize())
                .leaseSweepInterval(sched.getLeaseSweepInterval())
                .leaseSweepBatchSize(sched.getLeaseSweepBatchSize())
                .workerOfflineThreshold(sched.getWorkerOfflineThreshold())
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
                .workflowMaxNodes(properties.getWorkflow().getMaxNodes())
                .virtualThreads(properties.isVirtualThreads())
                .retentionEnabled(ret.isEnabled())
                .retentionInterval(ret.getInterval())
                .executionRetention(ret.getExecutionRetention())
                .logRetention(ret.getLogRetention())
                .offlineNodeRetention(ret.getOfflineNodeRetention())
                .definitionRevisionRetentionCount(ret.getDefinitionRevisionMaxCount())
                .workflowRunRetention(ret.getWorkflowRunRetention())
                .workflowRevisionRetentionCount(ret.getWorkflowRevisionMaxCount())
                .retentionBatchSize(ret.getBatchSize())
                .retentionBatchPause(ret.getBatchPause())
                .logBatchSize(logProps.getBatchSize())
                .logFlushInterval(logProps.getFlushInterval())
                .logMaxLinesPerExecution(logProps.getMaxLinesPerExecution())
                .mirrorLogToSlf4j(logProps.isMirrorToSlf4j());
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
    public JobEngine atengJobEngine(Clock clock,
                                    JobEngineConfig config,
                                    ConnectionProvider connectionProvider,
                                    JobDefinitionStore definitionStore,
                                    JobExecutionStore executionStore,
                                    WorkerNodeStore workerNodeStore,
                                    RetentionStore retentionStore,
                                    ExclusionCalendarStore calendarStore,
                                    DefinitionRevisionStore definitionRevisionStore,
                                    WorkflowDefinitionStore workflowDefinitionStore,
                                    WorkflowRevisionStore workflowRevisionStore,
                                    WorkflowRunStore workflowRunStore,
                                    ObjectProvider<WorkflowConditionEvaluator> workflowConditionEvaluators,
                                    ExecutionTransport executionTransport,
                                    ScheduleWakeupNotifier wakeupNotifier,
                                    JobLogStore logStore,
                                    ObjectProvider<ExecutionEventSink> eventSinks,
                                    JobJsonCodec jsonCodec,
                                    JobSchemaGenerator schemaGenerator,
                                    TraceContextProvider traceContextProvider,
                                    ObjectProvider<JobObservationListener> observationListeners) {
        List<JobObservationListener> listeners = observationListeners.orderedStream().toList();
        List<ExecutionEventSink> sinks = eventSinks.orderedStream().toList();
        List<WorkflowConditionEvaluator> evaluators = workflowConditionEvaluators.orderedStream().toList();
        return JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(definitionStore)
                .executionStore(executionStore)
                .workerNodeStore(workerNodeStore)
                .retentionStore(retentionStore)
                .calendarStore(calendarStore)
                .definitionRevisionStore(definitionRevisionStore)
                .workflowDefinitionStore(workflowDefinitionStore)
                .workflowRevisionStore(workflowRevisionStore)
                .workflowRunStore(workflowRunStore)
                .workflowConditionEvaluators(evaluators)
                .executionTransport(executionTransport)
                .wakeupNotifier(wakeupNotifier)
                .transactionHookRegistry(connectionProvider)
                .logStore(logStore)
                .eventSink(CompositeExecutionEventSink.of(sinks))
                .jsonCodec(jsonCodec)
                .schemaGenerator(schemaGenerator)
                .traceContextProvider(traceContextProvider)
                .observationListener(CompositeJobObservationListener.of(listeners))
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    public JobClient atengJobClient(JobEngine jobEngine) {
        return jobEngine.client();
    }

    @Bean
    @ConditionalOnMissingBean
    public WorkflowClient atengWorkflowClient(JobEngine jobEngine) {
        return jobEngine.workflowClient();
    }

    @Bean
    @ConditionalOnMissingBean
    public AtengJobHandlerRegistrar atengJobHandlerRegistrar(ApplicationContext applicationContext,
                                                             Environment environment,
                                                             JobJsonCodec jsonCodec,
                                                             AtengJobProperties properties) {
        return new AtengJobHandlerRegistrar(applicationContext, environment, jsonCodec, properties.getWorkerGroup());
    }

    @Bean
    @ConditionalOnMissingBean
    public AtengJobLifecycle atengJobLifecycle(JdbcSchemaMigrator schemaMigrator,
                                               AtengJobHandlerRegistrar handlerRegistrar,
                                               JobEngine jobEngine,
                                               Clock clock,
                                               ScheduleWakeupNotifier wakeupNotifier,
                                               SqlDialect sqlDialect,
                                               SchemaMigrationConfig migrationConfig,
                                               AtengJobProperties properties,
                                               ListableBeanFactory beanFactory,
                                               ObjectProvider<AtengJobAuthDiagnostic> authDiagnosticProvider) {
        boolean dedicatedSeparated = isDedicatedDataSourceSeparated(beanFactory);
        AtengJobStartupDiagnosticReporter reporter = new AtengJobStartupDiagnosticReporter(
                sqlDialect, migrationConfig, properties, authDiagnosticProvider, dedicatedSeparated);
        return new AtengJobLifecycle(
                schemaMigrator, handlerRegistrar, jobEngine, clock, wakeupNotifier, reporter);
    }

    private static boolean isDedicatedDataSourceSeparated(ListableBeanFactory beanFactory) {
        if (beanFactory == null || !beanFactory.containsBean(DEDICATED_DATA_SOURCE_BEAN_NAME)) {
            return false;
        }
        String[] dataSourceBeanNames = beanFactory.getBeanNamesForType(DataSource.class, false, false);
        return dataSourceBeanNames.length > 1;
    }
}
