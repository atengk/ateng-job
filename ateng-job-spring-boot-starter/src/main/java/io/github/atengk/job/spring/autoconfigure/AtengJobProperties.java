package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.core.http.HttpJobConfig;
import io.github.atengk.job.core.http.HttpSecretProtector;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.ShardingDefaults;
import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.model.WorkflowDefaults;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.spring.AtengJobMode;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code ateng-job} Spring Boot 3.5 强类型配置属性（前缀 {@code ateng.job}）。
 *
 * <p>三正交角色开关（{@code scheduler.enabled} / {@code worker.enabled} / {@code console.enabled}）
 * 默认全部开启且互不隐式耦合，支撑嵌入式 P2P 集群、纯执行节点与纯控制台观测节点组合。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@ConfigurationProperties(prefix = "ateng.job")
public class AtengJobProperties {

    /**
     * 总开关：设为 {@code false} 时彻底关闭 {@code ateng-job} 自动装配。
     */
    private boolean enabled = true;

    /**
     * 自动装配运行模式：{@code auto}（默认，有 {@code DataSource} 时装配嵌入式，否则由远程 Worker 接管）、
     * {@code embedded}（显式锁定嵌入式模式，强制远程 Worker 退让）或 {@code remote}（显式锁定远程执行器模式，
     * 即使容器存在 {@code DataSource} 也强制嵌入式 Starter 与官方服务端扩展插件整体退让）。
     */
    private AtengJobMode mode = AtengJobMode.AUTO;

    /**
     * 当前节点唯一标识；留空时在固定端口 Web 应用下派生 {@code <workerGroup>@<host>:<port>}，
     * 非 Web 或随机端口下回落 {@code <workerGroup>@<host>-<8位短随机>}。
     */
    private String nodeId;

    /**
     * 当前节点默认归属的工作组名称。
     */
    private String workerGroup = WorkerGroup.DEFAULT_NAME;

    /**
     * 是否在 JDK 21+ 环境下启用虚拟线程执行器。
     */
    private boolean virtualThreads = Boolean.getBoolean("ateng.job.virtual-threads");

    private final Storage storage = new Storage();
    private final Schema schema = new Schema();
    private final Scheduler scheduler = new Scheduler();
    private final Worker worker = new Worker();
    private final Console console = new Console();
    private final ClockConfig clock = new ClockConfig();
    private final Wakeup wakeup = new Wakeup();
    private final Retention retention = new Retention();
    private final Log log = new Log();
    private final Alert alert = new Alert();
    private final Metrics metrics = new Metrics();
    private final HttpJob httpJob = new HttpJob();
    private final Sharding sharding = new Sharding();
    private final Workflow workflow = new Workflow();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public AtengJobMode getMode() {
        return mode;
    }

    public void setMode(AtengJobMode mode) {
        this.mode = mode == null ? AtengJobMode.AUTO : mode;
    }

    public String getNodeId() {
        return nodeId;
    }

    public void setNodeId(String nodeId) {
        this.nodeId = nodeId;
    }

    public String getWorkerGroup() {
        return workerGroup;
    }

    public void setWorkerGroup(String workerGroup) {
        this.workerGroup = workerGroup;
    }

    public boolean isVirtualThreads() {
        return virtualThreads;
    }

    public void setVirtualThreads(boolean virtualThreads) {
        this.virtualThreads = virtualThreads;
    }

    public Storage getStorage() {
        return storage;
    }

    public Schema getSchema() {
        return schema;
    }

    public Scheduler getScheduler() {
        return scheduler;
    }

    public Worker getWorker() {
        return worker;
    }

    public Console getConsole() {
        return console;
    }

    public ClockConfig getClock() {
        return clock;
    }

    public Wakeup getWakeup() {
        return wakeup;
    }

    public Retention getRetention() {
        return retention;
    }

    public Log getLog() {
        return log;
    }

    public Alert getAlert() {
        return alert;
    }

    public Metrics getMetrics() {
        return metrics;
    }

    public HttpJob getHttpJob() {
        return httpJob;
    }

