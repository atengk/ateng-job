package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;

/**
 * 手动触发任务请求体（{@code POST /definitions/{key}/trigger}）。
 *
 * @param params         可选参数 JSON 对象（为空时使用定义默认参数）
 * @param delayMs        可选相对延迟毫秒数（与 {@code scheduledAt} 互斥）
 * @param scheduledAt    可选计划触发 UTC 毫秒时间戳（与 {@code delayMs} 互斥）
 * @param bizKey         可选业务幂等键
 * @param conflictPolicy 可选活跃业务键冲突策略
 * @author Ateng
 * @since 2026-12-27
 */
public record TriggerDefinitionRequest(
        Object params,
        Long delayMs,
        Long scheduledAt,
        String bizKey,
        BizKeyConflictPolicy conflictPolicy
) {
}
