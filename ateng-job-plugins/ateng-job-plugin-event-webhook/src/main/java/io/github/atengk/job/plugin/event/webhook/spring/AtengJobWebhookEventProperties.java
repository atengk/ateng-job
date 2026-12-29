package io.github.atengk.job.plugin.event.webhook.spring;

import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.security.DnsResolver;
import io.github.atengk.job.core.security.SsrfPolicy;
import io.github.atengk.job.plugin.event.webhook.WebhookEventConfig;
import io.github.atengk.job.plugin.event.webhook.WebhookSignatureSigner;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 接缝四纯 JDK Webhook 旁路事件插件 Spring Boot 配置属性（前缀 {@code ateng.job.event.webhook}）。
 *
 * <p>默认关闭（{@code enabled=false}），按需显式开启后自动注册为 {@code ExecutionEventSink} Bean
 * 并由核心引擎聚合至 {@code CompositeExecutionEventSink}，与默认告警日志监听器并行工作、互不覆盖。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ConfigurationProperties(prefix = "ateng.job.event.webhook")
public class AtengJobWebhookEventProperties {

    /**
     * 是否启用 Webhook 旁路事件插件（默认关闭，按需显式开启）。
     */
    private boolean enabled = false;

    /**
     * 目标 Webhook 回调地址（仅允许 {@code http} / {@code https}，启用插件时必填）。
     */
    private String url;

    /**
     * HTTP 推送方法（仅允许 {@code POST} / {@code PUT}，默认 {@code POST}）。
     */
    private String method = WebhookEventConfig.DEFAULT_METHOD;

    /**
     * 附加静态自定义 HTTP 请求头（如租户标识、认证令牌等；严禁包含换行符或覆盖受限协议头）。
     */
    private Map<String, String> headers = new LinkedHashMap<>();

    /**
     * 可选 HMAC-SHA256 防篡改签名密钥；配置非空时自动附带 {@code signatureHeader} 请求头。
     */
    private String signingSecret;

    /**
     * HMAC-SHA256 签名头名称（默认 {@code X-Ateng-Job-Signature}）。
     */
    private String signatureHeader = WebhookSignatureSigner.DEFAULT_SIGNATURE_HEADER;

    /**
     * HTTP 建连超时（默认 5s）。
     */
    private Duration connectTimeout = WebhookEventConfig.DEFAULT_CONNECT_TIMEOUT;

    /**
     * 单次 HTTP 推送请求超时（默认 10s）。
     */
    private Duration requestTimeout = WebhookEventConfig.DEFAULT_REQUEST_TIMEOUT;

    /**
     * 允许跟随的 HTTP 重定向最大跳数（0..5，默认 0 禁止自动重定向；开启时逐跳执行防 SSRF 实时校验）。
     */
    private int maxRedirects = WebhookEventConfig.DEFAULT_MAX_REDIRECTS;

    /**
     * Webhook 独立防 SSRF 纵深护栏白名单策略（默认严格拦截回环、私有内网与云厂商元数据）。
     */
    private Ssrf ssrf = new Ssrf();

    /**
     * 允许推送的事件类型白名单（默认包含全部执行与三阶告警事件，可收窄为仅告警或终态事件）。
     */
    private Set<ExecutionEventType> includedEvents = new LinkedHashSet<>(AsyncEventDispatchConfig.ALL_EVENTS);

    /**
     * 异步有界内存队列容量上限（默认 1024，打满时非阻塞降级丢弃）。
     */
    private int queueCapacity = AsyncEventDispatchConfig.DEFAULT_QUEUE_CAPACITY;

    /**
     * 独立后台守护派发线程数（1..16，默认 1 保序派发）。
     */
    private int workerThreads = AsyncEventDispatchConfig.DEFAULT_WORKER_THREADS;

    /**
     * 是否优先使用 JDK 21+ 虚拟线程派发（未显式设置时自动继承 {@code ateng.job.virtual-threads}）。
     */
    private Boolean virtualThreads;

    /**
     * 单事件遭遇瞬时网络错误、408、429 或 5xx 时的最大退避重试次数（0..10，默认 3）。
     */
    private int maxRetries = AsyncEventDispatchConfig.DEFAULT_MAX_RETRIES;

    /**
     * 重试指数退避初始等待时间（默认 200ms）。
     */
    private Duration retryInitialBackoff = AsyncEventDispatchConfig.DEFAULT_RETRY_INITIAL_BACKOFF;

    /**
     * 重试指数退避最大封顶时间（默认 5s）。
     */
    private Duration retryMaxBackoff = AsyncEventDispatchConfig.DEFAULT_RETRY_MAX_BACKOFF;

