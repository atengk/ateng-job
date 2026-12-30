package io.github.atengk.job.core.model;

import io.github.atengk.job.core.spi.JobJsonCodec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * {@link WorkflowDefinition} 全部 16 项受管配置与拓扑字段的不可变快照（严格排除高频运行态计数与调度指针列）。
 *
 * <p>用于持久化至 {@code ateng_job_workflow_revision.snapshot_json}、计算字段与 DAG 拓扑联合
 * {@link WorkflowRevisionDiff} 以及一键追加式回滚还原。</p>
 *
 * @param displayName           控制台展示名称
 * @param description           业务说明，可为空
 * @param dagJson               规范化后的 {@link WorkflowDag} JSON 文本
 * @param triggerType           触发类型（{@code CRON} / {@code MANUAL}）
 * @param triggerConfig         触发配置 JSON 文本
 * @param defaultInput          默认全局入参 JSON，可为空
 * @param overlappingPolicy     并发防重叠策略
 * @param misfirePolicy         漏跑补偿策略
 * @param misfireThresholdMs    漏跑判定阈值（毫秒）
 * @param failurePolicy         节点失败收敛策略（{@code FAIL_FAST} / {@code WAIT_ACTIVE}）
 * @param maxConcurrency        最大并发运行实例上限
 * @param maxQueueSize          {@code QUEUE} 策略最大排队数
 * @param enabled               是否启用
 * @param alertFailureThreshold 告警连续失败阈值
 * @param alertCooldownMs       告警冷却窗口（毫秒）
 * @param calendarKey           绑定的排除日历业务键，可为空
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRevisionSnapshot(
        String displayName,
        String description,
        String dagJson,
        TriggerType triggerType,
        String triggerConfig,
        String defaultInput,
        OverlappingPolicy overlappingPolicy,
        MisfirePolicy misfirePolicy,
        long misfireThresholdMs,
        WorkflowFailurePolicy failurePolicy,
        int maxConcurrency,
        int maxQueueSize,
        boolean enabled,
        int alertFailureThreshold,
        long alertCooldownMs,
        String calendarKey
) {

    public WorkflowRevisionSnapshot {
        overlappingPolicy = overlappingPolicy != null ? overlappingPolicy : WorkflowDefaults.DEFAULT_OVERLAPPING_POLICY;
        misfirePolicy = misfirePolicy != null ? misfirePolicy : WorkflowDefaults.DEFAULT_MISFIRE_POLICY;
        failurePolicy = failurePolicy != null ? failurePolicy : WorkflowDefaults.DEFAULT_FAILURE_POLICY;
        maxConcurrency = Math.max(0, maxConcurrency);
        maxQueueSize = Math.max(0, maxQueueSize);
        alertFailureThreshold = Math.max(1, alertFailureThreshold);
        alertCooldownMs = Math.max(0L, alertCooldownMs);
    }

    /**
     * 从 {@link WorkflowDefinition} 提取完整受管配置与拓扑快照。
     */
    public static WorkflowRevisionSnapshot from(WorkflowDefinition workflow) {
        Objects.requireNonNull(workflow, "workflow 不能为空");
        return new WorkflowRevisionSnapshot(
                workflow.displayName(),
                workflow.description(),
                workflow.dagJson(),
                workflow.triggerType(),
                workflow.triggerConfig(),
                workflow.defaultInput(),
                workflow.overlappingPolicy(),
                workflow.misfirePolicy(),
                workflow.misfireThresholdMs(),
                workflow.failurePolicy(),
                workflow.maxConcurrency(),
                workflow.maxQueueSize(),
                workflow.enabled(),
                workflow.alertFailureThreshold(),
                workflow.alertCooldownMs(),
                workflow.calendarKey()
        );
    }

    /**
     * 对比前后两份快照，同时生成确定顺序的标量字段差异与节点/边级别 {@link WorkflowDagDiff}。
     */
    public static WorkflowRevisionDiff diff(WorkflowRevisionSnapshot before,
                                            WorkflowRevisionSnapshot after,
                                            JobJsonCodec jsonCodec) {
        Objects.requireNonNull(after, "after 快照不能为空");
        List<DefinitionRevisionDiffItem> items = new ArrayList<>();
        compareField(items, "displayName", before == null ? null : before.displayName(), after.displayName());
        compareField(items, "description", before == null ? null : before.description(), after.description());
        compareField(items, "dagJson", before == null ? null : before.dagJson(), after.dagJson());
        compareField(items, "triggerType", before == null ? null : before.triggerType(), after.triggerType());
        compareField(items, "triggerConfig", before == null ? null : before.triggerConfig(), after.triggerConfig());
        compareField(items, "defaultInput", before == null ? null : before.defaultInput(), after.defaultInput());
        compareField(items, "overlappingPolicy",
                before == null ? null : before.overlappingPolicy(), after.overlappingPolicy());
        compareField(items, "misfirePolicy", before == null ? null : before.misfirePolicy(), after.misfirePolicy());
        compareField(items, "misfireThresholdMs",
                before == null ? null : before.misfireThresholdMs(), after.misfireThresholdMs());
        compareField(items, "failurePolicy", before == null ? null : before.failurePolicy(), after.failurePolicy());
        compareField(items, "maxConcurrency", before == null ? null : before.maxConcurrency(), after.maxConcurrency());
        compareField(items, "maxQueueSize", before == null ? null : before.maxQueueSize(), after.maxQueueSize());
        compareField(items, "enabled", before == null ? null : before.enabled(), after.enabled());
        compareField(items, "alertFailureThreshold",
                before == null ? null : before.alertFailureThreshold(), after.alertFailureThreshold());
        compareField(items, "alertCooldownMs",
                before == null ? null : before.alertCooldownMs(), after.alertCooldownMs());
        compareField(items, "calendarKey", before == null ? null : before.calendarKey(), after.calendarKey());

        WorkflowDagDiff dagDiff = computeDagDiff(
                before == null ? null : before.dagJson(), after.dagJson(), jsonCodec);
        return new WorkflowRevisionDiff(items, dagDiff);
    }

    private static WorkflowDagDiff computeDagDiff(String beforeDagJson, String afterDagJson, JobJsonCodec jsonCodec) {
        if (jsonCodec == null || Objects.equals(beforeDagJson, afterDagJson)) {
            return WorkflowDagDiff.empty();
        }
        WorkflowDag beforeDag = parseDagQuietly(beforeDagJson, jsonCodec);
        WorkflowDag afterDag = parseDagQuietly(afterDagJson, jsonCodec);
        if (afterDag == null) {
            return WorkflowDagDiff.empty();
        }

        Map<String, WorkflowDagNode> beforeNodes = beforeDag == null ? Map.of() : indexNodes(beforeDag);
        Map<String, WorkflowDagNode> afterNodes = indexNodes(afterDag);

        List<String> addedNodes = new ArrayList<>();
        List<String> removedNodes = new ArrayList<>();
        List<String> modifiedNodes = new ArrayList<>();

        for (Map.Entry<String, WorkflowDagNode> entry : afterNodes.entrySet()) {
            WorkflowDagNode prev = beforeNodes.get(entry.getKey());
            if (prev == null) {
                addedNodes.add(entry.getKey());
            } else if (!Objects.equals(prev, entry.getValue())) {
                modifiedNodes.add(entry.getKey());
            }
        }
        for (String prevId : beforeNodes.keySet()) {
            if (!afterNodes.containsKey(prevId)) {
                removedNodes.add(prevId);
            }
        }

        Set<String> beforeEdges = beforeDag == null ? Set.of() : indexEdges(beforeDag);
        Set<String> afterEdges = indexEdges(afterDag);

        List<String> addedEdges = new ArrayList<>();
        List<String> removedEdges = new ArrayList<>();
        for (String edge : afterEdges) {
            if (!beforeEdges.contains(edge)) {
                addedEdges.add(edge);
            }
        }
        for (String edge : beforeEdges) {
            if (!afterEdges.contains(edge)) {
                removedEdges.add(edge);
            }
        }

        return new WorkflowDagDiff(addedNodes, removedNodes, modifiedNodes, addedEdges, removedEdges);
    }

    private static WorkflowDag parseDagQuietly(String dagJson, JobJsonCodec jsonCodec) {
        if (dagJson == null || dagJson.isBlank()) {
            return null;
        }
        try {
            return jsonCodec.fromJson(dagJson, WorkflowDag.class);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static Map<String, WorkflowDagNode> indexNodes(WorkflowDag dag) {
        Map<String, WorkflowDagNode> map = new LinkedHashMap<>();
        for (WorkflowDagNode node : dag.nodes()) {
            if (node != null && node.id() != null) {
                map.put(node.id(), node);
            }
        }
        return map;
    }

    private static Set<String> indexEdges(WorkflowDag dag) {
        Set<String> set = new LinkedHashSet<>();
        for (WorkflowDagEdge edge : dag.edges()) {
            if (edge != null && edge.from() != null && edge.to() != null) {
                set.add(edge.edgeKey());
            }
        }
        return set;
    }

    private static void compareField(List<DefinitionRevisionDiffItem> items,
                                     String field,
                                     Object beforeVal,
                                     Object afterVal) {
        if (Objects.equals(beforeVal, afterVal)) {
            return;
        }
        items.add(new DefinitionRevisionDiffItem(field, formatValue(beforeVal), formatValue(afterVal)));
    }

    private static String formatValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Enum<?> e) {
            return e.name();
        }
        return String.valueOf(value);
    }
}
