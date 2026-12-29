package io.github.atengk.job.plugin.log.s3.spring;

import io.github.atengk.job.plugin.log.s3.S3LogStoreConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * S3 / MinIO 纯 JDK 零 SDK 热缓冷归日志存储插件 Spring Boot 配置属性（前缀 {@code ateng.job.log.s3}）。
 *
 * <p>默认关闭（{@code enabled=false}），须显式开启后才在 {@code AtengJobAutoConfiguration}
 * 之前接管 {@code JobLogStore} 与 {@code RetentionStore}，并注册终态异步冷归档旁路监听器。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ConfigurationProperties(prefix = "ateng.job.log.s3")
public class AtengJobS3LogProperties {

    /**
     * 是否启用 S3 / MinIO 热缓冷归日志存储插件（默认关闭，按需显式开启）。
     */
    private boolean enabled = false;

    /**
     * S3 / MinIO / 阿里云 OSS / 腾讯云 COS / 华为云 OBS 兼容端点地址（不含内嵌凭据）。
     */
    private String endpoint = S3LogStoreConfig.DEFAULT_ENDPOINT;

    /**
     * 对象存储区域标识（AWS SigV4 签名用，默认 {@code us-east-1}）。
     */
    private String region = S3LogStoreConfig.DEFAULT_REGION;

    /**
     * 目标存储桶名称（启用插件时必填，3..63 位小写字母/数字/连字符/点号）。
     */
    private String bucket;

    /**
     * 可选对象键全局前缀（留空时对象路径从 {@code tenants/...} 起始）。
     */
    private String keyPrefix = "";

    /**
     * S3 访问密钥 ID（Access Key）。
     */
    private String accessKey;

    /**
     * S3 访问密钥秘钥（Secret Key）。
     */
    private String secretKey;

    /**
     * 可选 STS 临时安全令牌（{@code x-amz-security-token}）。
     */
    private String sessionToken;

    /**
     * S3 寻址模式：{@code PATH_STYLE}（默认，适配 MinIO 与自建对象存储）或 {@code VIRTUAL_HOSTED_STYLE}（公有云对象存储）。
     */
    private S3LogStoreConfig.AddressingStyle addressingStyle = S3LogStoreConfig.AddressingStyle.PATH_STYLE;

    /**
     * HTTP 建连超时（默认 5s）。
     */
    private Duration connectTimeout = S3LogStoreConfig.DEFAULT_CONNECT_TIMEOUT;

    /**
     * 单次 S3 请求超时（默认 30s）。
     */
    private Duration requestTimeout = S3LogStoreConfig.DEFAULT_REQUEST_TIMEOUT;

    /**
     * S3 请求遭遇网络抖动、408、429 或 5xx 时的最大重试次数（0..10，默认 3）。
     */
    private int maxRetries = S3LogStoreConfig.DEFAULT_MAX_RETRIES;

    /**
     * 重试指数退避初始间隔（默认 100ms）。
     */
    private Duration retryInitialBackoff = S3LogStoreConfig.DEFAULT_RETRY_INITIAL_BACKOFF;

    /**
     * 单次 {@code JobExecution} 日志行数软上限（默认 50,000）。
     */
    private int maxLinesPerExecution = S3LogStoreConfig.DEFAULT_MAX_LINES_PER_EXECUTION;

    /**
     * 实时 SSE 尾随热表轮询间隔（默认 500ms）。
     */
    private Duration tailPollInterval = S3LogStoreConfig.DEFAULT_TAIL_POLL_INTERVAL;

    /**
     * 实时尾随单批回调条目数上限（默认 200）。
     */
    private int tailBatchSize = S3LogStoreConfig.DEFAULT_TAIL_BATCH_SIZE;

    /**
     * 是否在执行进入终态时立即异步触发 S3 压缩归档（默认开启；关闭时仅依靠周期 Retention 扫表兜底补归）。
     */
    private boolean asyncArchiveEnabled = true;

    /**
     * 运行期热表分段归档阈值（默认 10,000 行；设为 0 表示关闭运行期分段，仅终态统一归档）。
     */
    private int segmentArchiveThreshold = S3LogStoreConfig.DEFAULT_SEGMENT_ARCHIVE_THRESHOLD;

    /**
     * 执行进入终态后的归档宽限期（默认 2s，保障在途 SSE 实时订阅平滑排空热表）。
     */
    private Duration archiveGracePeriod = S3LogStoreConfig.DEFAULT_ARCHIVE_GRACE_PERIOD;