    public Sharding getSharding() {
        return sharding;
    }

    public Workflow getWorkflow() {
        return workflow;
    }

    /**
     * 关系数据库存储与方言扩展配置。
     */
    public static class Storage {

        /**
         * 目标数据库方言：{@code auto} 表示按 JDBC 元数据与 {@code SqlDialectProvider} SPI 自动识别；
         * 也可显式指定 8 套内置名、{@code ansi} 通用方言或外部自定义方言名。
         */
        private String dialect = "auto";

        /**
         * 自动探测方言时等待数据库就绪的最长退避重试时长（默认 {@code 0s}，立即快速失败；
         * 容器化部署可在独立服务端按需设为 {@code 30s} 以平滑度过冷重启时序窗口）。
         */
        private Duration dialectDetectTimeout = Duration.ZERO;

        /**
         * 自动探测方言退避重试初始等待间隔（默认 {@code 500ms}，逐次翻倍并封顶 3s）。
         */
        private Duration dialectDetectRetryInterval = Duration.ofMillis(500);

        public String getDialect() {
            return dialect;
        }

        public void setDialect(String dialect) {
            this.dialect = (dialect == null || dialect.isBlank()) ? "auto" : dialect.trim();
        }

        public Duration getDialectDetectTimeout() {
            return dialectDetectTimeout;
        }

        public void setDialectDetectTimeout(Duration dialectDetectTimeout) {
            this.dialectDetectTimeout = dialectDetectTimeout == null ? Duration.ZERO : dialectDetectTimeout;
        }

        public Duration getDialectDetectRetryInterval() {
            return dialectDetectRetryInterval;
        }

        public void setDialectDetectRetryInterval(Duration dialectDetectRetryInterval) {
            this.dialectDetectRetryInterval = dialectDetectRetryInterval == null
                    ? Duration.ofMillis(500) : dialectDetectRetryInterval;
        }
    }

    /**
     * 数据库表结构迁移配置。
     */
    public static class Schema {

        /**
         * 启动期是否自动执行幂等建表迁移；关闭时（{@code false}）请配合 {@code scripts/export-ddl.sh} 预先建表。
         */
        private boolean autoMigrate = SchemaMigrationConfig.fromSystemProperties().autoMigrate();

        public boolean isAutoMigrate() {
            return autoMigrate;
        }

        public void setAutoMigrate(boolean autoMigrate) {
            this.autoMigrate = autoMigrate;
        }
    }

    /**
     * 周期调度扫描与巡检角色配置。
     */
    public static class Scheduler {

        private boolean enabled = true;
        private Duration scanInterval = Duration.ofMillis(500);
        private int batchSize = 100;
        private Duration leaseSweepInterval = Duration.ofSeconds(15);
        private int leaseSweepBatchSize = 100;
        private Duration workerOfflineThreshold = Duration.ofSeconds(45);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getScanInterval() {
            return scanInterval;
        }

        public void setScanInterval(Duration scanInterval) {
            this.scanInterval = scanInterval;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public Duration getLeaseSweepInterval() {
            return leaseSweepInterval;
        }

        public void setLeaseSweepInterval(Duration leaseSweepInterval) {
            this.leaseSweepInterval = leaseSweepInterval;
        }

        public int getLeaseSweepBatchSize() {
            return leaseSweepBatchSize;
        }

        public void setLeaseSweepBatchSize(int leaseSweepBatchSize) {
            this.leaseSweepBatchSize = leaseSweepBatchSize;
        }

        public Duration getWorkerOfflineThreshold() {
            return workerOfflineThreshold;
        }

        public void setWorkerOfflineThreshold(Duration workerOfflineThreshold) {
            this.workerOfflineThreshold = workerOfflineThreshold;
        }
    }

    /**
     * Pull 执行器角色配置。
     */
    public static class Worker {

