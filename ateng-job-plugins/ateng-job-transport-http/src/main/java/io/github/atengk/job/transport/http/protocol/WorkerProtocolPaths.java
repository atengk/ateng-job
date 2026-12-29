package io.github.atengk.job.transport.http.protocol;

/**
 * {@code /internal/worker/*} 跨库机器通信 HTTP 端点路径常量，与控制台 {@code /ateng-job/api/v1/*} 彻底物理隔离。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerProtocolPaths {

    public static final String BASE_PATH = "/internal/worker";
    public static final String HANDLERS_REGISTER = BASE_PATH + "/handlers/register";
    public static final String CLAIM = BASE_PATH + "/claim";
    public static final String HEARTBEAT = BASE_PATH + "/heartbeat";
    public static final String LOGS = BASE_PATH + "/logs";
    public static final String COMPLETE = BASE_PATH + "/complete";
    public static final String RETRY = BASE_PATH + "/retry";
    public static final String NODE_HEARTBEAT = BASE_PATH + "/node/heartbeat";
    public static final String NODE_DEREGISTER = BASE_PATH + "/node/deregister";

    private WorkerProtocolPaths() {
    }
}
