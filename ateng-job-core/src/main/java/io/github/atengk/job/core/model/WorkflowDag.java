package io.github.atengk.job.core.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code WorkflowDefinition} 所承载的轻量无环有向图（DAG）拓扑值对象。
 *
 * @param nodes 节点声明列表（精准限定 {@code TASK}/{@code CONDITION}/{@code DELAY}）
 * @param edges 有向依赖边列表
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowDag(
        List<WorkflowDagNode> nodes,
        List<WorkflowDagEdge> edges
) {

    public WorkflowDag {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
        edges = edges == null ? List.of() : List.copyOf(edges);
    }

    /**
     * 提取本 DAG 中所有 {@code TASK} 节点引用的去重 {@link JobDefinition#definitionKey()} 集合（按声明顺序）。
     */
    public Set<String> referencedDefinitionKeys() {
        Set<String> keys = new LinkedHashSet<>();
        for (WorkflowDagNode node : nodes) {
            if (node != null && node.type() == WorkflowNodeType.TASK
                    && node.definitionKey() != null && !node.definitionKey().isBlank()) {
                keys.add(node.definitionKey().trim());
            }
        }
        return Collections.unmodifiableSet(keys);
    }

    /**
     * 按 {@code nodeId} 索引返回只读节点映射表。
     */
    public Map<String, WorkflowDagNode> nodeMap() {
        Map<String, WorkflowDagNode> map = new LinkedHashMap<>(nodes.size() * 2);
        for (WorkflowDagNode node : nodes) {
            if (node != null && node.id() != null) {
                map.put(node.id(), node);
            }
        }
        return Collections.unmodifiableMap(map);
    }

    /**
     * 创建流式 DAG 构建器。
     */
    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final List<WorkflowDagNode> nodes = new ArrayList<>();
        private final List<WorkflowDagEdge> edges = new ArrayList<>();

        public Builder addNode(WorkflowDagNode node) {
            if (node != null) {
                this.nodes.add(node);
            }
            return this;
        }

        public Builder addEdge(String from, String to) {
            this.edges.add(new WorkflowDagEdge(from, to));
            return this;
        }

        public Builder addEdge(WorkflowDagEdge edge) {
            if (edge != null) {
                this.edges.add(edge);
            }
            return this;
        }

        public WorkflowDag build() {
            return new WorkflowDag(nodes, edges);
        }
    }
}
