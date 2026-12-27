package io.github.atengk.job.core.model;

/**
 * {@code JobExecution} 实例产生来源。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public enum TriggerSource {
    SCHEDULED,
    MANUAL,
    ONE_SHOT,
    RERUN
}
