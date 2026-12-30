package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * 远程执行节点启动期经 {@code ExecutionTransport#registerHandlers} 上报的本地 {@code JobHandler} 元数据快照。
 *
 * <p>服务端收到后沿用与嵌入式完全一致的 DB-Wins 规则按 {@code (tenantId, handlerName)} 幂等建档为
 * {@code JobDefinition}，已存在配置不会被覆盖。</p>
 *
 * @param tenantId              租户隔离域标识
 * @param handlerName           处理器唯一名称（同时作为首次建档的 {@code definitionKey}）
 * @param workerGroup           归属工作组名称
 * @param displayName           控制台展示名称
 * @param description           任务说明，可为空
 * @param triggerType           缺省触发类型
 * @param triggerConfig         缺省触发配置 JSON
 * @param defaultParams         缺省入参 JSON 快照，可为空
 * @param paramsSchema          DTO 自动推导的入参 JSON Schema，可为空
 * @param overlappingPolicy     缺省并发重叠策略
 * @param misfirePolicy         缺省漏跑补偿策略
 * @param misfireThresholdMs    漏跑判定阈值（毫秒）
 * @param maxConcurrency        定义级并发上限（{@code 0} 表示不限）
 * @param maxQueueSize          排队队列上限（{@code 0} 表示不限）
 * @param maxRetries            业务异常自动重试上限
 * @param retryBackoffMs        退避重试基准间隔（毫秒）
 * @param failoverMaxRetries    宕机租约自愈重试上限
 * @param timeoutMs             单次执行硬超时（毫秒，{@code 0} 表示不限）
 * @param enabled               首次建档初始启停状态
 * @param alertFailureThreshold 告警连续失败次数阈值
 * @param alertCooldownMs             告警冷却窗口（毫秒）
 * @param executionMode               执行分发模式（默认 {@link ExecutionMode#CLUSTER}）
 * @param shardMaxConcurrency         动态切片单父作业最大并行分片数（{@code 0} 表示不限）
 * @param shardFailFast               动态切片快速止损开关
 * @param shardReduceOnPartialFailure 动态切片部分失败后仍触发 Reduce 开关
 * @author Ateng
 * @since 2026-12-29
 */
public record HandlerRegistration(
        String tenantId,
        String handlerName,
        String workerGroup,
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
        int maxRetries,
        long retryBackoffMs,
        int failoverMaxRetries,
        long timeoutMs,
        boolean enabled,
        int alertFailureThreshold,
        long alertCooldownMs,
        ExecutionMode executionMode,
        int shardMaxConcurrency,
        boolean shardFailFast,
        boolean shardReduceOnPartialFailure
) {

    public HandlerRegistration {
        Objects.requireNonNull(tenantId, "tenantId 不能为空");
        Objects.requireNonNull(handlerName, "handlerName 不能为空");
        Objects.requireNonNull(workerGroup, "workerGroup 不能为空");
        Objects.requireNonNull(displayName, "displayName 不能为空");
        Objects.requireNonNull(triggerType, "triggerType 不能为空");
        Objects.requireNonNull(triggerConfig, "triggerConfig 不能为空");
        Objects.requireNonNull(overlappingPolicy, "overlappingPolicy 不能为空");
        Objects.requireNonNull(misfirePolicy, "misfirePolicy 不能为空");
        executionMode = executionMode != null ? executionMode : ExecutionMode.CLUSTER;
        shardMaxConcurrency = Math.max(0, shardMaxConcurrency);
    }

    /**
     * 向后兼容 22 参构造器（缺省动态切片配置为默认值）。
     */
    public HandlerRegistration(
            String tenantId,
            String handlerName,
            String workerGroup,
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
            int maxRetries,
            long retryBackoffMs,
            int failoverMaxRetries,
            long timeoutMs,
            boolean enabled,
            int alertFailureThreshold,
            long alertCooldownMs,
            ExecutionMode executionMode
    ) {
        this(
                tenantId, handlerName, workerGroup, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs,
                executionMode,
                JobDefinitionDefaults.DEFAULT_SHARD_MAX_CONCURRENCY,
                JobDefinitionDefaults.DEFAULT_SHARD_FAIL_FAST,
                JobDefinitionDefaults.DEFAULT_SHARD_REDUCE_ON_PARTIAL_FAILURE
        );
    }

    /**
     * 向后兼容 21 参构造器（默认 {@link ExecutionMode#CLUSTER} 与缺省动态切片配置）。
     */
    public HandlerRegistration(
            String tenantId,
            String handlerName,
            String workerGroup,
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
            int maxRetries,
            long retryBackoffMs,
            int failoverMaxRetries,
            long timeoutMs,
            boolean enabled,
            int alertFailureThreshold,
            long alertCooldownMs
    ) {
        this(
                tenantId, handlerName, workerGroup, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs,
                ExecutionMode.CLUSTER,
                JobDefinitionDefaults.DEFAULT_SHARD_MAX_CONCURRENCY,
                JobDefinitionDefaults.DEFAULT_SHARD_FAIL_FAST,
                JobDefinitionDefaults.DEFAULT_SHARD_REDUCE_ON_PARTIAL_FAILURE
        );
    }
}
