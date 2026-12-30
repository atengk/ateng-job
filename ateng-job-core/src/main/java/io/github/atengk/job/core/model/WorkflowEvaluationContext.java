package io.github.atengk.job.core.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * {@code WorkflowRun} 向条件求值器（{@code RULE_TREE} / {@code CEL}）与声明式入参模板暴露的统一只读求值上下文。
 *
 * <p>固定顶层结构：</p>
 * <ul>
 *   <li>{@code workflow}: {@code { runId, key, tenantId, input }}</li>
 *   <li>{@code nodes}: {@code { <nodeId>: { status, output, errorCode } }}</li>
 * </ul>
 *
 * @param runId       当前 {@code WorkflowRun} 主键 ID
 * @param workflowKey 所属 {@code WorkflowDefinition} 键
 * @param tenantId    所属租户隔离域标识
 * @param input       反序列化后的全局工作流触发入参对象，可为空
 * @param nodes       按 {@code nodeId} 索引的上游节点只读状态快照表
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowEvaluationContext(
        String runId,
        String workflowKey,
        String tenantId,
        Object input,
        Map<String, WorkflowNodeSnapshot> nodes
) {

    public WorkflowEvaluationContext {
        Objects.requireNonNull(runId, "runId 不能为空");
        Objects.requireNonNull(workflowKey, "workflowKey 不能为空");
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        nodes = nodes == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(nodes));
    }

    /**
     * 导出为标准纯 JDK 不可变嵌套 {@link Map} 根对象（含 {@code workflow} 与 {@code nodes} 两个顶层键），
     * 便于内核 {@code DeterministicJsonPath} 与外部 {@code CEL} 沙箱引擎零耦合消费。
     *
     * @return 只读上下文根映射
     */
    public Map<String, Object> toRootMap() {
        Map<String, Object> workflowMap = new LinkedHashMap<>(4);
        workflowMap.put("runId", runId);
        workflowMap.put("key", workflowKey);
        workflowMap.put("tenantId", tenantId);
        workflowMap.put("input", input);

        Map<String, Object> nodesMap = new LinkedHashMap<>(nodes.size());
        for (Map.Entry<String, WorkflowNodeSnapshot> entry : nodes.entrySet()) {
            WorkflowNodeSnapshot snapshot = entry.getValue();
            Map<String, Object> nodeMap = new LinkedHashMap<>(3);
            nodeMap.put("status", snapshot.status());
            nodeMap.put("output", snapshot.output());
            nodeMap.put("errorCode", snapshot.errorCode());
            nodesMap.put(entry.getKey(), Collections.unmodifiableMap(nodeMap));
        }

        Map<String, Object> root = new LinkedHashMap<>(2);
        root.put("workflow", Collections.unmodifiableMap(workflowMap));
        root.put("nodes", Collections.unmodifiableMap(nodesMap));
        return Collections.unmodifiableMap(root);
    }
}
