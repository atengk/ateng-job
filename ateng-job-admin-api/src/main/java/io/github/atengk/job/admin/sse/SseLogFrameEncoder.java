package io.github.atengk.job.admin.sse;

import io.github.atengk.job.admin.dto.ExecutionLogEndEvent;
import io.github.atengk.job.admin.dto.ExecutionLogHeartbeatEvent;
import io.github.atengk.job.admin.dto.ExecutionLogItemResponse;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.util.List;
import java.util.Objects;

/**
 * 标准 SSE（{@code text/event-stream}）日志帧编码器。
 *
 * <p>严格只输出 {@code log}、{@code heartbeat} 与 {@code end} 三类事件：仅 {@code event: log}
 * 携带 {@code id: <attempt>:<seq>}，心跳与终态收口帧不写 {@code id:}，防止覆盖客户端断点。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class SseLogFrameEncoder {

    public static final String EVENT_LOG = "log";
    public static final String EVENT_HEARTBEAT = "heartbeat";
    public static final String EVENT_END = "end";

    private final JobJsonCodec jsonCodec;

    public SseLogFrameEncoder(JobJsonCodec jsonCodec) {
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
    }

    /**
     * 编码单条 {@code event: log} 帧。
     */
    public String encodeLog(ExecutionLogEntry entry) {
        Objects.requireNonNull(entry, "entry 不能为空");
        StringBuilder sb = new StringBuilder(160);
        appendLogFrame(sb, entry);
        return sb.toString();
    }

    /**
     * 将一批日志编码为连续的独立 {@code event: log} 帧，确保每条日志拥有独立断点 ID。
     */
    public String encodeLogBatch(List<ExecutionLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(entries.size() * 128);
        for (ExecutionLogEntry entry : entries) {
            appendLogFrame(sb, entry);
        }
        return sb.toString();
    }

    /**
     * 编码 {@code event: heartbeat} 保活帧（不含 {@code id:}）。
     */
    public String encodeHeartbeat(long timestampMs) {
        String json = jsonCodec.toJson(new ExecutionLogHeartbeatEvent(timestampMs));
        return encodeFrame(null, EVENT_HEARTBEAT, json);
    }

    /**
     * 编码 {@code event: end} 终态收口帧（不含 {@code id:}）。
     */
    public String encodeEnd(String executionId, JobExecutionStatus status, int lastAttempt, long lastSeq) {
        String json = jsonCodec.toJson(new ExecutionLogEndEvent(executionId, status, lastAttempt, lastSeq));
        return encodeFrame(null, EVENT_END, json);
    }

    private void appendLogFrame(StringBuilder sb, ExecutionLogEntry entry) {
        String json = jsonCodec.toJson(ExecutionLogItemResponse.from(entry));
        appendFrame(sb, ExecutionLogCursor.format(entry.attempt(), entry.seq()), EVENT_LOG, json);
    }

    private static String encodeFrame(String id, String event, String jsonPayload) {
        StringBuilder sb = new StringBuilder(jsonPayload.length() + 48);
        appendFrame(sb, id, event, jsonPayload);
        return sb.toString();
    }

    private static void appendFrame(StringBuilder sb, String id, String event, String payload) {
        if (id != null) {
            sb.append("id: ").append(id).append('\n');
        }
        sb.append("event: ").append(event).append('\n');
        // 防御性拆分 JSON 中可能存在的裸换行符，严守 WHATWG SSE data 行边界
        sb.append("data: ");
        int len = payload.length();
        for (int i = 0; i < len; i++) {
            char c = payload.charAt(i);
            if (c == '\r') {
                if (i + 1 < len && payload.charAt(i + 1) == '\n') {
                    i++;
                }
                sb.append("\ndata: ");
            } else if (c == '\n') {
                sb.append("\ndata: ");
            } else {
                sb.append(c);
            }
        }
        sb.append("\n\n");
    }
}
