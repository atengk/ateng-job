package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.WorkflowDag;

import java.util.List;

/**
 * 工作流 DAG 预校验响应体（{@code POST /workflows/validate}），返回规范化拓扑、Kahn 拓扑序与涉及的工作组清单。
 *
 * @param valid                    校验是否通过（恒为 {@code true}；失败直接返回 RFC 9457 Problem Details）
 * @param dag                      规范化后的强类型 {@link WorkflowDag}
 * @param dagJson                  规范化后的 DAG JSON 文本
 * @param topologicalOrder         Kahn 拓扑排序后的逻辑节点 ID 序列
 * @param referencedDefinitionKeys 所有 {@code TASK} 节点引用的去重 {@code definitionKey} 列表
 * @param referencedWorkerGroups   工作流所涉及的全部去重 {@code WorkerGroup} 列表
 * @author Ateng
 * @since 2026-12-30
 */
public record ValidateWorkflowDagResponse(
        boolean valid,
        WorkflowDag dag,
        String dagJson,
        List<String> topologicalOrder,
        List<String> referencedDefinitionKeys,
        List<String> referencedWorkerGroups
) {

    public ValidateWorkflowDagResponse {
        topologicalOrder = topologicalOrder == null ? List.of() : List.copyOf(topologicalOrder);
        referencedDefinitionKeys = referencedDefinitionKeys == null ? List.of() : List.copyOf(referencedDefinitionKeys);
        referencedWorkerGroups = referencedWorkerGroups == null ? List.of() : List.copyOf(referencedWorkerGroups);
    }
}
