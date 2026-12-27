package io.github.atengk.job.spring.observability;

import io.github.atengk.job.core.spi.JobObservationListener;
import org.slf4j.MDC;

import java.util.regex.Pattern;

/**
 * W3C {@code traceparent} 校验、MDC 提取与 Worker 线程作用域恢复工具。
 *
 * <p>格式严格遵守 W3C Trace Context 规范：{@code 00-<32位小写hex>-<16位小写hex>-<2位小写hex>}，
 * 拒绝全零 {@code traceId} 或 {@code spanId}。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class W3cTraceContextSupport {

    public static final String MDC_TRACEPARENT = "traceparent";
    public static final String MDC_TRACE_ID = "traceId";
    public static final String MDC_SPAN_ID = "spanId";

    private static final Pattern TRACEPARENT_PATTERN =
            Pattern.compile("^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$");
    private static final String ZERO_TRACE_ID = "0".repeat(32);
    private static final String ZERO_SPAN_ID = "0".repeat(16);

    private W3cTraceContextSupport() {
    }

    /**
     * 校验字符串是否为合法非零 W3C {@code traceparent}。
     *
     * @param traceParent 待校验文本
     * @return 合法返回 {@code true}
     */
    public static boolean isValid(String traceParent) {
        if (traceParent == null || traceParent.length() != 55) {
            return false;
        }
        var matcher = TRACEPARENT_PATTERN.matcher(traceParent);
        if (!matcher.matches()) {
            return false;
        }
        return !ZERO_TRACE_ID.equals(matcher.group(1)) && !ZERO_SPAN_ID.equals(matcher.group(2));
    }

    /**
     * 从 {@code traceId} 与 {@code spanId} 组装 W3C {@code traceparent}。
     *
     * @param traceId 32 位小写十六进制链路 ID
     * @param spanId  16 位小写十六进制 Span ID
     * @param sampled 是否采样
     * @return 合法 {@code traceparent} 或 {@code null}
     */
    public static String format(String traceId, String spanId, boolean sampled) {
        if (traceId == null || spanId == null) {
            return null;
        }
        String candidate = "00-" + traceId.toLowerCase(java.util.Locale.ROOT)
                + "-" + spanId.toLowerCase(java.util.Locale.ROOT)
                + "-" + (sampled ? "01" : "00");
        return isValid(candidate) ? candidate : null;
    }

    /**
     * 从当前线程 SLF4J MDC 提取 W3C {@code traceparent}（支持直接读取或由 {@code traceId}/{@code spanId} 拼装）。
     *
     * @return 合法 {@code traceparent} 或 {@code null}
     */
    public static String extractFromMdc() {
        String direct = MDC.get(MDC_TRACEPARENT);
        if (isValid(direct)) {
            return direct;
        }
        return format(MDC.get(MDC_TRACE_ID), MDC.get(MDC_SPAN_ID), true);
    }

    /**
     * 在执行线程 MDC 中临时绑定 {@code traceparent}、{@code traceId} 与 {@code spanId}，并在关闭时严格还原。
     *
     * @param traceParent 合法 W3C {@code traceparent}
     * @return 作用域关闭句柄
     */
    public static JobObservationListener.ExecutionScope bindMdc(String traceParent) {
        if (!isValid(traceParent)) {
            return JobObservationListener.ExecutionScope.NOOP;
        }
        String[] parts = traceParent.split("-");
        String prevTraceParent = MDC.get(MDC_TRACEPARENT);
        String prevTraceId = MDC.get(MDC_TRACE_ID);
        String prevSpanId = MDC.get(MDC_SPAN_ID);

        MDC.put(MDC_TRACEPARENT, traceParent);
        MDC.put(MDC_TRACE_ID, parts[1]);
        MDC.put(MDC_SPAN_ID, parts[2]);

        return () -> {
            restore(MDC_TRACEPARENT, prevTraceParent);
            restore(MDC_TRACE_ID, prevTraceId);
            restore(MDC_SPAN_ID, prevSpanId);
        };
    }

    private static void restore(String key, String previousValue) {
        if (previousValue == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previousValue);
        }
    }
}
