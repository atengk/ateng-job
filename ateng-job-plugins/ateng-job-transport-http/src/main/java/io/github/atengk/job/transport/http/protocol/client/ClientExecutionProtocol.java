package io.github.atengk.job.transport.http.protocol.client;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.TriggerSource;

import java.util.List;

/**
 * {@code /internal/worker/client/*} 执行管控类 Wire DTO 协议集合（纯 JDK 17 {@code record}，
 * 同时兼容 {@code DefaultJobJsonCodec} 与宿主 Jackson）。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class ClientExecutionProtocol {

    private ClientExecutionProtocol() {
    }

    /**
     * 远程显式非同事务入队请求（{@code POST /internal/worker/client/enqueue}）。
     *
     * <p>参数快照已由客户端预序列化为 JSON 文本；{@code paramsSpecified=true} 且 {@code paramsJson=null}
     * 表示显式清空入参（对应 {@code new RawJson("")}），不继承定义 {@code defaultParams}。
     * 当调用方使用相对延迟时以 {@code delayMs} 传递，由服务端 {@code DatabaseSyncedClock} 裁决最终 {@code scheduledAt}。</p>
     */
    public record EnqueuePayload(
            String tenantId,
            String definitionKey,
            String paramsJson,
            boolean paramsSpecified,
            Long scheduledAt,
            Long delayMs,
            String bizKey,
            String triggeredBy,
            TriggerSource triggerSource,
            BizKeyConflictPolicy conflictPolicy,
            String traceParent
    ) {
        public EnqueuePayload(String tenantId,
                              String definitionKey,
                              String paramsJson,
                              Long scheduledAt,
                              Long delayMs,
                              String bizKey,
                              String triggeredBy,
                              TriggerSource triggerSource,
                              BizKeyConflictPolicy conflictPolicy,
                              String traceParent) {
            this(tenantId, definitionKey, paramsJson, paramsJson != null, scheduledAt, delayMs,
                    bizKey, triggeredBy, triggerSource, conflictPolicy, traceParent);
        }
    }

    /**
     * 远程入队响应，返回新建或命中的活跃 {@code executionId}。
     */
    public record EnqueueResponse(String executionId) {
    }

    /**
     * 按租户域、定义键与活跃 {@code bizKey} 取消执行请求。
     */
    public record CancelByBizKeyPayload(String tenantId, String definitionKey, String bizKey) {
    }

    /**
     * 按执行实例 ID 取消活跃执行请求。
     */
    public record CancelByIdPayload(String executionId) {
    }

    /**
     * 取消执行结果响应。
     */
    public record CancelResponse(CancelResult result) {
    }

    /**
     * 单执行实例 ID 查询请求（用于快照查询、热表活跃探测与子执行列表查询）。
     */
    public record ExecutionIdPayload(String executionId) {
    }

    /**
     * 执行快照查询响应。
     */
    public record ExecutionLookupResponse(boolean found, JobExecution execution) {
    }

    /**
     * 热表活跃态探测响应。
     */
    public record ExecutionActiveResponse(boolean active) {
    }

    /**
     * 按游标查询结构化执行日志请求。
     */
    public record QueryLogsPayload(String executionId, int attempt, long afterSeq, int limit) {
    }

    /**
     * 结构化执行日志列表响应。
     */
    public record QueryLogsResponse(List<ExecutionLogEntry> entries) {
        public QueryLogsResponse {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }
    }

    /**
     * 按租户与定义键查询历史执行实例列表请求。
     */
    public record FindExecutionsByDefinitionPayload(String tenantId, String definitionKey, int limit) {
    }

    /**
     * 执行实例列表响应。
     */
    public record ExecutionListResponse(List<JobExecution> executions) {
        public ExecutionListResponse {
            executions = executions == null ? List.of() : List.copyOf(executions);
        }
    }

    /**
     * 远程人工重跑执行实例请求（{@code paramsSpecified=false} 时服务端严格沿用原执行快照；
     * {@code paramsSpecified=true} 且 {@code paramsJson=null} 表示显式清空入参）。
     */
    public record RerunExecutionPayload(
            String executionId,
            String paramsJson,
            boolean paramsSpecified,
            Long scheduledAt,
            Long delayMs,
            String bizKey,
            String triggeredBy,
            String traceParent
    ) {
        public RerunExecutionPayload(String executionId,
                                     String paramsJson,
                                     Long scheduledAt,
                                     Long delayMs,
                                     String bizKey,
                                     String triggeredBy,
                                     String traceParent) {
            this(executionId, paramsJson, paramsJson != null, scheduledAt, delayMs, bizKey, triggeredBy, traceParent);
        }
    }

    /**
     * 远程分页筛选查询动态切片子分片及聚合进度请求（{@code POST /internal/worker/client/executions/shards/query}）。
     */
    public record QueryShardsPayload(
            String parentExecutionId,
            JobExecutionStatus status,
            int page,
            int size
    ) {
    }

    /**
     * 远程分页动态切片子分片与聚合进度响应。
     */
    public record QueryShardsResponse(
            String parentExecutionId,
            JobExecutionStatus parentStatus,
            String resumedFromExecutionId,
            ShardSummaryStats summary,
            double progressPercent,
            int page,
            int size,
            long total,
            List<JobExecution> items
    ) {
        public QueryShardsResponse {
            summary = summary != null ? summary : ShardSummaryStats.empty();
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /**
     * 远程不可变「续跑失败分片」请求（{@code POST /internal/worker/client/executions/shards/resume}）。
     */
    public record ResumeShardingPayload(
            String parentExecutionId,
            Long scheduledAt,
            Long delayMs,
            String bizKey,
            String triggeredBy,
            String traceParent
    ) {
    }
}
