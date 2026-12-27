package io.github.atengk.job.core.model;

/**
 * 同一 {@code JobDefinition} 触发重叠时的并发裁决策略。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public enum OverlappingPolicy {
    SKIP,
    QUEUE,
    CONCURRENT,
    CANCEL_PREVIOUS;

    /**
     * 计算当前重叠策略下允许的同时在跑执行上限。
     *
     * <p>{@link #SKIP}、{@link #QUEUE} 与 {@link #CANCEL_PREVIOUS} 严格保证单定义零并发重叠（返回 {@code 1}）；
     * {@link #CONCURRENT} 返回 {@code Math.max(0, maxConcurrency)}（{@code 0} 表示不限）。</p>
     *
     * @param maxConcurrency 定义配置的并发上限
     * @return 生效的并发配额上限（{@code 0} 表示定义级不限）
     */
    public int effectiveConcurrencyLimit(int maxConcurrency) {
        return this == CONCURRENT ? Math.max(0, maxConcurrency) : 1;
    }
}
