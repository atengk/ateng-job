package io.github.atengk.job.plugin.log.loki.spring;

import io.github.atengk.job.plugin.log.loki.LokiLogStoreConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Grafana Loki 3.0+ 日志存储插件 Spring Boot 配置属性（前缀 {@code ateng.job.log.loki}）。
 *
 * <p>默认关闭（{@code enabled=false}），须显式开启后才在 {@code AtengJobAutoConfiguration}
 * 之前接管 {@code JobLogStore} Bean，替换默认 {@code JdbcJobLogStore}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ConfigurationProperties(prefix = "ateng.job.log.loki")
public class AtengJobLokiLogProperties {

    /**
     * 是否启用 Grafana Loki 3.0+ 日志存储插件（默认关闭，按需显式开启）。
     */
    private boolean enabled = false;

    /**
     * Loki 服务根地址（如 {@code http://127.0.0.1:3100} 或带网关子路径 {@code https://loki.internal/gateway}）。
     */
    private String endpoint = LokiLogStoreConfig.DEFAULT_ENDPOINT;

    /**
     * Loki 多租户请求头 {@code X-Scope-OrgID}（单租户实例可留空）。
     */
    private String scopeOrgId;

    /**
     * HTTP/WebSocket 鉴权模式：{@code NONE} / {@code BASIC} / {@code BEARER}。
     */
    private LokiLogStoreConfig.AuthMode authMode = LokiLogStoreConfig.AuthMode.NONE;

    /**
     * {@code BASIC} 鉴权用户名。
     */
    private String username;

    /**
     * {@code BASIC} 鉴权密码。
     */
    private String password;

    /**
     * {@code BEARER} 鉴权访问令牌。
     */
    private String bearerToken;

    /**
     * 低基数 {@code service} Stream Label 值（默认 {@code ateng-job}）。
     */
    private String serviceLabel = LokiLogStoreConfig.DEFAULT_SERVICE_LABEL;

    /**
     * 无法解析执行元数据时兜底使用的低基数 {@code worker_group} 标签值。
     */
    private String defaultWorkerGroup = LokiLogStoreConfig.DEFAULT_WORKER_GROUP;

    /**
     * 推送 {@code /loki/api/v1/push} 时是否启用 GZIP 压缩请求体（默认开启）。
     */
    private boolean gzipEnabled = true;

    /**
     * 实时 {@code tail} 是否优先启用纯 JDK {@code WebSocket} 订阅（握手受阻时自动降级短轮询）。
     */
    private boolean websocketTailEnabled = true;

    /**
     * HTTP/WebSocket 建连超时（默认 5s）。
     */
    private Duration connectTimeout = LokiLogStoreConfig.DEFAULT_CONNECT_TIMEOUT;

    /**
     * 单次 Push / QueryRange HTTP 请求超时（默认 10s）。
     */
    private Duration requestTimeout = LokiLogStoreConfig.DEFAULT_REQUEST_TIMEOUT;

    /**
     * Push 遭遇网络抖动、429 或 5xx 时的最大重试次数（默认 3）。
     */
    private int maxPushRetries = LokiLogStoreConfig.DEFAULT_MAX_PUSH_RETRIES;

    /**
     * Push 退避重试初始间隔（默认 100ms）。
     */
    private Duration retryInitialBackoff = LokiLogStoreConfig.DEFAULT_RETRY_INITIAL_BACKOFF;

    /**
     * 单次 {@code JobExecution} 日志软上限行数（默认 50,000）。
     */
    private int maxLinesPerExecution = LokiLogStoreConfig.DEFAULT_MAX_LINES_PER_EXECUTION;

    /**
     * 无执行创建时间元数据时向后回溯的历史查询窗口（默认 7 天）。
     */
    private Duration queryLookback = LokiLogStoreConfig.DEFAULT_QUERY_LOOKBACK;

    /**
     * 单次向 Loki {@code query_range} 申请的最大条数上限（默认 5000）。
     */
    private int maxQueryLimit = LokiLogStoreConfig.DEFAULT_MAX_QUERY_LIMIT;

    /**
     * 尾随终态探测及降级短轮询 {@code query_range} 周期（默认 500ms）。
     */
    private Duration tailPollInterval = LokiLogStoreConfig.DEFAULT_TAIL_POLL_INTERVAL;

    /**
     * 尾随单批回调给监听器的日志行数上限（默认 200）。
     */
    private int tailBatchSize = LokiLogStoreConfig.DEFAULT_TAIL_BATCH_SIZE;

