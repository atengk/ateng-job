package io.github.atengk.job.worker.spring.observability;

import io.github.atengk.job.core.spi.JobObservationListener;
import org.slf4j.MDC;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * W3C {@code traceparent} 校验、MDC 提取与 Worker 线程作用域恢复工具。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerW3cTraceContextSupport {

    public static final String MDC_TRACEPARENT = "traceparent";
    public static final String MDC_TRACE_ID = "traceId";
    public static final String MDC_SPAN_ID = "spanId";

    private static final Pattern TRACEPARENT_PATTERN =
            Pattern.compile("^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$");
    private static final String ZERO_TRACE_ID = "0".repeat(32);
    private static final String ZERO_SPAN_ID = "0".repeat(16);

    private WorkerW3cTraceContextSupport() {
    }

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

    public static String format(String traceId, String spanId, boolean sampled) {
        if (traceId == null || spanId == null) {
            return null;
        }
        String candidate = "00-" + traceId.toLowerCase(Locale.ROOT)
                + "-" + spanId.toLowerCase(Locale.ROOT)
                + "-" + (sampled ? "01" : "00");
        return isValid(candidate) ? candidate : null;
    }

    public static String extractFromMdc() {
        String direct = MDC.get(MDC_TRACEPARENT);
        if (isValid(direct)) {
            return direct;
        }
        return format(MDC.get(MDC_TRACE_ID), MDC.get(MDC_SPAN_ID), true);
    }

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
