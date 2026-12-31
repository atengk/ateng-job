package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerType;

/**
 * {@code JobDefinition} 控制面输出视图，附加运行时处理器注册状态与在线执行节点数。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public record JobDefinitionResponse(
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
        ExecutionMode executionMode,
        int shardMaxConcurrency,
        boolean shardFailFast,
        boolean shardReduceOnPartialFailure,
        DefinitionSource source,
        String updatedBy,
        long version,
        long createdAt,
        long updatedAt,
        boolean handlerRegistered,
        int onlineWorkerCount,
        int groupOnlineWorkerCount
) {

    public static JobDefinitionResponse from(JobDefinition def, boolean handlerRegistered, int onlineWorkerCount) {
        return from(def, handlerRegistered, onlineWorkerCount, onlineWorkerCount);
    }

    public static JobDefinitionResponse from(JobDefinition def,
                                             boolean handlerRegistered,
                                             int onlineWorkerCount,
                                             int groupOnlineWorkerCount) {
        return new JobDefinitionResponse(
                def.id(), def.tenantId(), def.definitionKey(), def.workerGroup(), def.handlerName(),
                def.displayName(), def.description(), def.triggerType(), def.triggerConfig(),
                def.defaultParams(), def.paramsSchema(), def.overlappingPolicy(), def.misfirePolicy(),
                def.misfireThresholdMs(), def.maxConcurrency(), def.maxQueueSize(), def.runningCount(),
                def.maxRetries(), def.retryBackoffMs(), def.failoverMaxRetries(), def.timeoutMs(),
                def.enabled(), def.nextFireAt(), def.lastFireAt(), def.consecutiveFailures(),
                def.alertFailureThreshold(), def.alertCooldownMs(), def.lastAlertAt(),
                def.suppressedAlertCount(), def.calendarKey(), def.executionMode(),
                def.shardMaxConcurrency(), def.shardFailFast(), def.shardReduceOnPartialFailure(),
                def.source(), def.updatedBy(),
                def.version(), def.createdAt(), def.updatedAt(),
                handlerRegistered, onlineWorkerCount, Math.max(0, groupOnlineWorkerCount)
        );
    }
}