        private boolean enabled = true;
        private int maxConcurrency = Math.max(2, Runtime.getRuntime().availableProcessors() * 2);
        private int claimBatchSize = 0;
        private Duration leaseDuration = Duration.ofSeconds(60);
        private Duration heartbeatInterval = Duration.ofSeconds(15);
        private Duration timeoutGracePeriod = Duration.ofSeconds(5);
        private Duration pollMinBackoff = Duration.ofMillis(200);
        private Duration pollMaxBackoff = Duration.ofSeconds(2);
        private Duration shutdownTimeout = Duration.ofSeconds(10);
        private boolean removeNodeOnGracefulShutdown = false;
        private int maxOutputBytes = JobResult.DEFAULT_MAX_OUTPUT_BYTES;
        private List<Class<? extends Throwable>> fatalExceptions = new ArrayList<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getMaxConcurrency() {
            return maxConcurrency;
        }

        public void setMaxConcurrency(int maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
        }

        public int getClaimBatchSize() {
            return claimBatchSize;
        }

        public void setClaimBatchSize(int claimBatchSize) {
            this.claimBatchSize = claimBatchSize;
        }

        public Duration getLeaseDuration() {
            return leaseDuration;
        }

        public void setLeaseDuration(Duration leaseDuration) {
            this.leaseDuration = leaseDuration;
        }

        public Duration getHeartbeatInterval() {
            return heartbeatInterval;
        }

        public void setHeartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
        }

        public Duration getTimeoutGracePeriod() {
            return timeoutGracePeriod;
        }

        public void setTimeoutGracePeriod(Duration timeoutGracePeriod) {
            this.timeoutGracePeriod = timeoutGracePeriod;
        }

        public Duration getPollMinBackoff() {
            return pollMinBackoff;
        }

        public void setPollMinBackoff(Duration pollMinBackoff) {
            this.pollMinBackoff = pollMinBackoff;
        }

        public Duration getPollMaxBackoff() {
            return pollMaxBackoff;
        }

        public void setPollMaxBackoff(Duration pollMaxBackoff) {
            this.pollMaxBackoff = pollMaxBackoff;
        }

        public Duration getShutdownTimeout() {
            return shutdownTimeout;
        }

        public void setShutdownTimeout(Duration shutdownTimeout) {
            this.shutdownTimeout = shutdownTimeout;
        }

        public boolean isRemoveNodeOnGracefulShutdown() {
            return removeNodeOnGracefulShutdown;
        }

        public void setRemoveNodeOnGracefulShutdown(boolean removeNodeOnGracefulShutdown) {
            this.removeNodeOnGracefulShutdown = removeNodeOnGracefulShutdown;
        }

        public int getMaxOutputBytes() {
            return maxOutputBytes;
        }

        public void setMaxOutputBytes(int maxOutputBytes) {
            this.maxOutputBytes = maxOutputBytes <= 0 ? JobResult.DEFAULT_MAX_OUTPUT_BYTES : maxOutputBytes;
        }

        public List<Class<? extends Throwable>> getFatalExceptions() {
            return fatalExceptions;
        }

        public void setFatalExceptions(List<Class<? extends Throwable>> fatalExceptions) {
            this.fatalExceptions = fatalExceptions == null ? new ArrayList<>() : new ArrayList<>(fatalExceptions);
        }
    }

    /**
     * 控制台角色配置（与调度/执行角色完全正交）。
     */
    public static class Console {

        private boolean enabled = true;
        private String basePath = "/ateng-job";
        private boolean openapiEnabled = true;
        /**
         * 控制面 REST / SSE 读取与透出的租户覆盖请求头名称（默认 {@code X-Tenant-Id}；
         * 宿主网关若对 {@code X-Tenant-Id} 有强校验冲突，可自定义如 {@code X-Ateng-Job-Tenant}）。
         */
        private String tenantHeader = "X-Tenant-Id";
        private List<String> frameAncestors = new ArrayList<>(List.of("'self'"));
        /**
         * SSE 实时日志流保活心跳间隔（默认 15s，防网关与反向代理闲置断开）。
         */
        private Duration sseHeartbeatInterval = Duration.ofSeconds(15);
        /**
         * SSE 实时日志流异步超时时间（{@link Duration#ZERO} 表示不设强杀超时，由终态或断连收口）。
         */
        private Duration sseStreamTimeout = Duration.ZERO;
        /**
         * 单节点同时允许的最大活跃 SSE 实时日志流连接数（默认 100；设为 {@code 0} 表示不限制）。
         */
        private int sseMaxActiveStreams = 100;
        private final Auth auth = new Auth();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getBasePath() {
            return basePath;
        }