    /**
     * 探测到执行进入终态后等待 Loki 内存索引可见并最终排空的宽限时长（默认 150ms）。
     */
    private Duration terminalDrainDelay = LokiLogStoreConfig.DEFAULT_TERMINAL_DRAIN_DELAY;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public String getScopeOrgId() {
        return scopeOrgId;
    }

    public void setScopeOrgId(String scopeOrgId) {
        this.scopeOrgId = scopeOrgId;
    }

    public LokiLogStoreConfig.AuthMode getAuthMode() {
        return authMode;
    }

    public void setAuthMode(LokiLogStoreConfig.AuthMode authMode) {
        this.authMode = authMode;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getBearerToken() {
        return bearerToken;
    }

    public void setBearerToken(String bearerToken) {
        this.bearerToken = bearerToken;
    }

    public String getServiceLabel() {
        return serviceLabel;
    }

    public void setServiceLabel(String serviceLabel) {
        this.serviceLabel = serviceLabel;
    }

    public String getDefaultWorkerGroup() {
        return defaultWorkerGroup;
    }

    public void setDefaultWorkerGroup(String defaultWorkerGroup) {
        this.defaultWorkerGroup = defaultWorkerGroup;
    }

    public boolean isGzipEnabled() {
        return gzipEnabled;
    }

    public void setGzipEnabled(boolean gzipEnabled) {
        this.gzipEnabled = gzipEnabled;
    }

    public boolean isWebsocketTailEnabled() {
        return websocketTailEnabled;
    }

    public void setWebsocketTailEnabled(boolean websocketTailEnabled) {
        this.websocketTailEnabled = websocketTailEnabled;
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

    public int getMaxPushRetries() {
        return maxPushRetries;
    }

    public void setMaxPushRetries(int maxPushRetries) {
        this.maxPushRetries = maxPushRetries;
    }

    public Duration getRetryInitialBackoff() {
        return retryInitialBackoff;
    }

    public void setRetryInitialBackoff(Duration retryInitialBackoff) {
        this.retryInitialBackoff = retryInitialBackoff;
    }

    public int getMaxLinesPerExecution() {
        return maxLinesPerExecution;
    }

    public void setMaxLinesPerExecution(int maxLinesPerExecution) {
        this.maxLinesPerExecution = maxLinesPerExecution;
    }

    public Duration getQueryLookback() {
        return queryLookback;
    }

    public void setQueryLookback(Duration queryLookback) {
        this.queryLookback = queryLookback;
    }

    public int getMaxQueryLimit() {
        return maxQueryLimit;
    }

    public void setMaxQueryLimit(int maxQueryLimit) {
        this.maxQueryLimit = maxQueryLimit;
    }

    public Duration getTailPollInterval() {
        return tailPollInterval;
    }

    public void setTailPollInterval(Duration tailPollInterval) {
        this.tailPollInterval = tailPollInterval;
    }

    public int getTailBatchSize() {
        return tailBatchSize;
    }

    public void setTailBatchSize(int tailBatchSize) {
        this.tailBatchSize = tailBatchSize;
    }

    public Duration getTerminalDrainDelay() {
        return terminalDrainDelay;
    }

    public void setTerminalDrainDelay(Duration terminalDrainDelay) {
        this.terminalDrainDelay = terminalDrainDelay;
    }

    /**
     * 转换为不可变核心 {@link LokiLogStoreConfig}。
     */
    public LokiLogStoreConfig toConfig() {
        return LokiLogStoreConfig.builder()
                .endpoint(endpoint)
                .scopeOrgId(scopeOrgId)
                .authMode(authMode)
                .username(username)
                .password(password)
                .bearerToken(bearerToken)
                .serviceLabel(serviceLabel)
                .defaultWorkerGroup(defaultWorkerGroup)
                .gzipEnabled(gzipEnabled)
                .websocketTailEnabled(websocketTailEnabled)
                .connectTimeout(connectTimeout)
                .requestTimeout(requestTimeout)
                .maxPushRetries(maxPushRetries)
                .retryInitialBackoff(retryInitialBackoff)
                .maxLinesPerExecution(maxLinesPerExecution)
                .queryLookback(queryLookback)
                .maxQueryLimit(maxQueryLimit)
                .tailPollInterval(tailPollInterval)
                .tailBatchSize(tailBatchSize)
                .terminalDrainDelay(terminalDrainDelay)
                .build();
    }
}
