package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * {@code WorkflowRun} 在条件求值与参数模板解析期间暴露的单个上游节点只读状态快照。
 *
 * @param nodeId    工作流节点唯一标识
 * @param status    节点当前状态字符串（如 {@code SUCCEEDED}/{@code FAILED}/{@code SKIPPED}）
 * @param output    反序列化后的节点结构化输出对象（对应 {@code output_json}，可为 {@code Map}/{@code List}/标量或 {@code null}）
 * @param errorCode 节点失败错误码，可为空
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowNodeSnapshot(
        String nodeId,
        String status,
        Object output,
        String errorCode
) {

    public WorkflowNodeSnapshot {
        Objects.requireNonNull(nodeId, "nodeId 不能为空");
        Objects.requireNonNull(status, "status 不能为空");
    }
}
