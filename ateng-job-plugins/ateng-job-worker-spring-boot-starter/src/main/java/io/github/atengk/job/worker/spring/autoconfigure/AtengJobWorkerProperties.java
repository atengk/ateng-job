package io.github.atengk.job.worker.spring.autoconfigure;

import io.github.atengk.job.core.http.HttpJobConfig;
import io.github.atengk.job.core.http.HttpSecretProtector;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.ShardingDefaults;
import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.spring.AtengJobMode;
import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code ateng-job-worker-spring-boot-starter} 零数据库跨库执行端强类型配置属性（前缀 {@code ateng.job}）。
 *
 * <p>复用与嵌入式 {@code ateng-job-spring-boot-starter} 完全一致的通用键名（{@code enabled} / {@code node-id} /
 * {@code worker-group} / {@code virtual-threads} / {@code worker.*} / {@code log.*} / {@code metrics.*}），
 * 并通过 {@code ateng.job.remote.*} 配置跨库中心地址列表、非阻塞长轮询、短熔断切流与独立机器鉴权。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ConfigurationProperties(prefix = "ateng.job")
public class AtengJobWorkerProperties {

    /**
     * ADR-0010 约定的长轮询默认等待时长（20s）与最大允许上限（30s）。
     */
    public static final Duration DEFAULT_LONG_POLL_WAIT = Duration.ofSeconds(20);
    public static final Duration MAX_LONG_POLL_WAIT = Duration.ofSeconds(30);

    /**
     * 总开关：设为 {@code false} 时彻底关闭远程 Worker 与 {@code HttpJobClient} 自动装配。
     */
    private boolean enabled = true;

    /**
     * 自动装配运行模式：{@code auto}（默认，有 {@code DataSource} 时装配嵌入式，否则由远程 Worker 接管）、
     * {@code embedded}（显式锁定嵌入式模式，强制远程 Worker 退让）或 {@code remote}（显式锁定远程执行器模式，
     * 即使容器存在 {@code DataSource} 也强制嵌入式 Starter 与官方服务端扩展插件整体退让）。
     */
    private AtengJobMode mode = AtengJobMode.AUTO;
    private String nodeId;
    private String workerGroup = WorkerGroup.DEFAULT_NAME;
    private boolean virtualThreads = Boolean.getBoolean("ateng.job.virtual-threads");

    private final Remote remote = new Remote();
    private final Worker worker = new Worker();
    private final Log log = new Log();
    private final Metrics metrics = new Metrics();
    private final Sharding sharding = new Sharding();
    private final HttpJob httpJob = new HttpJob();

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

    public Remote getRemote() {
        return remote;
    }

    public Worker getWorker() {
        return worker;
    }

    public Log getLog() {
        return log;
    }

    public Metrics getMetrics() {
        return metrics;
    }

    public Sharding getSharding() {
        return sharding;
    }

    public HttpJob getHttpJob() {
        return httpJob;
    }

    /**
     * 跨库 HTTP 长轮询中心连接、短熔断与独立机器鉴权配置（{@code ateng.job.remote.*}）。
     */
    public static class Remote {

        /**
         * {@code ateng-job-server} 地址列表（支持单 LB/Ingress 域名、逗号分隔多中心地址或 YAML 列表）。
         */
        private List<String> serverUrls = new ArrayList<>();

        /**
         * {@code POST /internal/worker/claim} 非阻塞长轮询挂起上限（默认 20s，允许 0s..30s）。
         */
        private Duration longPollWait = DEFAULT_LONG_POLL_WAIT;

        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration requestTimeout = Duration.ofSeconds(10);
        private int maxRetries = 3;
        private Duration retryInitialBackoff = Duration.ofMillis(100);
        private Duration retryMaxBackoff = Duration.ofSeconds(2);
        private int circuitBreakerFailureThreshold = 2;
        private Duration circuitBreakerOpenDuration = Duration.ofSeconds(10);
        private boolean gzipLogsEnabled = true;
        private int gzipMinBytes = 512;
        /**
         * 纯远程 Worker 启动期上报 {@code JobHandler} 元数据失败时是否立即阻断宿主进程启动（默认 {@code false}，容错放行并由后台心跳联动补偿建档）。
         */
        private boolean failFastOnStartupRegister = false;
        private final Auth auth = new Auth();

