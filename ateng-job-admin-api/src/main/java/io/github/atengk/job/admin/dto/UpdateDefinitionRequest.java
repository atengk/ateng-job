package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerType;

/**
 * 更新 {@code JobDefinition} 请求体（{@code PUT /definitions/{key}}，支持乐观锁 {@code version}）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public record UpdateDefinitionRequest(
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
        Long misfireThresholdMs,
        Integer maxConcurrency,
        Integer maxQueueSize,
        Integer maxRetries,
        Long retryBackoffMs,
        Integer failoverMaxRetries,
        Long timeoutMs,
        Boolean enabled,
        Integer alertFailureThreshold,
        Long alertCooldownMs,
        String calendarKey,
        Long version,
        ExecutionMode executionMode,
        Integer shardMaxConcurrency,
        Boolean shardFailFast,
        Boolean shardReduceOnPartialFailure,
        String reason
) {

    /**
     * 向后兼容 24 参构造器（不修改动态切片参数）。
     */
    public UpdateDefinitionRequest(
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
            Long misfireThresholdMs,
            Integer maxConcurrency,
            Integer maxQueueSize,
            Integer maxRetries,
            Long retryBackoffMs,
            Integer failoverMaxRetries,
            Long timeoutMs,
            Boolean enabled,
            Integer alertFailureThreshold,
            Long alertCooldownMs,
            String calendarKey,
            Long version,
            ExecutionMode executionMode,
            String reason
    ) {
        this(
                workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs, calendarKey, version, executionMode,
                null, null, null, reason
        );
    }

    /**
     * 向后兼容 23 参构造器（缺省 {@code reason = null}）。
     */
    public UpdateDefinitionRequest(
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
            Long misfireThresholdMs,
            Integer maxConcurrency,
            Integer maxQueueSize,
            Integer maxRetries,
            Long retryBackoffMs,
            Integer failoverMaxRetries,
            Long timeoutMs,
            Boolean enabled,
            Integer alertFailureThreshold,
            Long alertCooldownMs,
            String calendarKey,
            Long version,
            ExecutionMode executionMode
    ) {
        this(
                workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs, calendarKey, version, executionMode,
                null, null, null, null
        );
    }

    /**
     * 向后兼容 22 参构造器（不修改 {@code executionMode}、{@code reason = null}）。
     */
    public UpdateDefinitionRequest(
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
            Long misfireThresholdMs,
            Integer maxConcurrency,
            Integer maxQueueSize,
            Integer maxRetries,
            Long retryBackoffMs,
            Integer failoverMaxRetries,
            Long timeoutMs,
            Boolean enabled,
            Integer alertFailureThreshold,
            Long alertCooldownMs,
            String calendarKey,
            Long version
    ) {
        this(
                workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs, calendarKey, version, null,
                null, null, null, null
        );
    }
}
