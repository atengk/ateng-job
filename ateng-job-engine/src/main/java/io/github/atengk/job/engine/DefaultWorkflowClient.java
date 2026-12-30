package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDefaults;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowDefinitionQuery;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.schedule.WorkflowDefinitionLifecycleCoordinator;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import io.github.atengk.job.core.store.WorkflowRevisionStore;

import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link WorkflowClient} 内核嵌入式默认实现（接缝 1 主门面），
 * 复用 {@link WorkflowDefinitionLifecycleCoordinator} 提供单一事实源校验、乐观锁更新、
 * 排除日历联动与 Append-Only 修订回滚能力。
 *
 * @author Ateng
 * @since 2026-12-30
 */
final class DefaultWorkflowClient implements WorkflowClient {

    private final WorkflowDefinitionStore workflowStore;
    private final WorkflowRevisionStore revisionStore;
    private final WorkflowDefinitionLifecycleCoordinator coordinator;

    DefaultWorkflowClient(Clock clock,
                          UuidV7Generator idGenerator,
                          WorkflowDefinitionStore workflowStore,
                          WorkflowRevisionStore revisionStore,
                          JobDefinitionStore definitionStore,
                          ExclusionCalendarStore calendarStore,
                          JobJsonCodec jsonCodec,
                          int maxNodes,
                          Collection<WorkflowConditionEvaluator> evaluators) {
        this.workflowStore = Objects.requireNonNull(workflowStore, "workflowStore 不能为空");
        this.revisionStore = revisionStore != null ? revisionStore : WorkflowRevisionStore.noop();
        TriggerScheduleCalculator scheduleCalculator = new TriggerScheduleCalculator(
                Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空"));
        this.coordinator = new WorkflowDefinitionLifecycleCoordinator(
                clock,
                idGenerator,
                this.workflowStore,
                this.revisionStore,
                definitionStore,
                calendarStore,
                jsonCodec,
                scheduleCalculator,
                maxNodes > 0 ? maxNodes : WorkflowDefaults.DEFAULT_MAX_NODES,
                evaluators
        );
    }

    @Override
    public WorkflowDefinition createWorkflow(CreateWorkflowDefinitionRequest request) {
        return coordinator.createWorkflow(request);
    }

    @Override
    public WorkflowDefinition updateWorkflow(UpdateWorkflowDefinitionRequest request) {
        return coordinator.updateWorkflow(request);
    }

    @Override
    public WorkflowDefinition saveOrUpdateWorkflow(CreateWorkflowDefinitionRequest request) {
        return coordinator.saveOrUpdateWorkflow(request);
    }

    @Override
    public WorkflowDefinition enableWorkflow(String tenantId, String workflowKey, String updatedBy, String reason) {
        return coordinator.setWorkflowEnabled(tenantId, workflowKey, true, updatedBy, reason);
    }

    @Override
    public WorkflowDefinition disableWorkflow(String tenantId, String workflowKey, String updatedBy, String reason) {
        return coordinator.setWorkflowEnabled(tenantId, workflowKey, false, updatedBy, reason);
    }

    @Override
    public void deleteWorkflow(String tenantId, String workflowKey) {
        coordinator.deleteWorkflow(tenantId, workflowKey);
    }

    @Override
    public Optional<WorkflowDefinition> findWorkflow(String tenantId, String workflowKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        if (workflowKey == null || workflowKey.isBlank()) {
            return Optional.empty();
        }
        return workflowStore.findByKey(effectiveTenant, workflowKey.trim());
    }

    @Override
    public Optional<WorkflowDefinition> findWorkflowById(String workflowId) {
        if (workflowId == null || workflowId.isBlank()) {
            return Optional.empty();
        }
        return workflowStore.findById(workflowId.trim());
    }

    @Override
    public List<WorkflowDefinition> listWorkflows(String tenantId) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        return workflowStore.findAllByTenant(effectiveTenant);
    }

    @Override
    public List<WorkflowDefinition> listAllWorkflows() {
        return workflowStore.findAll();
    }

    @Override
    public PageResult<WorkflowDefinition> queryWorkflows(WorkflowDefinitionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        return workflowStore.query(query);
    }

    @Override
    public WorkflowDag validateDag(String tenantId, String dagJson) {
        return coordinator.validateDag(tenantId, dagJson);
    }

    @Override
    public PageResult<WorkflowRevision> queryWorkflowRevisions(String tenantId,
                                                               String workflowKey,
                                                               WorkflowRevisionAction action,
                                                               int page,
                                                               int size) {
        return coordinator.queryRevisions(tenantId, workflowKey, action, page, size);
    }

    @Override
    public Optional<WorkflowRevision> findWorkflowRevision(String tenantId, String workflowKey, long revisionNo) {
        if (revisionNo < 1L) {
            return Optional.empty();
        }
        Optional<WorkflowDefinition> workflowOpt = findWorkflow(tenantId, workflowKey);
        if (workflowOpt.isEmpty()) {
            return Optional.empty();
        }
        return revisionStore.findByRevisionNo(workflowOpt.get().id(), revisionNo);
    }

    @Override
    public List<WorkflowRevision> listWorkflowRevisions(String tenantId, String workflowKey) {
        return coordinator.listRevisions(tenantId, workflowKey);
    }

    @Override
    public RollbackWorkflowResult rollbackWorkflow(RollbackWorkflowDefinitionRequest request) {
        return coordinator.rollbackWorkflow(request);
    }
}