        public List<String> getServerUrls() {
            return serverUrls;
        }

        public void setServerUrls(List<String> serverUrls) {
            this.serverUrls = serverUrls == null ? new ArrayList<>() : new ArrayList<>(serverUrls);
        }

        public Duration getLongPollWait() {
            return longPollWait;
        }

        public void setLongPollWait(Duration longPollWait) {
            this.longPollWait = longPollWait;
        }

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public Duration getRequestTimeout() {
            return requestTimeout;
        }

        public void setRequestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
        }

        public int getMaxRetries() {
            return maxRetries;
        }

        public void setMaxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
        }

        public Duration getRetryInitialBackoff() {
            return retryInitialBackoff;
        }

        public void setRetryInitialBackoff(Duration retryInitialBackoff) {
            this.retryInitialBackoff = retryInitialBackoff;
        }

        public Duration getRetryMaxBackoff() {
            return retryMaxBackoff;
        }

        public void setRetryMaxBackoff(Duration retryMaxBackoff) {
            this.retryMaxBackoff = retryMaxBackoff;
        }

        public int getCircuitBreakerFailureThreshold() {
            return circuitBreakerFailureThreshold;
        }

        public void setCircuitBreakerFailureThreshold(int circuitBreakerFailureThreshold) {
            this.circuitBreakerFailureThreshold = circuitBreakerFailureThreshold;
        }

        public Duration getCircuitBreakerOpenDuration() {
            return circuitBreakerOpenDuration;
        }

        public void setCircuitBreakerOpenDuration(Duration circuitBreakerOpenDuration) {
            this.circuitBreakerOpenDuration = circuitBreakerOpenDuration;
        }

        public boolean isGzipLogsEnabled() {
            return gzipLogsEnabled;
        }

        public void setGzipLogsEnabled(boolean gzipLogsEnabled) {
            this.gzipLogsEnabled = gzipLogsEnabled;
        }

        public int getGzipMinBytes() {
            return gzipMinBytes;
        }

        public void setGzipMinBytes(int gzipMinBytes) {
            this.gzipMinBytes = gzipMinBytes;
        }

        public boolean isFailFastOnStartupRegister() {
            return failFastOnStartupRegister;
        }

        public void setFailFastOnStartupRegister(boolean failFastOnStartupRegister) {
            this.failFastOnStartupRegister = failFastOnStartupRegister;
        }

        public Auth getAuth() {
            return auth;
        }

        @Override
        public String toString() {
            return "Remote[serverUrlsCount=" + (serverUrls == null ? 0 : serverUrls.size())
                    + ", longPollWait=" + longPollWait
                    + ", connectTimeout=" + connectTimeout
                    + ", requestTimeout=" + requestTimeout
                    + ", maxRetries=" + maxRetries
                    + ", failFastOnStartupRegister=" + failFastOnStartupRegister
                    + ", auth=" + auth + "]";
        }
    }

    /**
     * 跨库独立机器鉴权配置（{@code ateng.job.remote.auth.*}），严禁在日志或 {@link #toString()} 回显明文凭据。
     */
    public static class Auth {

        private WorkerAuthMode mode = WorkerAuthMode.NONE;
        private String staticToken = "";
        private final Hmac hmac = new Hmac();

        public WorkerAuthMode getMode() {
            return mode;
        }

        public void setMode(WorkerAuthMode mode) {
            this.mode = mode == null ? WorkerAuthMode.NONE : mode;
        }

        public String getStaticToken() {
            return staticToken;
        }

        public void setStaticToken(String staticToken) {
            this.staticToken = staticToken == null ? "" : staticToken;
        }

        public Hmac getHmac() {
            return hmac;
        }

        @Override
        public String toString() {
            return "Auth[mode=" + mode
                    + ", hasStaticToken=" + (staticToken != null && !staticToken.isBlank())
                    + ", hmac=" + hmac + "]";
        }
    }

    /**
     * {@code HMAC_SHA256} 机器签名配置（{@code ateng.job.remote.auth.hmac.*}）。
     */
    public static class Hmac {

        /**
         * 单密钥便捷配置项（与 {@link #globalSecret} 二选一；配置单组微服务时最简洁）。
         */
        private String secret = "";

        /**
         * 多组共享回退 HMAC 密钥。
         */
        private String globalSecret = "";

        /**
         * 按 {@code WorkerGroup} 维度隔离的专属 HMAC 密钥映射。
         */
        private Map<String, String> groupSecrets = new LinkedHashMap<>();

        /**
         * 可选显式锁定 {@code X-Ateng-Worker-Group} 认证工作组头；留空时按节点默认组或请求组签发。
         */
        private String fixedWorkerGroup = "";

        public String getSecret() {
            return secret;
        }

        public void setSecret(String secret) {
            this.secret = secret == null ? "" : secret;
        }

        public String getGlobalSecret() {
            return globalSecret;
        }

        public void setGlobalSecret(String globalSecret) {
            this.globalSecret = globalSecret == null ? "" : globalSecret;
        }

        public Map<String, String> getGroupSecrets() {
            return groupSecrets;
        }

        public void setGroupSecrets(Map<String, String> groupSecrets) {
            this.groupSecrets = groupSecrets == null ? new LinkedHashMap<>() : new LinkedHashMap<>(groupSecrets);
        }

        public String getFixedWorkerGroup() {
            return fixedWorkerGroup;
        }

        public void setFixedWorkerGroup(String fixedWorkerGroup) {
            this.fixedWorkerGroup = fixedWorkerGroup == null ? "" : fixedWorkerGroup;
        }

        @Override
        public String toString() {
            return "Hmac[hasSecret=" + (secret != null && !secret.isBlank())
                    + ", hasGlobalSecret=" + (globalSecret != null && !globalSecret.isBlank())
                    + ", groupSecretKeys=" + (groupSecrets == null ? List.of() : groupSecrets.keySet())
                    + ", fixedWorkerGroup=" + fixedWorkerGroup + "]";
        }
    }

    /**
     * 远程 Pull 执行器配置（{@code ateng.job.worker.*}）。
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
     * 结构化执行日志攒批与可选 Logback MDC 桥接配置（{@code ateng.job.log.*}）。
     */
    public static class Log {

        private int batchSize = 100;
        private Duration flushInterval = Duration.ofMillis(250);
        private int maxLinesPerExecution = JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION;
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
     * Micrometer 软观测开关配置（{@code ateng.job.metrics.*}）。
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
     * {@code DynamicSharding} 动态切片护栏与游标分页配置（{@code ateng.job.sharding.*}）。
     */
    public static class Sharding {

        private int maxShards = ShardingDefaults.DEFAULT_MAX_SHARDS;
        private int maxShardPayloadBytes = ShardingDefaults.DEFAULT_MAX_SHARD_PAYLOAD_BYTES;
        private int dispatchBatchSize = ShardingDefaults.DEFAULT_DISPATCH_BATCH_SIZE;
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
     * 远程零库 Worker 内置零代码 {@code HttpJob}（{@code ateng.http}）与防 SSRF 纵深护栏配置，
     * 配置键与主 Starter（{@code ateng.job.http-job.*}）保持 100% 同构，推荐部署独立零密钥出网 Worker 隔离承载。
     */
    public static class HttpJob {

        private boolean enabled = false;
        private String workerGroup = "";
        private Duration connectTimeout = HttpJobConfig.DEFAULT_CONNECT_TIMEOUT;
        private Duration maxConnectTimeout = HttpJobConfig.DEFAULT_MAX_CONNECT_TIMEOUT;
        private Duration readTimeout = HttpJobConfig.DEFAULT_READ_TIMEOUT;
        private Duration maxReadTimeout = HttpJobConfig.DEFAULT_MAX_READ_TIMEOUT;
        private int maxRedirects = HttpJobConfig.DEFAULT_MAX_REDIRECTS;
        private int maxResponseBodyBytes = HttpJobConfig.DEFAULT_MAX_RESPONSE_BODY_BYTES;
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
     * 内核防 SSRF 纵深护栏白名单与云元数据保护配置（{@code ateng.job.http-job.ssrf.*}）。
     */
    public static class Ssrf {

        private List<String> allowCidrs = new ArrayList<>();
        private List<String> allowHosts = new ArrayList<>();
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
}
