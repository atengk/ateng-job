package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.LogSearchHit;

/**
 * 跨 {@code JobExecution} 全局全文日志检索单条命中视图（含跳转定位所需执行与行号坐标）。
 *
 * @param executionId   命中的执行实例 ID
 * @param tenantId      所属租户隔离域标识
 * @param definitionKey 所属任务定义键，可为空
 * @param workerGroup   所属工作组名称，可为空
 * @param attempt       1-based 执行尝试序号
 * @param seq           单次尝试内递增日志行号（1-based）
 * @param level         日志级别
 * @param loggedAt      日志产生 UTC 毫秒时间戳
 * @param message       结构化日志正文
 * @author Ateng
 * @since 2026-12-31
 */
public record LogSearchHitResponse(
        String executionId,
        String tenantId,
        String definitionKey,
        String workerGroup,
        int attempt,
        long seq,
        LogLevel level,
        long loggedAt,
        String message
) {

    public static LogSearchHitResponse from(LogSearchHit hit) {
        return new LogSearchHitResponse(
                hit.executionId(),
                hit.tenantId(),
                hit.definitionKey(),
                hit.workerGroup(),
                hit.attempt(),
                hit.seq(),
                hit.level(),
                hit.loggedAt(),
                hit.message() == null ? "" : hit.message()
        );
    }
}
