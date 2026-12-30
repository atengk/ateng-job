package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;

/**
 * 将 {@link WorkflowDefinition} 追加式回滚至历史修订版本号 {@code targetRevisionNo} 的请求载体。
 *
 * @param tenantId         租户隔离域标识（默认 {@link TenantScope#DEFAULT_ID}）
 * @param workflowKey      目标工作流业务键（非空）
 * @param targetRevisionNo 目标历史修订版本号（必须 {@code >= 1}）
 * @param expectedVersion  可选乐观锁期望版本号（为空时回退使用当前读取到的最新版本执行 CAS）
 * @param reason           可选回滚原因说明
 * @param updatedBy        操作人归因，可为空
 * @author Ateng
 * @since 2026-12-30
 */
public record RollbackWorkflowDefinitionRequest(
        String tenantId,
        String workflowKey,
        long targetRevisionNo,
        Long expectedVersion,
        String reason,
        String updatedBy
) {

    public RollbackWorkflowDefinitionRequest {
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        workflowKey = JobInputValidator.requireNonBlankWithinLength(
                workflowKey, "workflowKey", JobInputValidator.MAX_WORKFLOW_KEY_LENGTH);
        if (targetRevisionNo < 1L) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "targetRevisionNo 必须大于等于 1"
            );
        }
        reason = JobInputValidator.validateOptionalWithinLength(
                reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH);
        updatedBy = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
    }

    /**
     * 创建流式回滚请求构建器。
     */
    public static Builder builder(String workflowKey, long targetRevisionNo) {
        return new Builder(workflowKey, targetRevisionNo);
    }

    public static final class Builder {
        private String tenantId = TenantScope.DEFAULT_ID;
        private final String workflowKey;
        private final long targetRevisionNo;
        private Long expectedVersion;
        private String reason;
        private String updatedBy;

        private Builder(String workflowKey, long targetRevisionNo) {
            this.workflowKey = workflowKey;
            this.targetRevisionNo = targetRevisionNo;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder expectedVersion(Long expectedVersion) {
            this.expectedVersion = expectedVersion;
            return this;
        }

        public Builder reason(String reason) {
            this.reason = reason;
            return this;
        }

        public Builder updatedBy(String updatedBy) {
            this.updatedBy = updatedBy;
            return this;
        }

        public RollbackWorkflowDefinitionRequest build() {
            return new RollbackWorkflowDefinitionRequest(
                    tenantId, workflowKey, targetRevisionNo, expectedVersion, reason, updatedBy);
        }
    }
}
