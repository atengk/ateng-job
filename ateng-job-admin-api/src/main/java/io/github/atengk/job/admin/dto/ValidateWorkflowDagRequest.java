package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.WorkflowDag;

/**
 * 工作流 DAG 静态结构、防环、条件引擎与同租户引用预校验请求体（{@code POST /workflows/validate}）。
 *
 * @param dag     强类型 DAG 对象（与 {@code dagJson} 二选一）
 * @param dagJson 原始 DAG JSON 字符串（与 {@code dag} 二选一）
 * @author Ateng
 * @since 2026-12-30
 */
public record ValidateWorkflowDagRequest(
        WorkflowDag dag,
        String dagJson
) {
}
