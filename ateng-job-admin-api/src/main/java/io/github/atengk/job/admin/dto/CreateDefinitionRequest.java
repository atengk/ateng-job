package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerType;

/**
 * 新建 {@code JobDefinition} 请求体（{@code POST /definitions}）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public record CreateDefinitionRequest(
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
        ExecutionMode executionMode,
        Integer shardMaxConcurrency,
        Boolean shardFailFast,
        Boolean shardReduceOnPartialFailure,
        String reason
) {

    /**
     * 向后兼容 24 参构造器（缺省动态切片参数均为 {@code null}）。
     */
    public CreateDefinitionRequest(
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
            ExecutionMode executionMode,
            String reason
    ) {
        this(
                definitionKey, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs, calendarKey, executionMode,
                null, null, null, reason
        );
    }

    /**
     * 向后兼容 23 参构造器（缺省 {@code reason = null}）。
     */
    public CreateDefinitionRequest(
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
            ExecutionMode executionMode
    ) {
        this(
                definitionKey, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs, calendarKey, executionMode,
                null, null, null, null
        );
    }

    /**
     * 向后兼容 22 参构造器（缺省 {@code executionMode = null}、{@code reason = null}）。
     */
    public CreateDefinitionRequest(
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
            String calendarKey
    ) {
        this(
                definitionKey, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs, calendarKey, null,
                null, null, null, null
        );
    }
}