        public void setBasePath(String basePath) {
            this.basePath = basePath;
        }

        public boolean isOpenapiEnabled() {
            return openapiEnabled;
        }

        public void setOpenapiEnabled(boolean openapiEnabled) {
            this.openapiEnabled = openapiEnabled;
        }

        public String getTenantHeader() {
            return tenantHeader;
        }

        public void setTenantHeader(String tenantHeader) {
            // 仅空串/null 回落默认值，不在此处静默 trim 剥离首尾控制字符，交由 AdminContextResolver 严格校验
            this.tenantHeader = (tenantHeader == null || tenantHeader.isEmpty())
                    ? "X-Tenant-Id"
                    : tenantHeader;
        }

        public List<String> getFrameAncestors() {
            return frameAncestors;
        }

        public void setFrameAncestors(List<String> frameAncestors) {
            this.frameAncestors = frameAncestors == null || frameAncestors.isEmpty()
                    ? new ArrayList<>(List.of("'self'"))
                    : new ArrayList<>(frameAncestors);
        }

        public Duration getSseHeartbeatInterval() {
            return sseHeartbeatInterval;
        }

        public void setSseHeartbeatInterval(Duration sseHeartbeatInterval) {
            this.sseHeartbeatInterval = sseHeartbeatInterval;
        }

        public Duration getSseStreamTimeout() {
            return sseStreamTimeout;
        }

        public void setSseStreamTimeout(Duration sseStreamTimeout) {
            this.sseStreamTimeout = sseStreamTimeout;
        }

        public int getSseMaxActiveStreams() {
            return sseMaxActiveStreams;
        }

        public void setSseMaxActiveStreams(int sseMaxActiveStreams) {
            this.sseMaxActiveStreams = sseMaxActiveStreams;
        }

        public Auth getAuth() {
            return auth;
        }

        /**
         * 控制台零表权限委派桥接配置。
         */
        public static class Auth {

            private final SpringSecurity springSecurity = new SpringSecurity();

            public SpringSecurity getSpringSecurity() {
                return springSecurity;
            }

            /**
             * 可选零代码 Spring Security {@code GrantedAuthority} 软桥接配置。
             */
            public static class SpringSecurity {

                private boolean enabled = false;
                private String authorityPrefix = "";
                private String workerGroupAuthorityPrefix = "ateng-job:group:";
                private boolean allowAnonymous = false;
                private Map<String, List<String>> authorityMappings = new LinkedHashMap<>();

                public boolean isEnabled() {
                    return enabled;
                }

                public void setEnabled(boolean enabled) {
                    this.enabled = enabled;
                }

                public String getAuthorityPrefix() {
                    return authorityPrefix;
                }

                public void setAuthorityPrefix(String authorityPrefix) {
                    this.authorityPrefix = authorityPrefix == null ? "" : authorityPrefix;
                }

                public String getWorkerGroupAuthorityPrefix() {
                    return workerGroupAuthorityPrefix;
                }

                public void setWorkerGroupAuthorityPrefix(String workerGroupAuthorityPrefix) {
                    this.workerGroupAuthorityPrefix = workerGroupAuthorityPrefix == null
                            ? "ateng-job:group:" : workerGroupAuthorityPrefix;
                }

                public boolean isAllowAnonymous() {
                    return allowAnonymous;
                }

                public void setAllowAnonymous(boolean allowAnonymous) {
                    this.allowAnonymous = allowAnonymous;
                }

                public Map<String, List<String>> getAuthorityMappings() {
                    return authorityMappings;
                }

                public void setAuthorityMappings(Map<String, List<String>> authorityMappings) {
                    this.authorityMappings = authorityMappings == null
                            ? new LinkedHashMap<>() : new LinkedHashMap<>(authorityMappings);
                }
            }
        }
    }

