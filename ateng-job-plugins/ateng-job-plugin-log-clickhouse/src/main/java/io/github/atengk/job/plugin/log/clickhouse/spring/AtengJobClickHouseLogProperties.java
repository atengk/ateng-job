package io.github.atengk.job.plugin.log.clickhouse.spring;

import io.github.atengk.job.plugin.log.clickhouse.ClickHouseLogStoreConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;

import javax.net.ssl.SSLContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * ClickHouse 纯 JDK 零 SDK 日志存储插件 Spring Boot 配置属性（前缀 {@code ateng.job.log.clickhouse}）。
 *
 * <p>默认关闭（{@code enabled=false}），须显式开启后才在 {@code AtengJobAutoConfiguration}
 * 之前接管 {@code JobLogStore} Bean。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@ConfigurationProperties(prefix = "ateng.job.log.clickhouse")
public class AtengJobClickHouseLogProperties {

    /**
     * 是否启用 ClickHouse 日志存储插件（默认 {@code false}，按需显式开启）。
     */
    private boolean enabled = false;

    /**
     * 单节点 HTTP 根地址（如 {@code http://127.0.0.1:8123}；当配置了 {@link #endpoints} 时以列表为准）。
     */
    private String endpoint = "http://127.0.0.1:8123";

    /**
     * 可选多节点集群地址列表（支持轮询与故障自动切换；留空时回落至 {@link #endpoint}）。
     */
    private List<String> endpoints = new ArrayList<>();

    /**
     * HTTP 鉴权模式：{@code NONE} / {@code BASIC} / {@code CLICKHOUSE_KEY}（默认 {@code NONE}）。
     */
    private ClickHouseLogStoreConfig.AuthMode authMode = ClickHouseLogStoreConfig.AuthMode.NONE;

    /**
     * {@code BASIC} 或 {@code CLICKHOUSE_KEY}（{@code X-ClickHouse-User}）鉴权用户名。
     */
    private String username;

    /**
     * {@code BASIC} 鉴权密码。
     */
    private String password;

    /**
     * {@code CLICKHOUSE_KEY} 模式下的 {@code X-ClickHouse-Key} 密钥/密码。
     */
    private String clickhouseKey;

    /**
     * 目标 ClickHouse 数据库名称（默认 {@code default}）。
     */
    private String database = "default";

    /**
     * 目标 ClickHouse 日志表名称（默认 {@code ateng_job_execution_log}）。
     */
    private String table = "ateng_job_execution_log";

    /**
     * 是否自动幂等创建按时间与租户分区的 {@code MergeTree} 日志表（默认 {@code true}）。
     */
    private boolean autoCreateTable = true;

    /**
     * 自动建表附带的表级 {@code TTL} 留存天数（默认 {@code 30}，设为 {@code 0} 禁用 TTL）。
     */
    private int ttlDays = 30;

    /**
     * 按租户哈希分区的桶数（默认 {@code 16}，设为 {@code 1} 时退化为纯按月分区）。
     */
    private int tenantPartitionBuckets = 16;

    /**
     * 无法解析执行元数据时兜底写入的 {@code worker_group}（默认 {@code default}）。
     */
    private String defaultWorkerGroup = "default";

    /**
     * {@code INSERT FORMAT JSONEachRow} 请求体是否启用 GZIP 压缩（默认 {@code true}）。
     */
    private boolean gzipEnabled = true;

    /**
     * 异步批刷有界内存队列容量（默认 {@code 10000}）。
     */
    private int queueCapacity = 10000;

    /**
     * 单次 {@code INSERT} 最大日志批大小（默认 {@code 500}）。
     */
    private int bulkBatchSize = 500;

    /**
     * 异步微批定时刷写最大等待间隔（默认 {@code 500ms}）。
     */
    private Duration bulkFlushInterval = Duration.ofMillis(500);

    /**
     * HTTP 建连超时（默认 {@code 5s}）。
     */
    private Duration connectTimeout = Duration.ofSeconds(5);

    /**
     * 单次 HTTP 请求超时（默认 {@code 10s}）。
     */
    private Duration requestTimeout = Duration.ofSeconds(10);

    /**
     * 批写遇 429/5xx 或网络异常时的最大重试次数（默认 {@code 3}）。
     */
    private int maxBulkRetries = 3;

    /**
     * 重试指数退避初始间隔（默认 {@code 100ms}）。
     */
    private Duration retryInitialBackoff = Duration.ofMillis(100);

    /**
     * 停机优雅排空剩余缓冲日志的最长等待时长（默认 {@code 5s}）。
     */
    private Duration shutdownFlushTimeout = Duration.ofSeconds(5);

    /**
     * 单次 {@code JobExecution} 日志软上限行数（默认 {@code 50000}）。
     */
    private int maxLinesPerExecution = 50000;

    /**
     * 单次内部游标查询批大小上限（默认 {@code 1000}）。
     */
    private int maxQueryBatchSize = 1000;

    /**
     * 跨执行全文检索允许的最大分页深度窗口（默认 {@code 10000}）。
     */
    private int maxSearchWindow = 10000;

    /**
     * 实时 {@code tail} 短轮询周期（默认 {@code 300ms}）。
     */
    private Duration tailPollInterval = Duration.ofMillis(300);

    /**
     * 实时 {@code tail} 单批回调日志行数上限（默认 {@code 200}）。
     */
    private int tailBatchSize = 200;

