package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.ExecutionLogEntry;

import java.util.List;

/**
 * {@code POST /internal/worker/logs} 批量结构化日志上报请求载荷（支持 {@code Content-Encoding: gzip}）。
 *
 * @param nodeId      上报节点 ID
 * @param workerGroup 日志所属工作组
 * @param entries     待追加的结构化执行日志条目
 * @author Ateng
 * @since 2026-12-29
 */
public record AppendLogsPayload(
        String nodeId,
        String workerGroup,
        List<ExecutionLogEntry> entries
) {
    public AppendLogsPayload {
        entries = entries == null ? List.of() : List.copyOf(entries);
    }
}