    /**
     * 数据库服务端时钟校准配置。
     */
    public static class ClockConfig {

        private boolean dbSynced = true;
        private Duration refreshInterval = Duration.ofMinutes(1);
        private Duration maxJumpThreshold = Duration.ofMinutes(5);

        public boolean isDbSynced() {
            return dbSynced;
        }

        public void setDbSynced(boolean dbSynced) {
            this.dbSynced = dbSynced;
        }

        public Duration getRefreshInterval() {
            return refreshInterval;
        }

        public void setRefreshInterval(Duration refreshInterval) {
            this.refreshInterval = refreshInterval;
        }

        public Duration getMaxJumpThreshold() {
            return maxJumpThreshold;
        }

        public void setMaxJumpThreshold(Duration maxJumpThreshold) {
            this.maxJumpThreshold = maxJumpThreshold;
        }
    }

    /**
     * 触发唤醒接缝配置。
     */
    public static class Wakeup {

        private boolean postgresListenEnabled = false;
        private String postgresChannel = "ateng_job_wakeup";

        public boolean isPostgresListenEnabled() {
            return postgresListenEnabled;
        }

        public void setPostgresListenEnabled(boolean postgresListenEnabled) {
            this.postgresListenEnabled = postgresListenEnabled;
        }

        public String getPostgresChannel() {
            return postgresChannel;
        }

        public void setPostgresChannel(String postgresChannel) {
            this.postgresChannel = postgresChannel;
        }
    }

    /**
     * 历史数据自动 Retention 清理配置。
     */
    public static class Retention {

        private boolean enabled = true;
        private Duration interval = Duration.ofHours(1);
        private Duration executionRetention = Duration.ofDays(30);
        private Duration logRetention = Duration.ofDays(7);
        private Duration offlineNodeRetention = Duration.ofHours(1);
        /**
         * 单个 {@code JobDefinition} 保留的最新 {@code DefinitionRevision} 审计条数上限（默认 100）。
         */
        private int definitionRevisionMaxCount = 100;
        /**
         * 终态 {@code WorkflowRun} 及关联 {@code WorkflowNodeRun} 保留时长（默认 30 天）。
         */
        private Duration workflowRunRetention = Duration.ofDays(30);
        /**
         * 单个 {@code WorkflowDefinition} 保留的最新 {@code WorkflowRevision} 审计条数上限（默认 100）。
         */
        private int workflowRevisionMaxCount = 100;
        private int batchSize = 500;
        private Duration batchPause = Duration.ofMillis(100);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getInterval() {
            return interval;
        }

        public void setInterval(Duration interval) {
            this.interval = interval;
        }

        public Duration getExecutionRetention() {
            return executionRetention;
        }

        public void setExecutionRetention(Duration executionRetention) {
            this.executionRetention = executionRetention;
        }

        public Duration getLogRetention() {
            return logRetention;
        }

        public void setLogRetention(Duration logRetention) {
            this.logRetention = logRetention;
        }

        public Duration getOfflineNodeRetention() {
            return offlineNodeRetention;
        }

        public void setOfflineNodeRetention(Duration offlineNodeRetention) {
            this.offlineNodeRetention = offlineNodeRetention;
        }

        public int getDefinitionRevisionMaxCount() {
            return definitionRevisionMaxCount;
        }

        public void setDefinitionRevisionMaxCount(int definitionRevisionMaxCount) {
            this.definitionRevisionMaxCount = definitionRevisionMaxCount;
        }

        public Duration getWorkflowRunRetention() {
            return workflowRunRetention;
        }

        public void setWorkflowRunRetention(Duration workflowRunRetention) {
            this.workflowRunRetention = workflowRunRetention;
        }

        public int getWorkflowRevisionMaxCount() {
            return workflowRevisionMaxCount;
        }

