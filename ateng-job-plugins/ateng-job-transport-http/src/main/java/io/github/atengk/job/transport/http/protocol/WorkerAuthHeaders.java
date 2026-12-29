package io.github.atengk.job.transport.http.protocol;

/**
 * {@code /internal/worker/*} 机器鉴权、幂等与内容压缩 HTTP 请求头常量。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerAuthHeaders {

    public static final String AUTHORIZATION = "Authorization";
    public static final String BEARER_PREFIX = "Bearer ";
    public static final String TIMESTAMP = "X-Ateng-Worker-Timestamp";
    public static final String NONCE = "X-Ateng-Worker-Nonce";
    public static final String WORKER_GROUP = "X-Ateng-Worker-Group";
    public static final String SIGNATURE = "X-Ateng-Worker-Signature";
    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    public static final String CONTENT_ENCODING = "Content-Encoding";
    public static final String GZIP_ENCODING = "gzip";

    private WorkerAuthHeaders() {
    }
}
