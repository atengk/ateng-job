package io.github.atengk.job.admin.dto;

import java.util.List;

/**
 * 面向终态（{@code FAILED} / {@code CANCELLED}）{@code WorkflowRun} 的不可变派生式断点续跑请求体
 * （{@code POST /workflow-runs/{runId}/resume}）。
 *
 * <p>入参覆写语义：{@code overrideInput = true} 时严格以本次 {@code input} 覆写（{@code input = null} 表示显式清空）；
 * {@code overrideInput = null} 且 {@code input != null} 时自动视作覆写；其余情况原样沿用来源 Run 的历史入参。</p>
 *
 * @param fromNodeIds   可选显式起始重跑节点 ID 列表（为空则自动从原失败/取消/未达节点续跑）
 * @param input         可选本次续跑覆写的全局入参（JSON 对象/数组/字符串）
 * @param overrideInput 是否显式覆写全局入参（允许传入 {@code true} 与 {@code input=null} 清空原入参）
 * @param delayMs       可选相对延迟毫秒数（与 {@code scheduledAt} 互斥）
 * @param scheduledAt   可选计划触发 UTC 毫秒时间戳（与 {@code delayMs} 互斥）
 * @param bizKey        可选新派生运行实例业务幂等键
 * @author Ateng
 * @since 2026-12-30
 */
public record ResumeWorkflowRunRequest(
        List<String> fromNodeIds,
        Object input,
        Boolean overrideInput,
        Long delayMs,
        Long scheduledAt,
        String bizKey
) {
}