        public void setWorkflowRevisionMaxCount(int workflowRevisionMaxCount) {
            this.workflowRevisionMaxCount = workflowRevisionMaxCount;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public Duration getBatchPause() {
            return batchPause;
        }

        public void setBatchPause(Duration batchPause) {
            this.batchPause = batchPause;
        }
    }

    /**
     * 结构化执行日志与可选 Logback MDC 桥接配置。
     */
    public static class Log {

        private int batchSize = 100;
        private Duration flushInterval = Duration.ofMillis(250);
        private int maxLinesPerExecution = JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION;
        /**
         * 实时日志尾随订阅轮询间隔（默认 500ms，支撑 SSE 实时追尾）。
         */
        private Duration tailPollInterval = JdbcJobLogStore.DEFAULT_TAIL_POLL_INTERVAL;
        /**
         * 是否将 {@code ctx.log()} 同步镜像输出到宿主 SLF4J（默认开启，便于本地终端与容器日志实时观测）。
         */
        private boolean mirrorToSlf4j = true;
        private boolean mdcBridgeEnabled = false;

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public Duration getFlushInterval() {
            return flushInterval;
        }

        public void setFlushInterval(Duration flushInterval) {
            this.flushInterval = flushInterval;
        }

        public int getMaxLinesPerExecution() {
            return maxLinesPerExecution;
        }

        public void setMaxLinesPerExecution(int maxLinesPerExecution) {
            this.maxLinesPerExecution = maxLinesPerExecution;
        }

        public Duration getTailPollInterval() {
            return tailPollInterval;
        }

        public void setTailPollInterval(Duration tailPollInterval) {
            this.tailPollInterval = tailPollInterval;
        }

        public boolean isMirrorToSlf4j() {
            return mirrorToSlf4j;
        }

        public void setMirrorToSlf4j(boolean mirrorToSlf4j) {
            this.mirrorToSlf4j = mirrorToSlf4j;
        }

        public boolean isMdcBridgeEnabled() {
            return mdcBridgeEnabled;
        }

        public void setMdcBridgeEnabled(boolean mdcBridgeEnabled) {
            this.mdcBridgeEnabled = mdcBridgeEnabled;
        }
    }

    /**
     * 三阶防风暴告警默认日志留痕配置。
     */
    public static class Alert {

        /**
         * 是否启用默认 SLF4J 告警/恢复事件日志留痕（默认开启，可与自定义 {@code ExecutionEventSink} 并存）。
         */
        private boolean logEnabled = true;

        public boolean isLogEnabled() {
            return logEnabled;
        }

        public void setLogEnabled(boolean logEnabled) {
            this.logEnabled = logEnabled;
        }
    }

    /**
     * 可观测性与 Micrometer 指标配置。
     */
    public static class Metrics {

        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    /**
     * 内置零代码 {@code HttpJob}（{@code ateng.http}）与防 SSRF 纵深护栏配置。
     */
    public static class HttpJob {

        /**
         * 是否启用内置 {@code ateng.http} 处理器（出于最小权限安全原则默认 {@code false}，需按需显式开启）。
         */
        private boolean enabled = false;

        /**
         * {@code ateng.http} 专属隔离出口 {@code WorkerGroup}；留空时默认继承 {@code ateng.job.worker-group}。
         */
        private String workerGroup = "";

        /**
         * 默认 HTTP 建连超时（默认 5s）。
         */
        private Duration connectTimeout = HttpJobConfig.DEFAULT_CONNECT_TIMEOUT;

        /**
         * 允许单任务覆盖的最大建连超时上限（默认 60s）。
         */
        private Duration maxConnectTimeout = HttpJobConfig.DEFAULT_MAX_CONNECT_TIMEOUT;

        /**
         * 默认单次 HTTP 请求读超时（默认 30s）。
         */
        private Duration readTimeout = HttpJobConfig.DEFAULT_READ_TIMEOUT;

        /**
         * 允许单任务覆盖的最大读超时上限（默认 5m）。
         */
        private Duration maxReadTimeout = HttpJobConfig.DEFAULT_MAX_READ_TIMEOUT;

