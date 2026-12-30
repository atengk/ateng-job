package io.github.atengk.job.core.model;

/**
 * 受管调度配置 {@code JobDefinition}，首次建档后以数据库持久化配置为唯一真源（DB-Wins）。
 *
 * @param id                   UUIDv7 主键
 * @param tenantId             租户隔离域标识
 * @param definitionKey        租户内唯一定义键
 * @param workerGroup          目标工作组
 * @param handlerName          绑定的 {@code JobHandler} 名称
 * @param displayName          控制台展示名称
 * @param description          业务说明
 * @param triggerType          触发类型
 * @param triggerConfig        JSON 格式触发配置（如 {@code cron}/{@code zoneId}/{@code intervalMs}）
 * @param defaultParams        默认入参 JSON 快照，可为空
 * @param paramsSchema         入参 JSON Schema，可为空
 * @param overlappingPolicy    并发重叠裁决策略
 * @param misfirePolicy        漏跑补偿策略
 * @param misfireThresholdMs   漏跑判定阈值（毫秒），默认 60,000
 * @param maxConcurrency       定义级并发上限，{@code 0} 表示不限
 * @param maxQueueSize         {@code QUEUE} 策略下最大排队数，{@code 0} 表示不限
 * @param runningCount         当前运行中执行计数（由原子配额与巡检自愈维护）
 * @param maxRetries           业务异常自动重试上限，默认 {@code 0}
 * @param retryBackoffMs       退避重试基础间隔（毫秒）
 * @param failoverMaxRetries   宕机租约回收自愈重试上限，默认 {@code 1}
 * @param timeoutMs            单次执行硬超时（毫秒），{@code 0} 表示不限
 * @param enabled              是否启用
 * @param nextFireAt           下次触发 UTC 毫秒时间戳，可为空
 * @param lastFireAt           上次触发 UTC 毫秒时间戳，可为空
 * @param consecutiveFailures  连续失败次数（集群级防风暴状态）
 * @param alertFailureThreshold 告警连续失败阈值，默认 {@code 1}
 * @param alertCooldownMs      告警冷却窗口（毫秒），默认 300,000
 * @param lastAlertAt          上次告警 UTC 毫秒时间戳，可为空
 * @param suppressedAlertCount 冷却期内抑制的告警次数
 * @param calendarKey          业务排除日历标识，可为空
 * @param source               建档来源（{@code CODE} / {@code CONSOLE} / {@code API}）
 * @param updatedBy            最后更新操作人，可为空
 * @param version              乐观锁版本号
 * @param createdAt                   创建 UTC 毫秒时间戳
 * @param updatedAt                   更新 UTC 毫秒时间戳
 * @param executionMode               执行分发模式（默认 {@link ExecutionMode#CLUSTER}）
 * @param shardMaxConcurrency         动态切片单父作业集群最大并行分片数，{@code 0} 表示不限
 * @param shardFailFast               动态切片分片失败快速止损开关，默认 {@code false}
 * @param shardReduceOnPartialFailure 动态切片部分分片失败后仍触发 Reduce 开关，默认 {@code false}
 * @author Ateng
 * @since 2026-12-27
 */