    /**
     * 探测到执行终态后的尾批可见性排空宽限时长（默认 {@code 200ms}）。
     */
    private Duration terminalDrainDelay = Duration.ofMillis(200);

    /**
     * 后台刷写与尾看线程是否使用虚拟线程（留空时自动继承 {@code ateng.job.virtual-threads}）。
     */
    private Boolean virtualThreads;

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

    public List<String> getEndpoints() {
        return endpoints;
    }

    public void setEndpoints(List<String> endpoints) {
        this.endpoints = endpoints == null ? new ArrayList<>() : new ArrayList<>(endpoints);
    }

    public ClickHouseLogStoreConfig.AuthMode getAuthMode() {
        return authMode;
    }

    public void setAuthMode(ClickHouseLogStoreConfig.AuthMode authMode) {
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

    public String getClickhouseKey() {
        return clickhouseKey;
    }

    public void setClickhouseKey(String clickhouseKey) {
        this.clickhouseKey = clickhouseKey;
    }

    public String getDatabase() {
        return database;
    }

    public void setDatabase(String database) {
        this.database = database;
    }

    public String getTable() {
        return table;
    }

    public void setTable(String table) {
        this.table = table;
    }

    public boolean isAutoCreateTable() {
        return autoCreateTable;
    }

    public void setAutoCreateTable(boolean autoCreateTable) {
        this.autoCreateTable = autoCreateTable;
    }

    public int getTtlDays() {
        return ttlDays;
    }

    public void setTtlDays(int ttlDays) {
        this.ttlDays = ttlDays;
    }

    public int getTenantPartitionBuckets() {
        return tenantPartitionBuckets;
    }

    public void setTenantPartitionBuckets(int tenantPartitionBuckets) {
        this.tenantPartitionBuckets = tenantPartitionBuckets;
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

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    public int getBulkBatchSize() {
        return bulkBatchSize;
    }

    public void setBulkBatchSize(int bulkBatchSize) {
        this.bulkBatchSize = bulkBatchSize;
    }

    public Duration getBulkFlushInterval() {
        return bulkFlushInterval;
    }

    public void setBulkFlushInterval(Duration bulkFlushInterval) {
        this.bulkFlushInterval = bulkFlushInterval;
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

    public int getMaxBulkRetries() {
        return maxBulkRetries;
    }

    public void setMaxBulkRetries(int maxBulkRetries) {
        this.maxBulkRetries = maxBulkRetries;
    }

    public Duration getRetryInitialBackoff() {
        return retryInitialBackoff;
    }

    public void setRetryInitialBackoff(Duration retryInitialBackoff) {
        this.retryInitialBackoff = retryInitialBackoff;
    }

    public Duration getShutdownFlushTimeout() {
        return shutdownFlushTimeout;
    }

    public void setShutdownFlushTimeout(Duration shutdownFlushTimeout) {
        this.shutdownFlushTimeout = shutdownFlushTimeout;
    }

    public int getMaxLinesPerExecution() {
        return maxLinesPerExecution;
    }

    public void setMaxLinesPerExecution(int maxLinesPerExecution) {
        this.maxLinesPerExecution = maxLinesPerExecution;
    }

    public int getMaxQueryBatchSize() {
        return maxQueryBatchSize;
    }

    public void setMaxQueryBatchSize(int maxQueryBatchSize) {
        this.maxQueryBatchSize = maxQueryBatchSize;
    }

    public int getMaxSearchWindow() {
        return maxSearchWindow;
    }

    public void setMaxSearchWindow(int maxSearchWindow) {
        this.maxSearchWindow = maxSearchWindow;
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

    public Boolean getVirtualThreads() {
        return virtualThreads;
    }

    public void setVirtualThreads(Boolean virtualThreads) {
        this.virtualThreads = virtualThreads;
    }

    /**
     * 转换为不可变核心 {@link ClickHouseLogStoreConfig}。
     */
    public ClickHouseLogStoreConfig toConfig(boolean globalVirtualThreads, SSLContext customSslContext) {
        ClickHouseLogStoreConfig.Builder builder = ClickHouseLogStoreConfig.builder()
                .authMode(authMode)
                .username(username)
                .password(password)
                .clickHouseKey(clickhouseKey)
                .sslContext(customSslContext)
                .database(database)
                .table(table)
                .autoCreateTable(autoCreateTable)
                .ttlDays(ttlDays)
                .tenantPartitionBuckets(tenantPartitionBuckets)
                .defaultWorkerGroup(defaultWorkerGroup)
                .gzipEnabled(gzipEnabled)
                .queueCapacity(queueCapacity)
                .bulkBatchSize(bulkBatchSize)
                .bulkFlushInterval(bulkFlushInterval)
                .connectTimeout(connectTimeout)
                .requestTimeout(requestTimeout)
                .maxBulkRetries(maxBulkRetries)
                .retryInitialBackoff(retryInitialBackoff)
                .shutdownFlushTimeout(shutdownFlushTimeout)
                .maxLinesPerExecution(maxLinesPerExecution)
                .maxQueryBatchSize(maxQueryBatchSize)
                .maxSearchWindow(maxSearchWindow)
                .tailPollInterval(tailPollInterval)
                .tailBatchSize(tailBatchSize)
                .terminalDrainDelay(terminalDrainDelay)
                .virtualThreads(virtualThreads != null ? virtualThreads : globalVirtualThreads);
        if (endpoints != null && !endpoints.isEmpty()) {
            builder.endpoints(endpoints);
        } else {
            builder.endpoint(endpoint);
        }
        return builder.build();
    }
}
