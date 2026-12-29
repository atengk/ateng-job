package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;

/**
 * 将 {@link JobDefinition} 追加式回滚至历史版本 {@code targetRevisionNo} 的强类型请求。
 *
 * <p>显式传入 {@code expectedVersion} 时，严格以该乐观锁版本执行 CAS 写回；未传入（{@code null}）时，
 * 以读取瞬间最新数据库 {@code version} 执行单次严格 CAS，任一并发更新均显式抛出 {@code VERSION_CONFLICT}
 * 拒绝静默覆盖。</p>
 *
 * @param tenantId         租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
 * @param definitionKey    租户内唯一定义键（非空）
 * @param targetRevisionNo 目标历史修订版本号（必须 >= 1）
 * @param expectedVersion  可选预期乐观锁版本号（非空时必须 >= 0）
 * @param reason           可选回滚原因（最长 512 字符）
 * @param updatedBy        操作人标识（最长 128 字符，可空）
 * @author Ateng
 * @since 2026-12-29
 */
public record RollbackJobDefinitionRequest(
        String tenantId,
        String definitionKey,
        long targetRevisionNo,
        Long expectedVersion,
        String reason,
        String updatedBy
) {

    public RollbackJobDefinitionRequest {
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        definitionKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        if (targetRevisionNo < 1L) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "targetRevisionNo 必须大于等于 1");
        }
        if (expectedVersion != null && expectedVersion < 0L) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "expectedVersion 不能为负数");
        }
        reason = JobInputValidator.validateOptionalWithinLength(
                reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH);
        updatedBy = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
    }

    /**
     * 创建流式构建器。
     *
     * @param definitionKey    定义键
     * @param targetRevisionNo 目标历史修订版本号
     * @return 构建器实例
     */
    public static Builder builder(String definitionKey, long targetRevisionNo) {
        return new Builder(definitionKey, targetRevisionNo);
    }

    /**
     * {@link RollbackJobDefinitionRequest} 流式构建器。
     */
    public static final class Builder {
        private final String definitionKey;
        private final long targetRevisionNo;
        private String tenantId = TenantScope.DEFAULT_ID;
        private Long expectedVersion;
        private String reason;
        private String updatedBy;

        private Builder(String definitionKey, long targetRevisionNo) {
            this.definitionKey = definitionKey;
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

        public RollbackJobDefinitionRequest build() {
            return new RollbackJobDefinitionRequest(
                    tenantId, definitionKey, targetRevisionNo, expectedVersion, reason, updatedBy);
        }
    }
}
