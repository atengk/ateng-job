package io.github.atengk.job.transport.http;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.exception.NonRetryableJobException;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HandlerRegistration;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.ShardDispatchRequest;
import io.github.atengk.job.core.model.ShardDispatchResult;
import io.github.atengk.job.core.model.ShardResultPage;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.ShardingDefaults;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.transport.http.protocol.AppendLogsPayload;
import io.github.atengk.job.transport.http.protocol.AppendLogsResponse;
import io.github.atengk.job.transport.http.protocol.ClaimBatchPayload;
import io.github.atengk.job.transport.http.protocol.ClaimBatchResponse;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionPayload;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionResponse;
import io.github.atengk.job.transport.http.protocol.DispatchShardsPayload;
import io.github.atengk.job.transport.http.protocol.DispatchShardsResponse;
import io.github.atengk.job.transport.http.protocol.GetShardSummaryPayload;
import io.github.atengk.job.transport.http.protocol.GetShardSummaryResponse;
import io.github.atengk.job.transport.http.protocol.HeartbeatPayload;
import io.github.atengk.job.transport.http.protocol.HeartbeatResultPayload;
import io.github.atengk.job.transport.http.protocol.NodeDeregisterPayload;
import io.github.atengk.job.transport.http.protocol.NodeHeartbeatPayload;
import io.github.atengk.job.transport.http.protocol.QueryShardResultsPayload;
import io.github.atengk.job.transport.http.protocol.QueryShardResultsResponse;
import io.github.atengk.job.transport.http.protocol.RegisterHandlersPayload;
import io.github.atengk.job.transport.http.protocol.RegisterHandlersResponse;
import io.github.atengk.job.transport.http.protocol.RetryExecutionPayload;
import io.github.atengk.job.transport.http.protocol.RetryExecutionResponse;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 接缝一跨库实现：基于纯 JDK 17 {@link java.net.http.HttpClient} 的 {@link ExecutionTransport}。
 *
 * <p>零数据库驱动、零 Spring 强绑、零 Netty/gRPC 依赖，使远程执行节点仅凭单向出站 HTTP/HTTPS
 * 即可与多副本 {@code ateng-job-server} 完成处理器 DB-Wins 建档、非阻塞长轮询认领、批量心跳续期、
 * gzip 日志归口上报、断网幂等重试终态结算与优雅停机主动注销。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class HttpPullTransport implements ExecutionTransport, AutoCloseable {

    private static final int MAX_TRACKED_EXECUTION_GROUPS = 100_000;

    private final HttpPullTransportConfig config;
    private final WorkerHttpClient httpClient;
    // 记录认领实例对应的工作组（按插入顺序有界 LRU 淘汰最旧条目，绝不整表清空在途映射）
    private final ReentrantLock executionGroupLock = new ReentrantLock();
    private final LinkedHashMap<String, String> executionWorkerGroups = new LinkedHashMap<>();
    private volatile String lastNodeWorkerGroup;
    private volatile String lastNodeId;

    public HttpPullTransport(HttpPullTransportConfig config) {
        this(config, new WorkerHttpClient(Objects.requireNonNull(config, "config 不能为空")));
    }

    /**
     * 使用外部共享的 {@link WorkerHttpClient} 构造传输层（便于与 {@link HttpJobClient} 共享连接池、
     * 多中心熔断切流状态与机器鉴权配置）。
     *
     * @param config     传输参数配置
     * @param httpClient 共享底层 HTTP 客户端
     */
    public HttpPullTransport(HttpPullTransportConfig config, WorkerHttpClient httpClient) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient 不能为空");
        this.lastNodeWorkerGroup = config.defaultWorkerGroup();
    }

    public HttpPullTransportConfig config() {
        return config;
    }

    /**
     * 获取当前传输层使用的底层 {@link WorkerHttpClient}，供同节点 {@link HttpJobClient} 共享连接池与熔断器。
     */
    public WorkerHttpClient httpClient() {
        return httpClient;
    }

    public HubEndpointRouter router() {
        return httpClient.router();
    }

    @Override
    public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
        if (handlers == null || handlers.isEmpty()) {
            return;
        }
        String effectiveGroup = normalizeGroup(workerGroup);
        this.lastNodeId = nodeId;
        RegisterHandlersPayload payload = new RegisterHandlersPayload(nodeId, effectiveGroup, List.copyOf(handlers));
        try {
            httpClient.postJson(
                    WorkerProtocolPaths.HANDLERS_REGISTER,
                    effectiveGroup,
                    payload,
                    RegisterHandlersResponse.class,
                    config.requestTimeout(),
                    true,
                    false,
                    null);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HttpTransportException(0, "INTERRUPTED", "上报远程 JobHandler 元数据被中断", ex);
        }
    }

    @Override
    public List<ClaimedExecution> claimBatch(String nodeId,
                                             String workerGroup,
                                             Collection<String> handlerNames,
                                             long nowMs,
                                             long leaseUntilMs,
                                             int maxBatch) {
        return claimBatch(nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch, 0L);
    }

    @Override
    public List<ClaimedExecution> claimBatch(String nodeId,
                                             String workerGroup,
                                             Collection<String> handlerNames,
                                             long nowMs,
                                             long leaseUntilMs,
                                             int maxBatch,
                                             long longPollWaitMs) {
        if (handlerNames == null || handlerNames.isEmpty() || maxBatch <= 0) {
            return List.of();
        }
        String effectiveGroup = normalizeGroup(workerGroup);
        this.lastNodeId = nodeId;
        // 仅发送相对租约时长，服务端以 DatabaseSyncedClock 裁决权威时间
        long leaseDurationMs = Math.max(0L, leaseUntilMs - nowMs);
        long clampedLongPollMs = Math.max(0L, longPollWaitMs);
        ClaimBatchPayload payload = new ClaimBatchPayload(
                nodeId,
                effectiveGroup,
                new ArrayList<>(handlerNames),
                maxBatch,
                leaseDurationMs,
                clampedLongPollMs
        );
        Duration callTimeout = config.requestTimeout().plusMillis(clampedLongPollMs);
        try {
            ClaimBatchResponse response = httpClient.postJson(
                    WorkerProtocolPaths.CLAIM,
                    effectiveGroup,
                    payload,
                    ClaimBatchResponse.class,
                    callTimeout,
                    false,
                    false,
                    null);
            if (response == null || response.executions().isEmpty()) {
                return List.of();
            }
            for (ClaimedExecution claimed : response.executions()) {
                rememberExecutionGroup(claimed.id(), claimed.workerGroup());
                if (claimed.parentExecutionId() != null && !claimed.parentExecutionId().isBlank()) {
                    rememberExecutionGroup(claimed.parentExecutionId(), claimed.workerGroup());
                }
            }
            return response.executions();
        } catch (InterruptedException ex) {
            // 优雅停机中断阻塞中的长轮询：恢复中断标志并安静返回空列表
            Thread.currentThread().interrupt();
            return List.of();
        }
    }

    @Override
    public HeartbeatResponse heartbeat(HeartbeatRequest request) {
        if (request == null || request.activeLeases() == null || request.activeLeases().isEmpty()) {
            return HeartbeatResponse.empty();
        }
        this.lastNodeId = request.nodeId();
        long leaseDurationMs = request.heartbeatAt() > 0L
                ? Math.max(0L, request.renewUntil() - request.heartbeatAt())
                : 0L;

        // 按执行所属工作组拆分批量心跳（单组节点恰好 1 次往返，多组按各自组密钥隔离签名）
        Map<String, List<HeartbeatRequest.ExecutionLeaseRef>> byGroup = new LinkedHashMap<>();
        for (HeartbeatRequest.ExecutionLeaseRef ref : request.activeLeases()) {
            String group = lookupExecutionGroup(ref.executionId());
            byGroup.computeIfAbsent(group, ignored -> new ArrayList<>()).add(ref);
        }

        Set<String> cancelledIds = new LinkedHashSet<>();
        Set<String> lostLeaseIds = new LinkedHashSet<>();
        for (Map.Entry<String, List<HeartbeatRequest.ExecutionLeaseRef>> entry : byGroup.entrySet()) {
            HeartbeatPayload payload = new HeartbeatPayload(
                    request.nodeId(), entry.getKey(), entry.getValue(), leaseDurationMs);
            try {
                HeartbeatResultPayload result = httpClient.postJson(
                        WorkerProtocolPaths.HEARTBEAT,
                        entry.getKey(),
                        payload,
                        HeartbeatResultPayload.class,
                        config.requestTimeout(),
                        false,
                        false,
                        null);
                if (result != null) {
                    cancelledIds.addAll(result.cancelledIds());
                    lostLeaseIds.addAll(result.lostLeaseIds());
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new HttpTransportException(0, "INTERRUPTED", "批量续期租约心跳被中断", ex);
            }
        }
        for (String lostId : lostLeaseIds) {
            removeExecutionGroup(lostId);
        }
        return new HeartbeatResponse(Set.copyOf(cancelledIds), Set.copyOf(lostLeaseIds));
    }

    @Override
    public void appendLogs(List<ExecutionLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        Map<String, List<ExecutionLogEntry>> byGroup = new LinkedHashMap<>();
        for (ExecutionLogEntry entry : entries) {
            String group = lookupExecutionGroup(entry.executionId());
            byGroup.computeIfAbsent(group, ignored -> new ArrayList<>()).add(entry);
        }
        String nodeId = lastNodeId != null ? lastNodeId : "remote-worker";
        for (Map.Entry<String, List<ExecutionLogEntry>> entry : byGroup.entrySet()) {
            String idempotencyKey = "logs:" + UUID.randomUUID();
            AppendLogsPayload payload = new AppendLogsPayload(nodeId, entry.getKey(), entry.getValue());
            try {
                httpClient.postJson(
                        WorkerProtocolPaths.LOGS,
                        entry.getKey(),
                        payload,
                        AppendLogsResponse.class,
                        config.requestTimeout(),
                        true,
                        true,
                        idempotencyKey);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new HttpTransportException(0, "INTERRUPTED", "批量上报执行日志被中断", ex);
            }
        }
    }

    @Override
    public boolean complete(ExecutionCompletion completion) {
        return completeWithEvents(completion).settled();
    }

    @Override
    public CompleteResult completeWithEvents(ExecutionCompletion completion) {
        Objects.requireNonNull(completion, "completion 不能为空");
        String workerGroup = lookupExecutionGroup(completion.executionId());
        String idempotencyKey = "complete:" + completion.executionId() + ":"
                + completion.leaseOwner() + ":" + completion.attempt() + ":" + completion.terminalStatus().name();
        CompleteExecutionPayload payload = new CompleteExecutionPayload(
                completion.executionId(),
                workerGroup,
                completion.leaseOwner(),
                completion.attempt(),
                completion.terminalStatus(),
                completion.resultSummary(),
                completion.errorCode(),
                completion.errorMessage(),
                completion.errorStack(),
                completion.outputJson()
        );
        try {
            CompleteExecutionResponse response = httpClient.postJson(
                    WorkerProtocolPaths.COMPLETE,
                    workerGroup,
                    payload,
                    CompleteExecutionResponse.class,
                    config.requestTimeout(),
                    true,
                    false,
                    idempotencyKey);
            removeExecutionGroup(completion.executionId());
            if (response == null || !response.settled()) {
                return CompleteResult.notSettled();
            }
            return CompleteResult.accepted(response.followUpEvents());
        } catch (HttpTransportException ex) {
            if (ex.httpStatus() == 400
                    && (JobValidationException.CODE_OUTPUT_LIMIT_EXCEEDED.equals(ex.errorCode())
                    || JobValidationException.CODE_INVALID_OUTPUT_JSON.equals(ex.errorCode()))) {
                throw new JobValidationException(ex.errorCode(), ex.getMessage(), ex);
            }
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HttpTransportException(0, "INTERRUPTED", "上报执行终态被中断", ex);
        }
    }

    @Override
    public boolean retry(ExecutionRetryRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        String workerGroup = lookupExecutionGroup(request.executionId());
        long retryDelayMs = Math.max(0L, request.nextScheduledAt() - request.failedAt());
        String idempotencyKey = "retry:" + request.executionId() + ":"
                + request.leaseOwner() + ":" + request.attempt();
        RetryExecutionPayload payload = new RetryExecutionPayload(
                request.executionId(),
                workerGroup,
                request.leaseOwner(),
                request.attempt(),
                retryDelayMs,
                request.errorCode(),
                request.errorMessage(),
                request.errorStack()
        );
        try {
            RetryExecutionResponse response = httpClient.postJson(
                    WorkerProtocolPaths.RETRY,
                    workerGroup,
                    payload,
                    RetryExecutionResponse.class,
                    config.requestTimeout(),
                    true,
                    false,
                    idempotencyKey);
            boolean rescheduled = response != null && response.rescheduled();
            if (rescheduled) {
                removeExecutionGroup(request.executionId());
            }
            return rescheduled;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HttpTransportException(0, "INTERRUPTED", "上报退避重试请求被中断", ex);
        }
    }

    @Override
    public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
        Objects.requireNonNull(heartbeat, "heartbeat 不能为空");
        String workerGroup = normalizeGroup(heartbeat.workerGroup());
        this.lastNodeId = heartbeat.nodeId();
        this.lastNodeWorkerGroup = workerGroup;
        NodeHeartbeatPayload payload = new NodeHeartbeatPayload(
                heartbeat.nodeId(),
                workerGroup,
                heartbeat.hostName(),
                heartbeat.ipAddress(),
                heartbeat.rolesMask(),
                heartbeat.registeredHandlers(),
                heartbeat.maxConcurrency(),
                heartbeat.activeCount(),
                heartbeat.startedAt() > 0L ? heartbeat.startedAt() : null,
                heartbeat.runtimeMetadata()
        );
        try {
            httpClient.postJson(
                    WorkerProtocolPaths.NODE_HEARTBEAT,
                    workerGroup,
                    payload,
                    Void.class,
                    config.requestTimeout(),
                    false,
                    false,
                    null);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HttpTransportException(0, "INTERRUPTED", "上报 WorkerNode 心跳被中断", ex);
        }
    }

    @Override
    public void deregisterNode(String nodeId, long offlineAtMs) {
        deregisterNode(nodeId, offlineAtMs, false);
    }

    @Override
    public void deregisterNode(String nodeId, long offlineAtMs, boolean removeRecord) {
        if (nodeId == null || nodeId.isBlank()) {
            return;
        }
        String workerGroup = normalizeGroup(lastNodeWorkerGroup);
        NodeDeregisterPayload payload = new NodeDeregisterPayload(nodeId, workerGroup, removeRecord);
        try {
            httpClient.postJson(
                    WorkerProtocolPaths.NODE_DEREGISTER,
                    workerGroup,
                    payload,
                    Void.class,
                    config.requestTimeout(),
                    false,
                    false,
                    null);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public ShardDispatchResult dispatchShards(ShardDispatchRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        String workerGroup = lookupExecutionGroup(request.mapExecutionId());
        int firstIndex = request.items().isEmpty() ? -1 : request.items().get(0).shardIndex();
        int lastIndex = request.items().isEmpty() ? -1 : request.items().get(request.items().size() - 1).shardIndex();
        String idempotencyKey = "shards:" + request.parentExecutionId() + ":"
                + request.mapExecutionId() + ":" + request.mapAttempt() + ":"
                + firstIndex + "-" + lastIndex + ":" + request.items().size();
        DispatchShardsPayload payload = new DispatchShardsPayload(
                request.parentExecutionId(),
                request.mapExecutionId(),
                workerGroup,
                request.leaseOwner(),
                request.mapAttempt(),
                request.shardTotal(),
                request.items()
        );
        try {
            DispatchShardsResponse response = httpClient.postJson(
                    WorkerProtocolPaths.SHARDS_DISPATCH,
                    workerGroup,
                    payload,
                    DispatchShardsResponse.class,
                    config.requestTimeout(),
                    true,
                    true,
                    idempotencyKey);
            if (response == null || !response.accepted()) {
                return ShardDispatchResult.rejected();
            }
            return new ShardDispatchResult(true, response.insertedCount(), response.skippedCount());
        } catch (HttpTransportException ex) {
            if (ex.httpStatus() == 400
                    && ShardingDefaults.ERROR_CODE_SHARD_LIMIT_EXCEEDED.equals(ex.errorCode())) {
                throw new NonRetryableJobException(ex.errorCode(), ex.getMessage(), ex);
            }
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HttpTransportException(0, "INTERRUPTED", "分批幂等下发动态分片被中断", ex);
        }
    }

    @Override
    public ShardResultPage queryShardResults(String parentExecutionId, int afterShardIndex, int limit) {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            return ShardResultPage.empty(afterShardIndex);
        }
        String workerGroup = lookupExecutionGroup(parentExecutionId);
        QueryShardResultsPayload payload = new QueryShardResultsPayload(
                parentExecutionId.trim(),
                workerGroup,
                afterShardIndex,
                limit
        );
        try {
            QueryShardResultsResponse response = httpClient.postJson(
                    WorkerProtocolPaths.SHARDS_RESULTS,
                    workerGroup,
                    payload,
                    QueryShardResultsResponse.class,
                    config.requestTimeout(),
                    true,
                    false,
                    null);
            if (response == null) {
                return ShardResultPage.empty(afterShardIndex);
            }
            return new ShardResultPage(response.items(), response.nextAfterShardIndex(), response.hasMore());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HttpTransportException(0, "INTERRUPTED", "游标分页读取动态分片结果被中断", ex);
        }
    }

    @Override
    public ShardSummaryStats getShardSummary(String parentExecutionId) {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            return ShardSummaryStats.empty();
        }
        String workerGroup = lookupExecutionGroup(parentExecutionId);
        GetShardSummaryPayload payload = new GetShardSummaryPayload(parentExecutionId.trim(), workerGroup);
        try {
            GetShardSummaryResponse response = httpClient.postJson(
                    WorkerProtocolPaths.SHARDS_SUMMARY,
                    workerGroup,
                    payload,
                    GetShardSummaryResponse.class,
                    config.requestTimeout(),
                    true,
                    false,
                    null);
            return (response == null || response.summary() == null)
                    ? ShardSummaryStats.empty()
                    : response.summary();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HttpTransportException(0, "INTERRUPTED", "查询动态分片聚合统计被中断", ex);
        }
    }

    @Override
    public void close() {
        executionGroupLock.lock();
        try {
            executionWorkerGroups.clear();
        } finally {
            executionGroupLock.unlock();
        }
    }

    private String lookupExecutionGroup(String executionId) {
        if (executionId == null) {
            return config.defaultWorkerGroup();
        }
        executionGroupLock.lock();
        try {
            return executionWorkerGroups.getOrDefault(executionId, config.defaultWorkerGroup());
        } finally {
            executionGroupLock.unlock();
        }
    }

    private void removeExecutionGroup(String executionId) {
        if (executionId == null) {
            return;
        }
        executionGroupLock.lock();
        try {
            executionWorkerGroups.remove(executionId);
        } finally {
            executionGroupLock.unlock();
        }
    }

    private void rememberExecutionGroup(String executionId, String workerGroup) {
        if (executionId == null || workerGroup == null || workerGroup.isBlank()) {
            return;
        }
        String trimmed = workerGroup.trim();
        executionGroupLock.lock();
        try {
            while (executionWorkerGroups.size() >= MAX_TRACKED_EXECUTION_GROUPS) {
                Iterator<Map.Entry<String, String>> oldest = executionWorkerGroups.entrySet().iterator();
                if (!oldest.hasNext()) {
                    break;
                }
                oldest.next();
                oldest.remove();
            }
            executionWorkerGroups.put(executionId, trimmed);
        } finally {
            executionGroupLock.unlock();
        }
    }

    private String normalizeGroup(String workerGroup) {
        if (workerGroup == null || workerGroup.isBlank()) {
            return config.defaultWorkerGroup();
        }
        return workerGroup.trim();
    }
}
