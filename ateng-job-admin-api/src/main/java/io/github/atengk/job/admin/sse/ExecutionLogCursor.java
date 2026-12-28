package io.github.atengk.job.admin.sse;

import io.github.atengk.job.admin.exception.AdminBadRequestException;

import java.util.regex.Pattern;

/**
 * SSE 实时日志流断点续传游标，对应 {@code Last-Event-ID} 请求头格式 {@code <attempt>:<seq>}。
 *
 * @param attempt 1-based 尝试序号（必须 {@code >= 1}）
 * @param seq     同一尝试内已接收的最后行序号（必须 {@code >= 0}，{@code 0} 表示从首行开始）
 * @author Ateng
 * @since 2026-12-28
 */
public record ExecutionLogCursor(int attempt, long seq) {

    /**
     * 缺省起始游标：从第 1 次尝试的第 1 行日志之前开始推送。
     */
    public static final ExecutionLogCursor INITIAL = new ExecutionLogCursor(1, 0L);

    /**
     * 严格约束正整数 attempt 与非负整数 seq（拒绝 {@code +} 号与前导零）。
     */
    private static final Pattern CURSOR_PATTERN = Pattern.compile("^[1-9][0-9]*:(?:0|[1-9][0-9]*)$");

    public ExecutionLogCursor {
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt 必须大于等于 1");
        }
        if (seq < 0L) {
            throw new IllegalArgumentException("seq 不能为负数");
        }
    }

    /**
     * 解析 HTTP {@code Last-Event-ID} 请求头（仅接受 {@code <attempt>:<seq>}）。
     *
     * @param rawLastEventId 原始请求头值；为空或全空白时返回 {@link #INITIAL}
     * @return 解析后的游标对象
     * @throws AdminBadRequestException 格式或数值范围非法时抛出（错误码 {@code INVALID_LAST_EVENT_ID}）
     */
    public static ExecutionLogCursor parse(String rawLastEventId) {
        if (rawLastEventId == null || rawLastEventId.isBlank()) {
            return INITIAL;
        }
        String trimmed = rawLastEventId.trim();
        if (!CURSOR_PATTERN.matcher(trimmed).matches()) {
            throw invalidCursor(trimmed);
        }
        int colonIdx = trimmed.indexOf(':');
        String attemptPart = trimmed.substring(0, colonIdx);
        String seqPart = trimmed.substring(colonIdx + 1);
        int attempt;
        long seq;
        try {
            attempt = Integer.parseInt(attemptPart);
            seq = Long.parseLong(seqPart);
        } catch (NumberFormatException ex) {
            throw invalidCursor(trimmed);
        }
        if (attempt < 1 || seq < 0L) {
            throw invalidCursor(trimmed);
        }
        return new ExecutionLogCursor(attempt, seq);
    }

    /**
     * 格式化为 {@code <attempt>:<seq>}。
     */
    public String format() {
        return format(attempt, seq);
    }

    /**
     * 按 {@code <attempt>:<seq>} 拼接 SSE 事件 ID。
     */
    public static String format(int attempt, long seq) {
        return attempt + ":" + seq;
    }

    private static AdminBadRequestException invalidCursor(String raw) {
        return new AdminBadRequestException(
                "INVALID_LAST_EVENT_ID",
                "Last-Event-ID 必须符合 <attempt>:<seq> 格式且 attempt>=1、seq>=0: " + raw
        );
    }
}
