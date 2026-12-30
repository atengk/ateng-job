package io.github.atengk.job.core.model;

/**
 * {@code WorkflowDefinition} 与 {@code WorkflowDag} 缺省策略与安全护栏常量。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class WorkflowDefaults {

    /** 单张 {@code WorkflowDag} 默认最大节点数上限（见 ADR-0012）。 */
    public static final int DEFAULT_MAX_NODES = 200;

    /** {@code DELAY} 节点单次挂起最大允许延迟毫秒数（366 天）。 */
    public static final long MAX_DELAY_MS = 366L * 24L * 3600L * 1000L;

    /** 默认并发防重叠裁决策略。 */
    public static final OverlappingPolicy DEFAULT_OVERLAPPING_POLICY = JobDefinitionDefaults.DEFAULT_OVERLAPPING_POLICY;

    /** 默认漏跑补偿策略。 */
    public static final MisfirePolicy DEFAULT_MISFIRE_POLICY = JobDefinitionDefaults.DEFAULT_MISFIRE_POLICY;

    /** 默认漏跑判定阈值（毫秒）。 */
    public static final long DEFAULT_MISFIRE_THRESHOLD_MS = JobDefinitionDefaults.DEFAULT_MISFIRE_THRESHOLD_MS;

    /** 默认工作流失败收敛策略。 */
    public static final WorkflowFailurePolicy DEFAULT_FAILURE_POLICY = WorkflowFailurePolicy.FAIL_FAST;

    /** 默认节点入度汇聚策略。 */
    public static final WorkflowJoinPolicy DEFAULT_JOIN_POLICY = WorkflowJoinPolicy.ALL_SUCCESS;

    /** 默认条件节点命中模式。 */
    public static final ConditionMatchMode DEFAULT_CONDITION_MATCH_MODE = ConditionMatchMode.FIRST_MATCH;

    /** 默认工作流告警连续失败阈值。 */
    public static final int DEFAULT_ALERT_FAILURE_THRESHOLD = JobDefinitionDefaults.DEFAULT_ALERT_FAILURE_THRESHOLD;

    /** 默认工作流告警冷却窗口（毫秒）。 */
    public static final long DEFAULT_ALERT_COOLDOWN_MS = JobDefinitionDefaults.DEFAULT_ALERT_COOLDOWN_MS;

    /** 单个 {@code WorkflowDefinition} 默认保留的最新审计修订版本数上限（见 ADR-0012）。 */
    public static final int DEFAULT_REVISION_RETENTION_COUNT = 100;

    private WorkflowDefaults() {
    }
}
