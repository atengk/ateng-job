package io.github.atengk.job.core.model;

/**
 * 调度器错过计划触发窗口时的漏跑补偿策略。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public enum MisfirePolicy {
    IGNORE,
    FIRE_ONCE
}
