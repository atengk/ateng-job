package io.github.atengk.job.server.worker;

/**
 * {@code ateng-job-server} 跨库机器协议端点（{@code /internal/worker/**}）控制器标记接口，
 * 用于隔离 JSON 序列化与宿主全局 {@code ObjectMapper} 定制（不实现 {@code AdminApiControllerMarker}，
 * 保持与控制台 OpenAPI 及人机异常切面物理隔离）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
public interface WorkerInternalControllerMarker {
}
