package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * 跨 {@code JobExecution} 全文日志检索单条命中结果。
 *
 * @param executionId   命中的执行实例 ID
 * @param tenantId      所属租户隔离域标识
 * @param definitionKey 所属任务定义键，可为空
 * @param workerGroup   所属工作组名称，可为空
 * @param attempt       1-based 执行尝试序号
 * @param seq           单次尝试内递增日志行号
 * @param level         日志级别
 * @param loggedAt      日志产生 UTC 毫秒时间戳
 * @param message       结构化日志正文
 * @author Ateng
 * @since 2026-12-30
 */
public record LogSearchHit(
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

    public LogSearchHit {
        Objects.requireNonNull(executionId, "executionId 不能为空");
        Objects.requireNonNull(tenantId, "tenantId 不能为空");
        Objects.requireNonNull(level, "level 不能为空");
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt 必须大于等于 1");
        }
        if (seq < 1L) {
            throw new IllegalArgumentException("seq 必须大于等于 1");
        }
        message = message == null ? "" : message;
    }
}
