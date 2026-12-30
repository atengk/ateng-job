package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;

/**
 * 手动触发 {@code WorkflowDefinition} 运行请求体（{@code POST /workflows/{key}/trigger}）。
 *
 * @param input          可选全局入参（JSON 对象/数组/字符串；为空时继承工作流 {@code defaultInput}）
 * @param delayMs        可选相对延迟毫秒数（与 {@code scheduledAt} 互斥）
 * @param scheduledAt    可选计划触发 UTC 毫秒时间戳（与 {@code delayMs} 互斥）
 * @param bizKey         可选活跃态业务幂等键
 * @param conflictPolicy 可选活跃业务键冲突策略（缺省 {@code IGNORE_EXISTING}）
 * @author Ateng
 * @since 2026-12-30
 */
public record TriggerWorkflowApiRequest(
        Object input,
        Long delayMs,
        Long scheduledAt,
        String bizKey,
        BizKeyConflictPolicy conflictPolicy
) {
}
