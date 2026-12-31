package io.github.atengk.job.plugin.log.es.spring;

import io.github.atengk.job.plugin.log.es.EsLogStoreConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;

import javax.net.ssl.SSLContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Elasticsearch 8.x/9.x 与 OpenSearch 2.x/3.x 日志存储插件 Spring Boot 配置属性（前缀 {@code ateng.job.log.es}）。
 *
 * <p>默认关闭（{@code enabled=false}），须显式开启后才在 {@code AtengJobAutoConfiguration}
 * 之前接管 {@code JobLogStore} Bean。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@ConfigurationProperties(prefix = "ateng.job.log.es")
public class AtengJobEsLogProperties {

    /**
     * 是否启用 Elasticsearch / OpenSearch 日志存储插件（默认 {@code false}，按需显式开启）。
     */
    private boolean enabled = false;

    /**
     * 单节点根地址（如 {@code http://127.0.0.1:9200}；当配置了 {@link #endpoints} 时以列表为准）。
     */
    private String endpoint = "http://127.0.0.1:9200";

    /**
     * 可选多节点集群地址列表（支持轮询与故障自动切换；留空时回落至 {@link #endpoint}）。
     */
    private List<String> endpoints = new ArrayList<>();

    /**
     * HTTP 鉴权模式：{@code NONE} / {@code BASIC} / {@code API_KEY} / {@code BEARER}（默认 {@code NONE}）。
     */
    private EsLogStoreConfig.AuthMode authMode = EsLogStoreConfig.AuthMode.NONE;

    /**
     * {@code BASIC} 鉴权用户名。
     */
    private String username;

    /**
     * {@code BASIC} 鉴权密码。
     */
    private String password;

    /**
     * {@code API_KEY} 鉴权已编码密钥（优先于 {@link #apiKeyId}/{@link #apiKeySecret}）。
     */
    private String apiKey;

    /**
     * {@code API_KEY} 鉴权密钥 ID（与 {@link #apiKeySecret} 成对使用，自动 Base64 编码）。
     */
    private String apiKeyId;

    /**
     * {@code API_KEY} 鉴权密钥 Secret（与 {@link #apiKeyId} 成对使用）。
     */
    private String apiKeySecret;

    /**
     * {@code BEARER} 鉴权访问令牌。
     */
    private String bearerToken;

    /**
     * 日志索引前缀（默认 {@code ateng-job-logs}）。
     */
    private String indexPrefix = "ateng-job-logs";

    /**
     * 索引滚动策略：{@code DAILY}（按 UTC 日切分）或 {@code NONE}（固定索引/别名，默认 {@code DAILY}）。
     */
    private EsLogStoreConfig.IndexRolloverMode indexRolloverMode = EsLogStoreConfig.IndexRolloverMode.DAILY;

    /**
     * 是否在首次刷写前自动幂等初始化 {@code _index_template}（默认 {@code true}）。
     */
    private boolean autoCreateTemplate = true;

    /**
     * 自定义索引模板名称（留空时默认 {@code <indexPrefix>-template}）。
     */
    private String templateName;

    /**
     * 模板默认主分片数（默认 {@code 1}）。
     */
    private int numberOfShards = 1;

    /**
     * 模板默认副本分片数（默认 {@code 0}）。
     */
    private int numberOfReplicas = 0;

    /**
     * 无法解析执行元数据时兜底写入的 {@code worker_group}（默认 {@code default}）。
     */
    private String defaultWorkerGroup = "default";

    /**
     * {@code _bulk} 请求体是否启用 GZIP 压缩（默认 {@code true}）。
     */
    private boolean gzipEnabled = true;

    /**
     * {@code _bulk} 刷写时是否附带 {@code refresh=wait_for} 提升近实时可见性（默认 {@code true}）。
     */
    private boolean refreshOnFlush = true;

    /**
     * 异步批刷有界内存队列容量（默认 {@code 10000}）。
     */
    private int queueCapacity = 10000;

    /**
     * 单次 {@code _bulk} 最大文档批大小（默认 {@code 500}）。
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
     * {@code _bulk} 遇 429/5xx 或网络异常时的最大重试次数（默认 {@code 3}）。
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
     * 单次 {@code _search} 内部拉取批大小上限（默认 {@code 1000}）。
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

    public EsLogStoreConfig.AuthMode getAuthMode() {
        return authMode;
    }

    public void setAuthMode(EsLogStoreConfig.AuthMode authMode) {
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

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getApiKeyId() {
        return apiKeyId;
    }

    public void setApiKeyId(String apiKeyId) {
        this.apiKeyId = apiKeyId;
    }

    public String getApiKeySecret() {
        return apiKeySecret;
    }

    public void setApiKeySecret(String apiKeySecret) {
        this.apiKeySecret = apiKeySecret;
    }

    public String getBearerToken() {
        return bearerToken;
    }

    public void setBearerToken(String bearerToken) {
        this.bearerToken = bearerToken;
    }

    public String getIndexPrefix() {
        return indexPrefix;
    }

    public void setIndexPrefix(String indexPrefix) {
        this.indexPrefix = indexPrefix;
    }

    public EsLogStoreConfig.IndexRolloverMode getIndexRolloverMode() {
        return indexRolloverMode;
    }

    public void setIndexRolloverMode(EsLogStoreConfig.IndexRolloverMode indexRolloverMode) {
        this.indexRolloverMode = indexRolloverMode;
    }

    public boolean isAutoCreateTemplate() {
        return autoCreateTemplate;
    }

    public void setAutoCreateTemplate(boolean autoCreateTemplate) {
        this.autoCreateTemplate = autoCreateTemplate;
    }

    public String getTemplateName() {
        return templateName;
    }

    public void setTemplateName(String templateName) {
        this.templateName = templateName;
    }

    public int getNumberOfShards() {
        return numberOfShards;
    }

    public void setNumberOfShards(int numberOfShards) {
        this.numberOfShards = numberOfShards;
    }

    public int getNumberOfReplicas() {
        return numberOfReplicas;
    }

    public void setNumberOfReplicas(int numberOfReplicas) {
        this.numberOfReplicas = numberOfReplicas;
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

    public boolean isRefreshOnFlush() {
        return refreshOnFlush;
    }

    public void setRefreshOnFlush(boolean refreshOnFlush) {
        this.refreshOnFlush = refreshOnFlush;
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
     * 转换为不可变核心 {@link EsLogStoreConfig}。
     */
    public EsLogStoreConfig toConfig(boolean globalVirtualThreads, SSLContext customSslContext) {
        EsLogStoreConfig.Builder builder = EsLogStoreConfig.builder()
                .authMode(authMode)
                .username(username)
                .password(password)
                .apiKey(apiKey)
                .apiKeyId(apiKeyId)
                .apiKeySecret(apiKeySecret)
                .bearerToken(bearerToken)
                .sslContext(customSslContext)
                .indexPrefix(indexPrefix)
                .indexRolloverMode(indexRolloverMode)
                .autoCreateTemplate(autoCreateTemplate)
                .templateName(templateName)
                .numberOfShards(numberOfShards)
                .numberOfReplicas(numberOfReplicas)
                .defaultWorkerGroup(defaultWorkerGroup)
                .gzipEnabled(gzipEnabled)
                .refreshOnFlush(refreshOnFlush)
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
