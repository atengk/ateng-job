package io.github.atengk.job.core.model;

/**
 * 向 {@code JobClient} 提交一次 {@code JobExecution} 的入队请求。
 *
 * @param tenantId      租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
 * @param definitionKey 目标 {@code JobDefinition} 键
 * @param params        任务入参对象，可为空（由 {@code JobJsonCodec} 序列化为快照）
 * @param scheduledAt   计划触发 UTC 毫秒时间戳，为空时取当前注入 {@code Clock} 时刻立即就绪
 * @param bizKey        可选业务幂等键，为空时不施加活跃唯一约束
 * @param triggeredBy   触发操作人标识，可为空
 * @param triggerSource 触发来源，为空时默认 {@link TriggerSource#MANUAL}
 * @author Ateng
 * @since 2026-12-27
 */
public record EnqueueRequest(
        String tenantId,
        String definitionKey,
        Object params,
        Long scheduledAt,
        String bizKey,
        String triggeredBy,
        TriggerSource triggerSource
) {

    public EnqueueRequest {
        if (definitionKey == null || definitionKey.isBlank()) {
            throw new IllegalArgumentException("EnqueueRequest.definitionKey 不能为空");
        }
        tenantId = tenantId == null || tenantId.isBlank() ? TenantScope.DEFAULT_ID : tenantId;
        triggerSource = triggerSource == null ? TriggerSource.MANUAL : triggerSource;
    }

    /**
     * 构造立即执行的缺省租户入队请求。
     *
     * @param definitionKey 目标定义键
     * @param params        任务入参对象，可为空
     * @return 立即就绪的入队请求
     */
    public static EnqueueRequest immediate(String definitionKey, Object params) {
        return new EnqueueRequest(TenantScope.DEFAULT_ID, definitionKey, params, null, null, null, TriggerSource.MANUAL);
    }
}
