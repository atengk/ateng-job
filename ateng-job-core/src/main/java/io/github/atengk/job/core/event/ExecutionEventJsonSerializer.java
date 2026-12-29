package io.github.atengk.job.core.event;

import io.github.atengk.job.core.model.ExecutionEvent;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 纯 JDK 17 确定性 {@link ExecutionEvent} JSON 序列化器（零第三方 JSON 库依赖）。
 *
 * <p>严格按 {@link ExecutionEvent} 全部 13 个规范字段名序列化为紧凑 UTF-8 JSON 对象，
 * 遵守 RFC 8259 字符串转义规范，确保下游消费者无论使用 Jackson {@code ObjectMapper}
 * 还是内核 {@code DefaultJobJsonCodec} 均可零配置完整反序列化为 {@link ExecutionEvent}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class ExecutionEventJsonSerializer {

    private ExecutionEventJsonSerializer() {
    }

    /**
     * 将 {@link ExecutionEvent} 序列化为确定性紧凑 JSON 字符串。
     *
     * @param event 领域事件（不能为空）
     * @return 标准 JSON 字符串
     */
    public static String toJson(ExecutionEvent event) {
        Objects.requireNonNull(event, "event 不能为空");
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        appendStringField(sb, "type", event.type() == null ? null : event.type().name(), true);
        appendStringField(sb, "executionId", event.executionId(), false);
        appendStringField(sb, "tenantId", event.tenantId(), false);
        appendStringField(sb, "definitionKey", event.definitionKey(), false);
        appendStringField(sb, "workerGroup", event.workerGroup(), false);
        appendStringField(sb, "handlerName", event.handlerName(), false);
        appendNumberField(sb, "attempt", event.attempt());
        appendNumberField(sb, "occurredAt", event.occurredAt());
        appendStringField(sb, "summary", event.summary(), false);
        appendStringField(sb, "errorCode", event.errorCode(), false);
        appendStringField(sb, "errorMessage", event.errorMessage(), false);
        appendNumberField(sb, "consecutiveFailures", event.consecutiveFailures());
        appendNumberField(sb, "suppressedAlertCount", event.suppressedAlertCount());
        sb.append('}');
        return sb.toString();
    }

    /**
     * 将 {@link ExecutionEvent} 序列化为 UTF-8 编码 JSON 字节数组。
     *
     * @param event 领域事件（不能为空）
     * @return UTF-8 JSON 字节数组
     */
    public static byte[] toUtf8Bytes(ExecutionEvent event) {
        return toJson(event).getBytes(StandardCharsets.UTF_8);
    }

    private static void appendStringField(StringBuilder sb, String name, String value, boolean first) {
        if (!first) {
            sb.append(',');
        }
        sb.append('"').append(name).append("\":");
        if (value == null) {
            sb.append("null");
        } else {
            appendEscapedString(sb, value);
        }
    }

    private static void appendNumberField(StringBuilder sb, String name, long value) {
        sb.append(",\"").append(name).append("\":").append(value);
    }

    private static void appendEscapedString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        sb.append('"');
    }
}
