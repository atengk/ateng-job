package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;

import java.util.List;

/**
 * {@code WorkflowDefinition} 控制面输出视图，附带解析后的强类型 {@link WorkflowDag}
 * 与该工作流全部 {@code TASK} 节点涉及的去重 {@code WorkerGroup} 清单。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowDefinitionResponse(
        String id,
        String tenantId,
        String workflowKey,
        String displayName,
        String description,
        String dagJson,
        WorkflowDag dag,
        List<String> referencedWorkerGroups,
        TriggerType triggerType,
        String triggerConfig,
        String defaultInput,
        OverlappingPolicy overlappingPolicy,
        MisfirePolicy misfirePolicy,
        long misfireThresholdMs,
        WorkflowFailurePolicy failurePolicy,
        int maxConcurrency,
        int maxQueueSize,
        int runningCount,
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

    public WorkflowDefinitionResponse {
        referencedWorkerGroups = referencedWorkerGroups == null ? List.of() : List.copyOf(referencedWorkerGroups);
    }

    /**
     * 从领域实体 {@link WorkflowDefinition} 装配控制面响应对象。
     */
    public static WorkflowDefinitionResponse from(WorkflowDefinition def,
                                                  WorkflowDag parsedDag,
                                                  List<String> referencedWorkerGroups) {
        return new WorkflowDefinitionResponse(
                def.id(),
                def.tenantId(),
                def.workflowKey(),
                def.displayName(),
                def.description(),
                def.dagJson(),
                parsedDag,
                referencedWorkerGroups,
                def.triggerType(),
                def.triggerConfig(),
                def.defaultInput(),
                def.overlappingPolicy(),
                def.misfirePolicy(),
                def.misfireThresholdMs(),
                def.failurePolicy(),
                def.maxConcurrency(),
                def.maxQueueSize(),
                def.runningCount(),
                def.enabled(),
                def.nextFireAt(),
                def.lastFireAt(),
                def.consecutiveFailures(),
                def.alertFailureThreshold(),
                def.alertCooldownMs(),
                def.lastAlertAt(),
                def.suppressedAlertCount(),
                def.calendarKey(),
                def.source(),
                def.updatedBy(),
                def.version(),
                def.createdAt(),
                def.updatedAt()
        );
    }
}
