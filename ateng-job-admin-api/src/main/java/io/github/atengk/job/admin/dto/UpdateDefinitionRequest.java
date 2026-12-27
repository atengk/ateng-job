package io.github.atengk.job.admin.dto;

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
        Long version
) {
}
