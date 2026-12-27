package io.github.atengk.job.core.model;

/**
 * {@code JobDefinition} 触发计划类型。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public enum TriggerType {
    CRON,
    FIXED_RATE,
    FIXED_DELAY,
    MANUAL,
    ONE_SHOT
}