    /**
     * 单轮周期 Retention 兜底扫表最多补归的终态执行实例数（1..500，默认 50）。
     */
    private int archiveBatchSize = S3LogStoreConfig.DEFAULT_ARCHIVE_BATCH_SIZE;

    /**
     * 后台异步归档工作线程数（1..16，默认 2）。
     */
    private int archiveWorkerThreads = S3LogStoreConfig.DEFAULT_ARCHIVE_WORKER_THREADS;

    /**
     * 首次归档前是否自动探测并创建目标存储桶（默认关闭，推荐生产由运维预先建桶并配置 Bucket Lifecycle）。
     */
    private boolean autoCreateBucket = false;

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

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public String getBucket() {
        return bucket;
    }

    public void setBucket(String bucket) {
        this.bucket = bucket;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public String getAccessKey() {
        return accessKey;
    }

    public void setAccessKey(String accessKey) {
        this.accessKey = accessKey;
    }

    public String getSecretKey() {
        return secretKey;
    }

    public void setSecretKey(String secretKey) {
        this.secretKey = secretKey;
    }

    public String getSessionToken() {
        return sessionToken;
    }

    public void setSessionToken(String sessionToken) {
        this.sessionToken = sessionToken;
    }

    public S3LogStoreConfig.AddressingStyle getAddressingStyle() {
        return addressingStyle;
    }

    public void setAddressingStyle(S3LogStoreConfig.AddressingStyle addressingStyle) {
        this.addressingStyle = addressingStyle;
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

    public int getTailBatchSize() {
        return tailBatchSize;
    }

    public void setTailBatchSize(int tailBatchSize) {
        this.tailBatchSize = tailBatchSize;
    }

    public boolean isAsyncArchiveEnabled() {
        return asyncArchiveEnabled;
    }

    public void setAsyncArchiveEnabled(boolean asyncArchiveEnabled) {
        this.asyncArchiveEnabled = asyncArchiveEnabled;
    }

    public int getSegmentArchiveThreshold() {
        return segmentArchiveThreshold;
    }

    public void setSegmentArchiveThreshold(int segmentArchiveThreshold) {
        this.segmentArchiveThreshold = segmentArchiveThreshold;
    }

    public Duration getArchiveGracePeriod() {
        return archiveGracePeriod;
    }

    public void setArchiveGracePeriod(Duration archiveGracePeriod) {
        this.archiveGracePeriod = archiveGracePeriod;
    }

    public int getArchiveBatchSize() {
        return archiveBatchSize;
    }

    public void setArchiveBatchSize(int archiveBatchSize) {
        this.archiveBatchSize = archiveBatchSize;
    }

    public int getArchiveWorkerThreads() {
        return archiveWorkerThreads;
    }

    public void setArchiveWorkerThreads(int archiveWorkerThreads) {
        this.archiveWorkerThreads = archiveWorkerThreads;
    }

    public boolean isAutoCreateBucket() {
        return autoCreateBucket;
    }

    public void setAutoCreateBucket(boolean autoCreateBucket) {
        this.autoCreateBucket = autoCreateBucket;
    }

    /**
     * 转换为不可变核心 {@link S3LogStoreConfig}。
     */
    public S3LogStoreConfig toConfig() {
        return S3LogStoreConfig.builder()
                .endpoint(endpoint)
                .region(region)
                .bucket(bucket)
                .keyPrefix(keyPrefix)
                .accessKey(accessKey)
                .secretKey(secretKey)
                .sessionToken(sessionToken)
                .addressingStyle(addressingStyle)
                .connectTimeout(connectTimeout)
                .requestTimeout(requestTimeout)
                .maxRetries(maxRetries)
                .retryInitialBackoff(retryInitialBackoff)
                .maxLinesPerExecution(maxLinesPerExecution)
                .tailPollInterval(tailPollInterval)
                .tailBatchSize(tailBatchSize)
                .asyncArchiveEnabled(asyncArchiveEnabled)
                .segmentArchiveThreshold(segmentArchiveThreshold)
                .archiveGracePeriod(archiveGracePeriod)
                .archiveBatchSize(archiveBatchSize)
                .archiveWorkerThreads(archiveWorkerThreads)
                .autoCreateBucket(autoCreateBucket)
                .build();
    }
}