        /**
         * 允许跟随重定向的最大跳数上限（默认 5，范围 0..20）。
         */
        private int maxRedirects = HttpJobConfig.DEFAULT_MAX_REDIRECTS;

        /**
         * 单次响应体最大允许读取字节数（默认 1 MiB，防大响应体导致内存溢出）。
         */
        private int maxResponseBodyBytes = HttpJobConfig.DEFAULT_MAX_RESPONSE_BODY_BYTES;

        /**
         * 执行日志中输出的响应体预览最大字符数（默认 512；设为 0 表示不输出响应体预览）。
         */
        private int logBodyPreviewChars = HttpJobConfig.DEFAULT_LOG_BODY_PREVIEW_CHARS;

        private final Ssrf ssrf = new Ssrf();
        private final Env env = new Env();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getWorkerGroup() {
            return workerGroup;
        }

        public void setWorkerGroup(String workerGroup) {
            this.workerGroup = workerGroup == null ? "" : workerGroup.trim();
        }

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public Duration getMaxConnectTimeout() {
            return maxConnectTimeout;
        }

        public void setMaxConnectTimeout(Duration maxConnectTimeout) {
            this.maxConnectTimeout = maxConnectTimeout;
        }

        public Duration getReadTimeout() {
            return readTimeout;
        }

        public void setReadTimeout(Duration readTimeout) {
            this.readTimeout = readTimeout;
        }

        public Duration getMaxReadTimeout() {
            return maxReadTimeout;
        }

        public void setMaxReadTimeout(Duration maxReadTimeout) {
            this.maxReadTimeout = maxReadTimeout;
        }

        public int getMaxRedirects() {
            return maxRedirects;
        }

        public void setMaxRedirects(int maxRedirects) {
            this.maxRedirects = maxRedirects;
        }

        public int getMaxResponseBodyBytes() {
            return maxResponseBodyBytes;
        }

        public void setMaxResponseBodyBytes(int maxResponseBodyBytes) {
            this.maxResponseBodyBytes = maxResponseBodyBytes;
        }

        public int getLogBodyPreviewChars() {
            return logBodyPreviewChars;
        }

        public void setLogBodyPreviewChars(int logBodyPreviewChars) {
            this.logBodyPreviewChars = logBodyPreviewChars;
        }

        public Ssrf getSsrf() {
            return ssrf;
        }

        public Env getEnv() {
            return env;
        }

        /**
         * {@code HttpJob} 环境变量占位符白名单配置（{@code ateng.job.http-job.env.*}）。
         */
        public static class Env {

            /**
             * 允许 {@code ${ENV_VAR}} 占位符解析的环境变量前缀白名单（大小写敏感，默认仅放行
             * {@code ATENG_JOB_HTTP_SECRET_}；显式设为空列表 {@code []} 表示彻底禁用环境变量替换，禁止 {@code *}）。
             */
            private List<String> allowedPrefixes = new ArrayList<>(HttpSecretProtector.DEFAULT_ALLOWED_ENV_PREFIXES);

            public List<String> getAllowedPrefixes() {
                return allowedPrefixes;
            }

            public void setAllowedPrefixes(List<String> allowedPrefixes) {
                this.allowedPrefixes = allowedPrefixes == null ? new ArrayList<>() : new ArrayList<>(allowedPrefixes);
            }
        }
    }

    /**
     * 内核防 SSRF 纵深护栏白名单与云元数据保护配置。
     */
    public static class Ssrf {

        /**
         * 显式放行的受信任内网 CIDR 白名单（例如 {@code 10.20.0.0/16}、{@code 172.16.10.0/24}）。
         */
        private List<String> allowCidrs = new ArrayList<>();

        /**
         * 显式放行的受信任内网主机名白名单（支持精确主机名与 {@code *.svc.cluster.local} 子域前缀，禁止纯 {@code *}）。
         */
        private List<String> allowHosts = new ArrayList<>();

        /**
         * 是否强制硬阻断云厂商元数据地址（默认 {@code true}，即使白名单覆盖该网段仍优先拦截）。
         */
        private boolean blockCloudMetadata = true;

