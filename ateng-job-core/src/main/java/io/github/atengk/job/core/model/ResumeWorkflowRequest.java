package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 面向已终态（{@code FAILED} / {@code CANCELLED}）{@link WorkflowRun} 的不可变派生式「断点续跑（Resume）」请求。
 *
 * <p>严格遵守终态不可变契约：派生 1 条全新 {@link WorkflowRun}（{@link TriggerSource#RERUN}，记录
 * {@code resumedFromRunId}），自动复用来源运行实例中所有已 {@code SUCCEEDED} 节点（且未落入显式
 * {@code fromNodeIds} 重跑子图）的状态、{@code output_json} 与 {@code reusedFromExecutionId} 引用，
 * 绝不原地修改原历史运行实例与原节点快照。</p>
 *
 * @param runId           原终态 {@link WorkflowRun} 主键 ID（非空）
 * @param fromNodeIds     可选显式起始重跑节点 ID 列表；为空时默认从原失败/取消/未达节点续跑；非空时重跑所列节点及其全部可达下游子图
 * @param input           可选本次续跑覆写的全局入参对象（仅当 {@code inputOverridden = true} 时生效）
 * @param inputOverridden 是否显式覆写全局入参；为 {@code false} 时沿用原 {@link WorkflowRun#inputJson()}
 * @param scheduledAt     计划触发 UTC 毫秒时间戳，与 {@code delay} 互斥
 * @param delay           相对当前时钟的非负延迟时长，与 {@code scheduledAt} 互斥
 * @param bizKey          可选新工作流运行实例业务幂等键（最长 255 字符）
 * @param triggeredBy     触发操作人标识（最长 128 字符）
 * @author Ateng
 * @since 2026-12-30
 */
public record ResumeWorkflowRequest(
        String runId,
        List<String> fromNodeIds,
        Object input,
        boolean inputOverridden,
        Long scheduledAt,
        Duration delay,
        String bizKey,
        String triggeredBy
) {

    public ResumeWorkflowRequest {
        runId = JobInputValidator.requireNonBlankWithinLength(
                runId, "runId", JobInputValidator.MAX_ID_LENGTH);
        if (fromNodeIds == null || fromNodeIds.isEmpty()) {
            fromNodeIds = List.of();
        } else {
            Set<String> normalized = new LinkedHashSet<>(fromNodeIds.size() * 2);
            for (String nodeId : fromNodeIds) {
                normalized.add(JobInputValidator.requireNonBlankWithinLength(
                        nodeId, "fromNodeIds[]", JobInputValidator.MAX_WORKFLOW_NODE_ID_LENGTH));
            }
            fromNodeIds = List.copyOf(normalized);
        }
        if (scheduledAt != null && delay != null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "delay 与 scheduledAt 不能同时指定"
            );
        }
        if (delay != null && delay.isNegative()) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "delay 不能为负数"
            );
        }
        bizKey = JobInputValidator.validateOptionalWithinLength(
                bizKey, "bizKey", JobInputValidator.MAX_BIZ_KEY_LENGTH);
        triggeredBy = JobInputValidator.validateOptionalWithinLength(
                triggeredBy, "triggeredBy", JobInputValidator.MAX_ACTOR_LENGTH);
    }

    /**
     * 创建流式构建器。
     */
    public static Builder builder(String runId) {
        return new Builder(runId);
    }

    /**
     * {@link ResumeWorkflowRequest} 流式构建器。
     */
    public static final class Builder {
        private final String runId;
        private final List<String> fromNodeIds = new ArrayList<>();
        private Object input;
        private boolean inputOverridden;
        private Long scheduledAt;
        private Duration delay;
        private String bizKey;
        private String triggeredBy;

        private Builder(String runId) {
            this.runId = runId;
        }

        /**
         * 追加 1 个显式起始重跑节点 ID（该节点及其全部可达下游子图将在新 Run 中重新执行）。
         */
        public Builder fromNodeId(String nodeId) {
            this.fromNodeIds.add(nodeId);
            return this;
        }

        /**
         * 设置显式起始重跑节点 ID 集合（覆盖既有列表）。
         */
        public Builder fromNodeIds(Collection<String> nodeIds) {
            this.fromNodeIds.clear();
            if (nodeIds != null) {
                this.fromNodeIds.addAll(nodeIds);
            }
            return this;
        }

        /**
         * 显式覆写本次断点续跑的全局入参（传入 {@code null} 表示显式清空入参）。
         */
        public Builder input(Object input) {
            this.input = input;
            this.inputOverridden = true;
            return this;
        }

        /**
         * 显式以原始 JSON 文本覆写本次断点续跑的全局入参。
         */
        public Builder inputJson(String rawJson) {
            this.input = rawJson == null ? null : new RawJson(rawJson);
            this.inputOverridden = true;
            return this;
        }

        public Builder scheduledAt(long scheduledAtMs) {
            this.scheduledAt = scheduledAtMs;
            return this;
        }

        public Builder scheduledAt(Instant scheduledAtInstant) {
            this.scheduledAt = Objects.requireNonNull(scheduledAtInstant, "scheduledAt 不能为空").toEpochMilli();
            return this;
        }

        public Builder delay(Duration delay) {
            this.delay = delay;
            return this;
        }

        public Builder delayMs(long delayMs) {
            this.delay = Duration.ofMillis(delayMs);
            return this;
        }

        public Builder bizKey(String bizKey) {
            this.bizKey = bizKey;
            return this;
        }

        public Builder triggeredBy(String triggeredBy) {
            this.triggeredBy = triggeredBy;
            return this;
        }

        public ResumeWorkflowRequest build() {
            return new ResumeWorkflowRequest(
                    runId, fromNodeIds, input, inputOverridden, scheduledAt, delay, bizKey, triggeredBy);
        }
    }
}
