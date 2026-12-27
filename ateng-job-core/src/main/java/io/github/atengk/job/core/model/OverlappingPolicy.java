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
    CANCEL_PREVIOUS
}