public record JobDefinition(
        String id,
        String tenantId,
        String definitionKey,
        String workerGroup,
        String handlerName,
        String displayName,
        String description,
        TriggerType triggerType,
        String triggerConfig,
        String defaultParams,
        String paramsSchema,
        OverlappingPolicy overlappingPolicy,
        MisfirePolicy misfirePolicy,
        long misfireThresholdMs,
        int maxConcurrency,
        int maxQueueSize,
        int runningCount,
        int maxRetries,
        long retryBackoffMs,
        int failoverMaxRetries,
        long timeoutMs,
        boolean enabled,
        Long nextFireAt,
        Long lastFireAt,
        int consecutiveFailures,
        int alertFailureThreshold,
        long alertCooldownMs,
        Long lastAlertAt,
        int suppressedAlertCount,
        String calendarKey,
        DefinitionSource source,
        String updatedBy,
        long version,
        long createdAt,
        long updatedAt,
        ExecutionMode executionMode,
        int shardMaxConcurrency,
        boolean shardFailFast,
        boolean shardReduceOnPartialFailure
) {

    public JobDefinition {
        executionMode = executionMode != null ? executionMode : ExecutionMode.CLUSTER;
        shardMaxConcurrency = Math.max(0, shardMaxConcurrency);
    }

    /**
     * 向后兼容 36 参构造器（缺省动态切片配置为默认值）。
     */
    public JobDefinition(
            String id,
            String tenantId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            String displayName,
            String description,
            TriggerType triggerType,
            String triggerConfig,
            String defaultParams,
            String paramsSchema,
            OverlappingPolicy overlappingPolicy,
            MisfirePolicy misfirePolicy,
            long misfireThresholdMs,
            int maxConcurrency,
            int maxQueueSize,
            int runningCount,
            int maxRetries,
            long retryBackoffMs,
            int failoverMaxRetries,
            long timeoutMs,
            boolean enabled,
            Long nextFireAt,
            Long lastFireAt,
            int consecutiveFailures,
            int alertFailureThreshold,
            long alertCooldownMs,
            Long lastAlertAt,
            int suppressedAlertCount,
            String calendarKey,
            DefinitionSource source,
            String updatedBy,
            long version,
            long createdAt,
            long updatedAt,
            ExecutionMode executionMode
    ) {
        this(
                id, tenantId, definitionKey, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, runningCount,
                maxRetries, retryBackoffMs, failoverMaxRetries, timeoutMs,
                enabled, nextFireAt, lastFireAt,
                consecutiveFailures, alertFailureThreshold, alertCooldownMs, lastAlertAt, suppressedAlertCount,
                calendarKey, source, updatedBy, version, createdAt, updatedAt,
                executionMode,
                JobDefinitionDefaults.DEFAULT_SHARD_MAX_CONCURRENCY,
                JobDefinitionDefaults.DEFAULT_SHARD_FAIL_FAST,
                JobDefinitionDefaults.DEFAULT_SHARD_REDUCE_ON_PARTIAL_FAILURE
        );
    }

    /**
     * 向后兼容 35 参构造器（默认 {@link ExecutionMode#CLUSTER} 与缺省动态切片配置）。
     */
    public JobDefinition(
            String id,
            String tenantId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            String displayName,
            String description,
            TriggerType triggerType,
            String triggerConfig,
            String defaultParams,
            String paramsSchema,
            OverlappingPolicy overlappingPolicy,
            MisfirePolicy misfirePolicy,
            long misfireThresholdMs,
            int maxConcurrency,
            int maxQueueSize,
            int runningCount,
            int maxRetries,
            long retryBackoffMs,
            int failoverMaxRetries,
            long timeoutMs,
            boolean enabled,
            Long nextFireAt,
            Long lastFireAt,
            int consecutiveFailures,
            int alertFailureThreshold,
            long alertCooldownMs,
            Long lastAlertAt,
            int suppressedAlertCount,
            String calendarKey,
            DefinitionSource source,
            String updatedBy,
            long version,
            long createdAt,
            long updatedAt
    ) {
        this(
                id, tenantId, definitionKey, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, runningCount,
                maxRetries, retryBackoffMs, failoverMaxRetries, timeoutMs,
                enabled, nextFireAt, lastFireAt,
                consecutiveFailures, alertFailureThreshold, alertCooldownMs, lastAlertAt, suppressedAlertCount,
                calendarKey, source, updatedBy, version, createdAt, updatedAt,
                ExecutionMode.CLUSTER,
                JobDefinitionDefaults.DEFAULT_SHARD_MAX_CONCURRENCY,
                JobDefinitionDefaults.DEFAULT_SHARD_FAIL_FAST,
                JobDefinitionDefaults.DEFAULT_SHARD_REDUCE_ON_PARTIAL_FAILURE
        );
    }
}