    /**
     * 优雅停机最大排空等待时间（默认 5s）。
     */
    private Duration shutdownTimeout = AsyncEventDispatchConfig.DEFAULT_SHUTDOWN_TIMEOUT;

    /**
     * 队列满丢弃与投递失败告警日志的最小限频周期（默认 30s）。
     */
    private Duration errorLogInterval = AsyncEventDispatchConfig.DEFAULT_ERROR_LOG_INTERVAL;

    public WebhookEventConfig toConfig(boolean globalVirtualThreads, DnsResolver dnsResolver) {
        boolean effectiveVirtualThreads = virtualThreads != null ? virtualThreads : globalVirtualThreads;
        SsrfPolicy ssrfPolicy = SsrfPolicy.builder()
                .allowCidrs(ssrf.getAllowCidrs())
                .allowHosts(ssrf.getAllowHosts())
                .blockCloudMetadata(ssrf.isBlockCloudMetadata())
                .build();

        AsyncEventDispatchConfig dispatchConfig = AsyncEventDispatchConfig.builder()
                .queueCapacity(queueCapacity)
                .includedEvents(includedEvents)
                .workerThreads(workerThreads)
                .virtualThreads(effectiveVirtualThreads)
                .maxRetries(maxRetries)
                .retryInitialBackoff(retryInitialBackoff)
                .retryMaxBackoff(retryMaxBackoff)
                .shutdownTimeout(shutdownTimeout)
                .errorLogInterval(errorLogInterval)
                .build();

        return WebhookEventConfig.builder(url)
                .method(method)
                .headers(headers)
                .signingSecret(signingSecret)
                .signatureHeader(signatureHeader)
                .connectTimeout(connectTimeout)
                .requestTimeout(requestTimeout)
                .maxRedirects(maxRedirects)
                .ssrfPolicy(ssrfPolicy)
                .dnsResolver(dnsResolver != null ? dnsResolver : DnsResolver.systemDefault())
                .dispatchConfig(dispatchConfig)
                .build();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getMethod() {
        return method;
    }

    public void setMethod(String method) {
        this.method = method;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }

    public void setHeaders(Map<String, String> headers) {
        this.headers = headers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(headers);
    }

    public String getSigningSecret() {
        return signingSecret;
    }

    public void setSigningSecret(String signingSecret) {
        this.signingSecret = signingSecret;
    }

    public String getSignatureHeader() {
        return signatureHeader;
    }

    public void setSignatureHeader(String signatureHeader) {
        this.signatureHeader = signatureHeader;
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

    public int getMaxRedirects() {
        return maxRedirects;
    }

    public void setMaxRedirects(int maxRedirects) {
        this.maxRedirects = maxRedirects;
    }

    public Ssrf getSsrf() {
        return ssrf;
    }

    public void setSsrf(Ssrf ssrf) {
        this.ssrf = ssrf == null ? new Ssrf() : ssrf;
    }

    public Set<ExecutionEventType> getIncludedEvents() {
        return includedEvents;
    }

    public void setIncludedEvents(Set<ExecutionEventType> includedEvents) {
        this.includedEvents = includedEvents == null ? new LinkedHashSet<>() : new LinkedHashSet<>(includedEvents);
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    public int getWorkerThreads() {
        return workerThreads;
    }

    public void setWorkerThreads(int workerThreads) {
        this.workerThreads = workerThreads;
    }

    public Boolean getVirtualThreads() {
        return virtualThreads;
    }

    public void setVirtualThreads(Boolean virtualThreads) {
        this.virtualThreads = virtualThreads;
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

    public Duration getShutdownTimeout() {
        return shutdownTimeout;
    }

    public void setShutdownTimeout(Duration shutdownTimeout) {
        this.shutdownTimeout = shutdownTimeout;
    }

    public Duration getErrorLogInterval() {
        return errorLogInterval;
    }

    public void setErrorLogInterval(Duration errorLogInterval) {
        this.errorLogInterval = errorLogInterval;
    }

    /**
     * Webhook 独立防 SSRF 白名单子配置（与 {@code ateng.job.http-job.ssrf} 安全域隔离）。
     */
    public static class Ssrf {

        /**
         * 显式放行的受信任内网 CIDR 白名单（默认空列表）。
         */
        private List<String> allowCidrs = new ArrayList<>();

        /**
         * 显式放行的受信任主机名白名单（支持精确主机名或 {@code *.domain} 子域通配符，默认空列表）。
         */
        private List<String> allowHosts = new ArrayList<>();

        /**
         * 是否硬拦截云厂商元数据地址（默认 {@code true}，优先级高于所有白名单）。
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
}
