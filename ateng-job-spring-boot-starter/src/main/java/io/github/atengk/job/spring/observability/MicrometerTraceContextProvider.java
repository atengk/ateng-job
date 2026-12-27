package io.github.atengk.job.spring.observability;

import io.github.atengk.job.core.spi.TraceContextProvider;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;

/**
 * 联动 {@code micrometer-tracing} {@link Tracer} 的 W3C {@code traceparent} 提取实现（可选软依赖）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class MicrometerTraceContextProvider implements TraceContextProvider {

    private final Tracer tracer;

    public MicrometerTraceContextProvider(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public String currentTraceParent() {
        if (tracer != null) {
            Span span = tracer.currentSpan();
            if (span != null) {
                TraceContext ctx = span.context();
                String formatted = W3cTraceContextSupport.format(
                        ctx.traceId(), ctx.spanId(), Boolean.TRUE.equals(ctx.sampled()));
                if (formatted != null) {
                    return formatted;
                }
            }
        }
        return W3cTraceContextSupport.extractFromMdc();
    }
}
