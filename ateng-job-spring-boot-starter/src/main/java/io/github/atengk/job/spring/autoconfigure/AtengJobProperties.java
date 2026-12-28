package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.spi.JobLogStore;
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
     * 当前节点唯一标识，为空时由内核自动生成随机节点 ID。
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

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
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

    /**
     * 关系数据库存储与方言扩展配置。
     */
    public static class Storage {

        /**
         * 目标数据库方言：{@code auto} 表示按 JDBC 元数据与 {@code SqlDialectProvider} SPI 自动识别；
         * 也可显式指定 8 套内置名、{@code ansi} 通用方言或外部自定义方言名。
         */
        private String dialect = "auto";

        public String getDialect() {
            return dialect;
        }

        public void setDialect(String dialect) {
            this.dialect = (dialect == null || dialect.isBlank()) ? "auto" : dialect.trim();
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
        private Duration offlineNodeRetention = Duration.ofHours(24);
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
}
