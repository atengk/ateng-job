package io.github.atengk.job.admin.dto;

/**
 * SSE {@code event: heartbeat} 保活帧负载（默认每 15s 发送一次，不含 {@code id:} 字段）。
 *
 * @param ts 服务端当前 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-28
 */
public record ExecutionLogHeartbeatEvent(
        long ts
) {
}
