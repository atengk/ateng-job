package io.github.atengk.job.core.spi;

/**
 * 分布式链路上下文提取 SPI（W3C {@code traceparent}），用于入队时捕获并异步透传至 Worker 执行线程。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@FunctionalInterface
public interface TraceContextProvider {

    /**
     * 提取当前线程对应的 W3C {@code traceparent} 字符串（格式 {@code 00-<32hex>-<16hex>-<2hex>}）。
     *
     * @return 当前链路标识；无活跃链路时返回 {@code null}
     */
    String currentTraceParent();

    /**
     * 返回无链路追踪上下文时的空实现。
     *
     * @return 空提取器
     */
    static TraceContextProvider noop() {
        return () -> null;
    }
}