        public List<String> getAllowCidrs() {
            return allowCidrs;
        }

        public void setAllowCidrs(List<String> allowCidrs) {
            this.allowCidrs = allowCidrs == null ? new ArrayList<>() : new ArrayList<>(allowCidrs);
        }

        public List<String> getAllowHosts() {
            return allowHosts;
        }

        public void setAllowHosts(List<String> allowHosts) {
            this.allowHosts = allowHosts == null ? new ArrayList<>() : new ArrayList<>(allowHosts);
        }

        public boolean isBlockCloudMetadata() {
            return blockCloudMetadata;
        }

        public void setBlockCloudMetadata(boolean blockCloudMetadata) {
            this.blockCloudMetadata = blockCloudMetadata;
        }
    }

    /**
     * {@code DynamicSharding} 动态切片护栏与游标分页配置（{@code ateng.job.sharding.*}）。
     */
    public static class Sharding {

        /**
         * 单次 {@code SHARD_MAP} 允许产出的最大分片数上限（默认 10,000；超限直接不可重试失败 {@code SHARD_LIMIT_EXCEEDED}）。
         */
        private int maxShards = ShardingDefaults.DEFAULT_MAX_SHARDS;

        /**
         * 单个分片 JSON 载荷允许的最大 UTF-8 字节数（默认 16 KiB；超限直接不可重试失败 {@code SHARD_LIMIT_EXCEEDED}）。
         */
        private int maxShardPayloadBytes = ShardingDefaults.DEFAULT_MAX_SHARD_PAYLOAD_BYTES;

        /**
         * {@code SHARD_MAP} 分批幂等落盘子分片的单批数量（默认 500）。
         */
        private int dispatchBatchSize = ShardingDefaults.DEFAULT_DISPATCH_BATCH_SIZE;

        /**
         * {@code SHARD_REDUCE} 游标分页流式读取默认每页条数（默认 200，上限 1,000）。
         */
        private int reducePageSize = ShardingDefaults.DEFAULT_REDUCE_PAGE_SIZE;

        public int getMaxShards() {
            return maxShards;
        }

        public void setMaxShards(int maxShards) {
            this.maxShards = maxShards <= 0 ? ShardingDefaults.DEFAULT_MAX_SHARDS : maxShards;
        }

        public int getMaxShardPayloadBytes() {
            return maxShardPayloadBytes;
        }

        public void setMaxShardPayloadBytes(int maxShardPayloadBytes) {
            this.maxShardPayloadBytes = maxShardPayloadBytes <= 0
                    ? ShardingDefaults.DEFAULT_MAX_SHARD_PAYLOAD_BYTES : maxShardPayloadBytes;
        }

        public int getDispatchBatchSize() {
            return dispatchBatchSize;
        }

        public void setDispatchBatchSize(int dispatchBatchSize) {
            this.dispatchBatchSize = dispatchBatchSize <= 0
                    ? ShardingDefaults.DEFAULT_DISPATCH_BATCH_SIZE : dispatchBatchSize;
        }

        public int getReducePageSize() {
            return reducePageSize;
        }

        public void setReducePageSize(int reducePageSize) {
            if (reducePageSize <= 0) {
                this.reducePageSize = ShardingDefaults.DEFAULT_REDUCE_PAGE_SIZE;
            } else {
                this.reducePageSize = Math.min(reducePageSize, ShardingDefaults.MAX_REDUCE_PAGE_SIZE);
            }
        }
    }

    /**
     * {@code WorkflowDag} 工作流编排护栏配置（{@code ateng.job.workflow.*}）。
     */
    public static class Workflow {

        /**
         * 单张 {@code WorkflowDag} 允许的最大节点数上限（默认 200）。
         */
        private int maxNodes = WorkflowDefaults.DEFAULT_MAX_NODES;

        public int getMaxNodes() {
            return maxNodes;
        }

        public void setMaxNodes(int maxNodes) {
            this.maxNodes = maxNodes <= 0 ? WorkflowDefaults.DEFAULT_MAX_NODES : maxNodes;
        }
    }
}
