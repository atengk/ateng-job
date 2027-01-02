package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HandlerRegistration;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.NodeIdentitySupport;
import io.github.atengk.job.core.model.ShardDispatchItem;
import io.github.atengk.job.core.model.ShardDispatchRequest;
import io.github.atengk.job.core.model.ShardDispatchResult;
import io.github.atengk.job.core.model.ShardResultPage;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.ShardingDefaults;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.schedule.JobDefinitionLifecycleCoordinator;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.store.DefinitionRevisionStore;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.async.DeferredResult;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * {@code ateng-job-server} 跨库远程执行节点核心编排服务。
 *
 * <p>核心不变量：</p>
 * <ul>
 *   <li><strong>单一时钟主权</strong>：全链路认领、续期、重试、终态结算、日志时间戳与节点心跳/注销
 *       一律由服务端 {@code DatabaseSyncedClock} 裁决，彻底忽略远程执行节点墙上时钟；</li>
 *   <li><strong>工作组纵深防越权</strong>：除核验请求载荷 {@code workerGroup} 外，对涉及具体
 *       {@code executionId} 或 {@code nodeId} 的操作均复核持久化归属工作组与已鉴权主体一致；</li>
 *   <li><strong>断网幂等重放</strong>：{@code complete} 在热表已删但冷表已由同一
 *       {@code (leaseOwner, attempt, terminalStatus)} 落定时按幂等成功返回且不重复发告警；
 *       {@code retry} 结合 {@code Idempotency-Key} 缓存与冷表态判定跨副本安全重放。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerTransportService {

    private static final Logger log = LoggerFactory.getLogger(WorkerTransportService.class);
    private static final long IDEMPOTENCY_TTL_MS = 10L * 60_000L;
    private static final int MAX_IDEMPOTENCY_ENTRIES = 10_000;

    private final Clock clock;
    private final UuidV7Generator idGenerator;
    private final ExecutionTransport localTransport;
    private final JobDefinitionStore definitionStore;
    private final JobExecutionStore executionStore;
    private final WorkerNodeStore workerNodeStore;
    private final ScheduleWakeupNotifier wakeupNotifier;
    private final ExecutionEventSink eventSink;
    private final JobJsonCodec jsonCodec;
    private final TriggerScheduleCalculator scheduleCalculator;
    private final JobDefinitionLifecycleCoordinator definitionCoordinator;
    private final WorkerLongPollClaimService longPollClaimService;
    private final long defaultLeaseDurationMs;
    private final long minLeaseDurationMs;
    private final long maxLeaseDurationMs;
    private final int maxOutputBytes;
    private final int maxShards;
    private final int maxShardPayloadBytes;
    private final int maxDispatchBatchSize;

    private final BoundedTtlCache<String, CompleteFingerprint> completeIdempotencyCache =
            new BoundedTtlCache<>(MAX_IDEMPOTENCY_ENTRIES);
    private final BoundedTtlCache<String, RetryFingerprint> retryIdempotencyCache =
            new BoundedTtlCache<>(MAX_IDEMPOTENCY_ENTRIES);
    private final BoundedTtlCache<String, DispatchShardsFingerprint> dispatchShardsIdempotencyCache =
            new BoundedTtlCache<>(MAX_IDEMPOTENCY_ENTRIES);

    public WorkerTransportService(Clock clock,
                                  ExecutionTransport localTransport,
                                  JobDefinitionStore definitionStore,
                                  JobExecutionStore executionStore,
                                  WorkerNodeStore workerNodeStore,
                                  ScheduleWakeupNotifier wakeupNotifier,
                                  ExecutionEventSink eventSink,
                                  JobJsonCodec jsonCodec,
                                  WorkerLongPollClaimService longPollClaimService,
                                  long defaultLeaseDurationMs,
                                  long minLeaseDurationMs,
                                  long maxLeaseDurationMs) {
        this(clock, localTransport, definitionStore, executionStore, workerNodeStore,
                DefinitionRevisionStore.noop(), wakeupNotifier, eventSink, jsonCodec,
                longPollClaimService, defaultLeaseDurationMs, minLeaseDurationMs, maxLeaseDurationMs);
    }

    public WorkerTransportService(Clock clock,
                                  ExecutionTransport localTransport,
                                  JobDefinitionStore definitionStore,
                                  JobExecutionStore executionStore,
                                  WorkerNodeStore workerNodeStore,
                                  DefinitionRevisionStore definitionRevisionStore,
                                  ScheduleWakeupNotifier wakeupNotifier,
                                  ExecutionEventSink eventSink,
                                  JobJsonCodec jsonCodec,
                                  WorkerLongPollClaimService longPollClaimService,
                                  long defaultLeaseDurationMs,
                                  long minLeaseDurationMs,
                                  long maxLeaseDurationMs) {
        this(clock, localTransport, definitionStore, executionStore, workerNodeStore,
                definitionRevisionStore, wakeupNotifier, eventSink, jsonCodec, longPollClaimService,
                defaultLeaseDurationMs, minLeaseDurationMs, maxLeaseDurationMs, JobResult.DEFAULT_MAX_OUTPUT_BYTES);
    }

    public WorkerTransportService(Clock clock,
                                  ExecutionTransport localTransport,
                                  JobDefinitionStore definitionStore,
                                  JobExecutionStore executionStore,
                                  WorkerNodeStore workerNodeStore,
                                  DefinitionRevisionStore definitionRevisionStore,
                                  ScheduleWakeupNotifier wakeupNotifier,
                                  ExecutionEventSink eventSink,
                                  JobJsonCodec jsonCodec,
                                  WorkerLongPollClaimService longPollClaimService,
                                  long defaultLeaseDurationMs,
                                  long minLeaseDurationMs,
                                  long maxLeaseDurationMs,
                                  int maxOutputBytes) {
        this(clock, localTransport, definitionStore, executionStore, workerNodeStore,
                definitionRevisionStore, wakeupNotifier, eventSink, jsonCodec, longPollClaimService,
                defaultLeaseDurationMs, minLeaseDurationMs, maxLeaseDurationMs, maxOutputBytes,
                ShardingDefaults.DEFAULT_MAX_SHARDS,
                ShardingDefaults.DEFAULT_MAX_SHARD_PAYLOAD_BYTES,
                ShardingDefaults.DEFAULT_DISPATCH_BATCH_SIZE);
    }

    public WorkerTransportService(Clock clock,
                                  ExecutionTransport localTransport,
                                  JobDefinitionStore definitionStore,
                                  JobExecutionStore executionStore,
                                  WorkerNodeStore workerNodeStore,
                                  DefinitionRevisionStore definitionRevisionStore,
                                  ScheduleWakeupNotifier wakeupNotifier,
                                  ExecutionEventSink eventSink,
                                  JobJsonCodec jsonCodec,
                                  WorkerLongPollClaimService longPollClaimService,
                                  long defaultLeaseDurationMs,
                                  long minLeaseDurationMs,
                                  long maxLeaseDurationMs,
                                  int maxOutputBytes,
                                  int maxShards,
                                  int maxShardPayloadBytes,
                                  int maxDispatchBatchSize) {
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.idGenerator = new UuidV7Generator(clock);
        this.localTransport = Objects.requireNonNull(localTransport, "localTransport 不能为空");
        this.definitionStore = Objects.requireNonNull(definitionStore, "definitionStore 不能为空");
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore 不能为空");
        this.workerNodeStore = Objects.requireNonNull(workerNodeStore, "workerNodeStore 不能为空");
        this.wakeupNotifier = Objects.requireNonNull(wakeupNotifier, "wakeupNotifier 不能为空");
        this.eventSink = eventSink != null ? eventSink : ExecutionEventSink.noop();
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.scheduleCalculator = new TriggerScheduleCalculator(this.jsonCodec);
        this.definitionCoordinator = new JobDefinitionLifecycleCoordinator(
                this.clock,
                this.idGenerator,
                this.definitionStore,
                ExclusionCalendarStore.noop(),
                definitionRevisionStore != null ? definitionRevisionStore : DefinitionRevisionStore.noop(),
                this.jsonCodec,
                this.scheduleCalculator
        );
        this.longPollClaimService = Objects.requireNonNull(longPollClaimService, "longPollClaimService 不能为空");
        this.minLeaseDurationMs = Math.max(1_000L, minLeaseDurationMs);
        this.maxLeaseDurationMs = Math.max(this.minLeaseDurationMs, maxLeaseDurationMs);
        this.defaultLeaseDurationMs = clampLeaseDuration(defaultLeaseDurationMs);
        this.maxOutputBytes = maxOutputBytes > 0 ? maxOutputBytes : JobResult.DEFAULT_MAX_OUTPUT_BYTES;
        this.maxShards = maxShards > 0 ? maxShards : ShardingDefaults.DEFAULT_MAX_SHARDS;
        this.maxShardPayloadBytes = maxShardPayloadBytes > 0
                ? maxShardPayloadBytes
                : ShardingDefaults.DEFAULT_MAX_SHARD_PAYLOAD_BYTES;
        this.maxDispatchBatchSize = maxDispatchBatchSize > 0
                ? maxDispatchBatchSize
                : ShardingDefaults.DEFAULT_DISPATCH_BATCH_SIZE;
    }

    /**
     * 受理远程节点启动期上报的本地 {@code JobHandler} 列表，沿用统一 DB-Wins 规则按
     * {@code (tenantId, handlerName)} 幂等建档。
     */
    public RegisterHandlersResponse registerHandlers(AuthenticatedWorker auth, RegisterHandlersPayload payload) {
        requirePayload(payload, "handlers/register");
        String nodeId = requireValidNodeId(payload.nodeId(), "nodeId");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);

        long nowMs = clock.millis();
        int registered = 0;
        int skipped = 0;
        for (HandlerRegistration reg : payload.handlers()) {
            if (reg == null) {
                continue;
            }
            String regGroup = JobInputValidator.requireNonBlankWithinLength(
                    reg.workerGroup(), "handlers.workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
            if (!workerGroup.equals(regGroup)) {
                throw WorkerRequestException.forbidden(
                        "WORKER_GROUP_FORBIDDEN",
                        "处理器 [" + reg.handlerName() + "] 声明的工作组 [" + regGroup + "] 与请求工作组 [" + workerGroup + "] 不一致");
            }
            auth.requireAllowedWorkerGroup(regGroup);

            String tenantId = JobInputValidator.defaultOrWithinLength(
                    reg.tenantId(), TenantScope.DEFAULT_ID, "handler.tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
            String handlerName = JobInputValidator.requireNonBlankWithinLength(
                    reg.handlerName(), "handler.handlerName", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
            String displayName = JobInputValidator.defaultOrWithinLength(
                    reg.displayName(), handlerName, "handler.displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
            String description = JobInputValidator.validateOptionalWithinLength(
                    reg.description(), "handler.description", JobInputValidator.MAX_DESCRIPTION_LENGTH);
            JobInputValidator.requireWithinLength(
                    reg.triggerConfig(), "handler.triggerConfig", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
            JobInputValidator.requireWithinLength(
                    reg.defaultParams(), "handler.defaultParams", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
            JobInputValidator.requireWithinLength(
                    reg.paramsSchema(), "handler.paramsSchema", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);

            Long initialNextFireAt = scheduleCalculator.computeInitialNextFireAt(
                    reg.triggerType(), reg.triggerConfig(), nowMs);
            String workerActor = formatWorkerActor(nodeId);
            JobDefinition definition = new JobDefinition(
                    idGenerator.generate(),
                    tenantId,
                    handlerName,
                    regGroup,
                    handlerName,
                    displayName,
                    description,
                    reg.triggerType(),
                    reg.triggerConfig(),
                    reg.defaultParams(),
                    reg.paramsSchema(),
                    reg.overlappingPolicy(),
                    reg.misfirePolicy(),
                    reg.misfireThresholdMs(),
                    reg.maxConcurrency(),
                    reg.maxQueueSize(),
                    0,
                    reg.maxRetries(),
                    reg.retryBackoffMs(),
                    reg.failoverMaxRetries(),
                    reg.timeoutMs(),
                    reg.enabled(),
                    initialNextFireAt,
                    null,
                    0,
                    reg.alertFailureThreshold(),
                    reg.alertCooldownMs(),
                    null,
                    0,
                    null,
                    DefinitionSource.CODE,
                    workerActor,
                    0L,
                    nowMs,
                    nowMs,
                    reg.executionMode(),
                    reg.shardMaxConcurrency(),
                    reg.shardFailFast(),
                    reg.shardReduceOnPartialFailure()
            );
            if (definitionCoordinator.registerCodeDefinitionIfAbsent(definition, workerActor)) {
                registered++;
            } else {
                skipped++;
            }
        }
        return new RegisterHandlersResponse(registered, skipped);
    }

    /**
     * 受理跨库非阻塞长轮询认领请求，所有认领与租约时间均以服务端 {@code DatabaseSyncedClock} 生成。
     */
    public DeferredResult<ClaimBatchResponse> claimBatch(AuthenticatedWorker auth, ClaimBatchPayload payload) {
        requirePayload(payload, "claim");
        String nodeId = requireValidNodeId(payload.nodeId(), "nodeId");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);

        List<String> handlers = payload.handlerNames();
        if (handlers.isEmpty() || payload.maxBatch() <= 0) {
            DeferredResult<ClaimBatchResponse> immediateEmpty = new DeferredResult<>();
            immediateEmpty.setResult(ClaimBatchResponse.empty(clock.millis()));
            return immediateEmpty;
        }
        long effectiveLeaseMs = resolveLeaseDuration(payload.leaseDurationMs());
        int maxBatch = payload.maxBatch();
        return longPollClaimService.claimAsync(workerGroup, payload.longPollWaitMs(), () -> {
            long serverNowMs = clock.millis();
            long leaseUntilMs = saturatedAdd(serverNowMs, effectiveLeaseMs);
            return localTransport.claimBatch(nodeId, workerGroup, handlers, serverNowMs, leaseUntilMs, maxBatch);
        });
    }

    /**
     * 批量续期远程执行节点的活跃租约并返回协作式取消与失权集合。
     */
    public HeartbeatResultPayload heartbeat(AuthenticatedWorker auth, HeartbeatPayload payload) {
        requirePayload(payload, "heartbeat");
        String nodeId = requireValidNodeId(payload.nodeId(), "nodeId");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);

        long serverNowMs = clock.millis();
        if (payload.activeLeases().isEmpty()) {
            return new HeartbeatResultPayload(List.of(), List.of(), serverNowMs);
        }
        if (auth.boundWorkerGroup() != null) {
            for (HeartbeatRequest.ExecutionLeaseRef ref : payload.activeLeases()) {
                if (ref != null && ref.executionId() != null && !ref.executionId().isBlank()) {
                    verifyExecutionBelongsToAuthGroup(auth, ref.executionId());
                }
            }
        }
        long effectiveLeaseMs = resolveLeaseDuration(payload.leaseDurationMs());
        long renewUntilMs = saturatedAdd(serverNowMs, effectiveLeaseMs);
        HeartbeatResponse response = localTransport.heartbeat(
                new HeartbeatRequest(nodeId, payload.activeLeases(), renewUntilMs, serverNowMs));
        return new HeartbeatResultPayload(
                response.cancelledIds() == null ? List.of() : new ArrayList<>(response.cancelledIds()),
                response.lostLeaseIds() == null ? List.of() : new ArrayList<>(response.lostLeaseIds()),
                serverNowMs
        );
    }

    /**
     * 受理远程节点批量上报的结构化执行日志并统一归口至中心 {@code JobLogStore}。
     */
    public AppendLogsResponse appendLogs(AuthenticatedWorker auth, AppendLogsPayload payload) {
        requirePayload(payload, "logs");
        requireValidNodeId(payload.nodeId(), "nodeId");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);

        List<ExecutionLogEntry> rawEntries = payload.entries();
        if (rawEntries.isEmpty()) {
            return new AppendLogsResponse(0);
        }
        if (auth.boundWorkerGroup() != null) {
            Set<String> checkedIds = new LinkedHashSet<>();
            for (ExecutionLogEntry entry : rawEntries) {
                if (entry != null && entry.executionId() != null && checkedIds.add(entry.executionId())) {
                    verifyExistingExecutionBelongsToAuthGroup(auth, entry.executionId());
                }
            }
        }
        // 统一以服务端时钟归口日志时间，防止偏移时钟导致 Retention 误删或乱序
        long serverNowMs = clock.millis();
        List<ExecutionLogEntry> normalized = new ArrayList<>(rawEntries.size());
        for (ExecutionLogEntry entry : rawEntries) {
            if (entry == null) {
                continue;
            }
            normalized.add(new ExecutionLogEntry(
                    entry.executionId(),
                    entry.attempt(),
                    entry.seq(),
                    entry.tenantId(),
                    entry.level(),
                    serverNowMs,
                    entry.message()
            ));
        }
        localTransport.appendLogs(normalized);
        return new AppendLogsResponse(normalized.size());
    }

    /**
     * 受理远程节点终态结算：校验 {@code (leaseOwner, attempt)} Fencing 与跨组边界，
     * 对热表已删但冷表已由同一 {@code (leaseOwner, attempt, terminalStatus)} 落定的断网重放返回幂等成功。
     */
    public CompleteExecutionResponse complete(AuthenticatedWorker auth,
                                              CompleteExecutionPayload payload,
                                              String idempotencyKey) {
        requirePayload(payload, "complete");
        String executionId = requireNonBlank(payload.executionId(), "executionId");
        String leaseOwner = requireValidNodeId(payload.leaseOwner(), "leaseOwner");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);
        if (payload.attempt() < 1) {
            throw WorkerRequestException.badRequest("INVALID_ARGUMENT", "attempt 必须 >= 1");
        }
        if (payload.terminalStatus() == null || !payload.terminalStatus().isTerminal()) {
            throw WorkerRequestException.badRequest("INVALID_ARGUMENT", "terminalStatus 必须为终态");
        }
        String normalizedOutput;
        try {
            normalizedOutput = JobInputValidator.validateOutputJson(jsonCodec, payload.outputJson(), maxOutputBytes);
        } catch (JobValidationException ex) {
            throw WorkerRequestException.badRequest(ex.errorCode(), ex.getMessage());
        }

        Optional<JobExecution> beforeSnapshot = executionStore.findById(executionId);
        if (beforeSnapshot.isPresent()) {
            auth.requireAllowedWorkerGroup(beforeSnapshot.get().workerGroup());
        }

        long serverNowMs = clock.millis();
        ExecutionCompletion serverCompletion = new ExecutionCompletion(
                executionId,
                leaseOwner,
                payload.attempt(),
                payload.terminalStatus(),
                serverNowMs,
                payload.resultSummary(),
                payload.errorCode(),
                payload.errorMessage(),
                payload.errorStack(),
                normalizedOutput
        );
        CompleteResult result = localTransport.completeWithEvents(serverCompletion);
        String normalizedKey = trimToNull(idempotencyKey);
        if (result.settled()) {
            if (normalizedKey != null) {
                completeIdempotencyCache.put(
                        normalizedKey,
                        new CompleteFingerprint(
                                executionId, leaseOwner, payload.attempt(), payload.terminalStatus(), normalizedOutput),
                        serverNowMs,
                        serverNowMs + IDEMPOTENCY_TTL_MS);
            }
            String effectiveGroup = beforeSnapshot.map(JobExecution::workerGroup).orElse(workerGroup);
            emitTerminalEvents(beforeSnapshot.orElse(null), serverCompletion, result.followUpEvents());
            Set<String> groupsToWake = new LinkedHashSet<>();
            groupsToWake.add(effectiveGroup);
            groupsToWake.addAll(result.wakeupWorkerGroups());
            for (String group : groupsToWake) {
                wakeupNotifier.notifyDue(group);
            }
            return new CompleteExecutionResponse(true, false, result.followUpEvents(), serverNowMs);
        }

        // 断网重放幂等核查：
        // 1) 同节点命中同 Idempotency-Key 精确指纹直接放行；
        // 2) 跨副本切流时核查冷表：热表已删且冷表由同一 (leaseOwner, attempt, terminalStatus) 落定，
        //    且排除调度器超时回收写下的 LEASE_EXPIRED 撞车僵尸节点迟报
        if (isCompleteIdempotentReplay(normalizedKey, payload, normalizedOutput, serverNowMs)) {
            log.debug("远程终态上报命中幂等重放: executionId={}, leaseOwner={}, attempt={}, status={}, idempotencyKey={}",
                    executionId, leaseOwner, payload.attempt(), payload.terminalStatus(), normalizedKey);
            return new CompleteExecutionResponse(true, true, List.of(), serverNowMs);
        }
        return new CompleteExecutionResponse(false, false, List.of(), serverNowMs);
    }

    /**
     * 受理远程节点业务退避重试回拨，支持 {@code Idempotency-Key} 断网安全重放。
     */
    public RetryExecutionResponse retry(AuthenticatedWorker auth,
                                        RetryExecutionPayload payload,
                                        String idempotencyKey) {
        requirePayload(payload, "retry");
        String executionId = requireNonBlank(payload.executionId(), "executionId");
        String leaseOwner = requireValidNodeId(payload.leaseOwner(), "leaseOwner");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);
        if (payload.attempt() < 1) {
            throw WorkerRequestException.badRequest("INVALID_ARGUMENT", "attempt 必须 >= 1");
        }

        Optional<JobExecution> beforeSnapshot = executionStore.findById(executionId);
        if (beforeSnapshot.isPresent()) {
            auth.requireAllowedWorkerGroup(beforeSnapshot.get().workerGroup());
        }

        long serverNowMs = clock.millis();
        long delayMs = Math.max(0L, payload.retryDelayMs());
        long nextScheduledAt = saturatedAdd(serverNowMs, delayMs);
        ExecutionRetryRequest serverRequest = new ExecutionRetryRequest(
                executionId,
                leaseOwner,
                payload.attempt(),
                nextScheduledAt,
                serverNowMs,
                payload.errorCode(),
                payload.errorMessage(),
                payload.errorStack()
        );
        boolean rescheduled = localTransport.retry(serverRequest);
        String normalizedKey = trimToNull(idempotencyKey);
        if (rescheduled) {
            if (normalizedKey != null) {
                recordRetryIdempotency(normalizedKey, executionId, leaseOwner, payload.attempt(), serverNowMs);
            }
            // 仅零退避重试在当下立即唤醒；存在退避延迟的重试由调度循环在到期瞬间触发唤醒，避免提前惊醒长轮询空领
            if (delayMs <= 0L) {
                String effectiveGroup = beforeSnapshot.map(JobExecution::workerGroup).orElse(workerGroup);
                wakeupNotifier.notifyDue(effectiveGroup);
            }
            return new RetryExecutionResponse(true, false, serverNowMs);
        }

        if (normalizedKey != null && isRetryIdempotentReplay(normalizedKey, payload, serverNowMs)) {
            return new RetryExecutionResponse(true, true, serverNowMs);
        }
        return new RetryExecutionResponse(false, false, serverNowMs);
    }

    /**
     * 登记远程 {@code WorkerNode} 在线存活心跳，强制以服务端时钟落盘并标记 {@code transport_mode = HTTP_PULL}。
     */
    public void registerNodeHeartbeat(AuthenticatedWorker auth, NodeHeartbeatPayload payload) {
        requirePayload(payload, "node/heartbeat");
        String nodeId = requireValidNodeId(payload.nodeId(), "nodeId");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);

        // 防跨组劫持：若该 nodeId 已登记归属其他工作组，严禁 A 组密钥覆盖其 worker_group 后越权注销
        Optional<WorkerNodeInfo> existingNode = workerNodeStore.findByNodeId(nodeId);
        if (existingNode.isPresent()) {
            auth.requireAllowedWorkerGroup(existingNode.get().workerGroup());
        }

        long serverNowMs = clock.millis();
        boolean hasWorkerRole = io.github.atengk.job.core.model.NodeRole.hasRole(
                payload.rolesMask(), io.github.atengk.job.core.model.NodeRole.WORKER);
        int reportedMaxConcurrency = hasWorkerRole ? Math.max(1, payload.maxConcurrency()) : 0;
        int reportedActiveCount = hasWorkerRole ? Math.max(0, payload.activeCount()) : 0;
        // 严守 Server 单一时钟主权（ADR-0010）：新节点注册、从 OFFLINE 恢复上线或进程环境元数据（如 PID）变化时，
        // 以服务端权威时钟刷新 started_at；稳定运行期传 0L 保留数据库既有 started_at
        long effectiveStartedAt;
        if (existingNode.isEmpty() || existingNode.get().status() == io.github.atengk.job.core.model.WorkerNodeStatus.OFFLINE) {
            effectiveStartedAt = serverNowMs;
        } else if (payload.runtimeMetadata() != null
                && !payload.runtimeMetadata().equals(existingNode.get().runtimeMetadata())) {
            effectiveStartedAt = serverNowMs;
        } else {
            effectiveStartedAt = 0L;
        }
        WorkerNodeHeartbeat heartbeat = new WorkerNodeHeartbeat(
                nodeId,
                workerGroup,
                payload.hostName(),
                payload.ipAddress(),
                payload.rolesMask(),
                payload.registeredHandlers(),
                reportedMaxConcurrency,
                reportedActiveCount,
                effectiveStartedAt,
                serverNowMs,
                WorkerTransportMode.HTTP_PULL,
                payload.runtimeMetadata()
        );
        localTransport.registerNodeHeartbeat(heartbeat);
    }

    /**
     * 优雅停机时主动注销远程 {@code WorkerNode}（默认标记为 {@code OFFLINE (GRACEFUL_SHUTDOWN)} 并清零在途并发计数，
     * 或按 {@code removeRecord} 标志直接物理移除节点记录）。
     */
    public void deregisterNode(AuthenticatedWorker auth, NodeDeregisterPayload payload) {
        requirePayload(payload, "node/deregister");
        String nodeId = requireValidNodeId(payload.nodeId(), "nodeId");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);

        Optional<WorkerNodeInfo> existing = workerNodeStore.findByNodeId(nodeId);
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
        localTransport.deregisterNode(nodeId, clock.millis(), Boolean.TRUE.equals(payload.removeRecord()));
    }

    /**
     * 受理远程 {@code SHARD_MAP} 阶段分批幂等提交子分片请求：
     * 服务端双重校验工作组归属、总分片数上限、单批条数与单分片字节上限，并以服务端权威时钟落盘。
     */
    public DispatchShardsResponse dispatchShards(AuthenticatedWorker auth,
                                                 DispatchShardsPayload payload,
                                                 String idempotencyKey) {
        requirePayload(payload, "shards/dispatch");
        String parentExecutionId = requireNonBlank(payload.parentExecutionId(), "parentExecutionId");
        String mapExecutionId = requireNonBlank(payload.mapExecutionId(), "mapExecutionId");
        String leaseOwner = requireValidNodeId(payload.leaseOwner(), "leaseOwner");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);
        if (payload.mapAttempt() < 1) {
            throw WorkerRequestException.badRequest("INVALID_ARGUMENT", "mapAttempt 必须 >= 1");
        }
        if (payload.shardTotal() < 0 || payload.shardTotal() > maxShards) {
            throw WorkerRequestException.badRequest(
                    ShardingDefaults.ERROR_CODE_SHARD_LIMIT_EXCEEDED,
                    "分片总数超出服务端护栏上限: shardTotal=" + payload.shardTotal() + ", maxShards=" + maxShards);
        }
        List<ShardDispatchItem> items = payload.items();
        if (items.size() > maxDispatchBatchSize) {
            throw WorkerRequestException.badRequest(
                    ShardingDefaults.ERROR_CODE_SHARD_LIMIT_EXCEEDED,
                    "单批拆片条数超出上限: actual=" + items.size() + ", maxBatchSize=" + maxDispatchBatchSize);
        }
        for (ShardDispatchItem item : items) {
            if (item == null) {
                throw WorkerRequestException.badRequest("INVALID_ARGUMENT", "分片项不能为空");
            }
            if (item.shardIndex() < 0 || (payload.shardTotal() > 0 && item.shardIndex() >= payload.shardTotal())) {
                throw WorkerRequestException.badRequest(
                        "INVALID_ARGUMENT",
                        "分片序号越界: shardIndex=" + item.shardIndex() + ", shardTotal=" + payload.shardTotal());
            }
            String snapshot = item.paramsSnapshot();
            if (snapshot != null) {
                int bytes = snapshot.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                if (bytes > maxShardPayloadBytes) {
                    throw WorkerRequestException.badRequest(
                            ShardingDefaults.ERROR_CODE_SHARD_LIMIT_EXCEEDED,
                            "单分片载荷超出服务端字节上限: shardIndex=" + item.shardIndex()
                                    + ", actualBytes=" + bytes + ", maxBytes=" + maxShardPayloadBytes);
                }
            }
        }

        // 纵深防越权：核验 SHARD_PARENT 与 SHARD_MAP 均属于当前授权工作组
        verifyExistingExecutionBelongsToAuthGroup(auth, parentExecutionId);
        verifyExistingExecutionBelongsToAuthGroup(auth, mapExecutionId);

        long serverNowMs = clock.millis();
        int firstShardIndex = items.isEmpty() ? -1 : items.get(0).shardIndex();
        int lastShardIndex = items.isEmpty() ? -1 : items.get(items.size() - 1).shardIndex();
        String normalizedKey = trimToNull(idempotencyKey);
        if (normalizedKey != null) {
            DispatchShardsFingerprint cached = dispatchShardsIdempotencyCache.getIfValid(normalizedKey, serverNowMs);
            if (cached != null
                    && cached.parentExecutionId.equals(parentExecutionId)
                    && cached.mapExecutionId.equals(mapExecutionId)
                    && cached.leaseOwner.equals(leaseOwner)
                    && cached.mapAttempt == payload.mapAttempt()
                    && cached.shardTotal == payload.shardTotal()
                    && cached.itemCount == items.size()
                    && cached.firstShardIndex == firstShardIndex
                    && cached.lastShardIndex == lastShardIndex) {
                return new DispatchShardsResponse(true, 0, items.size(), serverNowMs);
            }
        }

        ShardDispatchResult result = localTransport.dispatchShards(new ShardDispatchRequest(
                parentExecutionId,
                mapExecutionId,
                leaseOwner,
                payload.mapAttempt(),
                payload.shardTotal(),
                items,
                serverNowMs
        ));
        if (result.accepted()) {
            if (normalizedKey != null) {
                dispatchShardsIdempotencyCache.put(
                        normalizedKey,
                        new DispatchShardsFingerprint(
                                parentExecutionId, mapExecutionId, leaseOwner, payload.mapAttempt(),
                                payload.shardTotal(), items.size(), firstShardIndex, lastShardIndex),
                        serverNowMs,
                        serverNowMs + IDEMPOTENCY_TTL_MS);
            }
            if (result.insertedCount() > 0) {
                Optional<JobExecution> parentOpt = executionStore.findById(parentExecutionId);
                String effectiveGroup = parentOpt.map(JobExecution::workerGroup).orElse(workerGroup);
                wakeupNotifier.notifyDue(effectiveGroup);
            }
        }
        return new DispatchShardsResponse(
                result.accepted(), result.insertedCount(), result.duplicateCount(), serverNowMs);
    }

    /**
     * 受理远程 {@code SHARD_REDUCE} 阶段游标分页拉取分片结果与受控 {@code output_json} 请求。
     */
    public QueryShardResultsResponse queryShardResults(AuthenticatedWorker auth, QueryShardResultsPayload payload) {
        requirePayload(payload, "shards/results");
        String parentExecutionId = requireNonBlank(payload.parentExecutionId(), "parentExecutionId");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);
        verifyExistingExecutionBelongsToAuthGroup(auth, parentExecutionId);

        int effectiveLimit = payload.limit() > 0
                ? Math.min(payload.limit(), ShardingDefaults.MAX_REDUCE_PAGE_SIZE)
                : ShardingDefaults.DEFAULT_REDUCE_PAGE_SIZE;
        ShardResultPage page = localTransport.queryShardResults(
                parentExecutionId, payload.afterShardIndex(), effectiveLimit);
        return new QueryShardResultsResponse(
                page.items(), page.nextAfterShardIndex(), page.hasMore(), clock.millis());
    }

    /**
     * 受理远程 {@code SHARD_REDUCE} 阶段查询父汇总分片聚合统计请求。
     */
    public GetShardSummaryResponse getShardSummary(AuthenticatedWorker auth, GetShardSummaryPayload payload) {
        requirePayload(payload, "shards/summary");
        String parentExecutionId = requireNonBlank(payload.parentExecutionId(), "parentExecutionId");
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                payload.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        auth.requireAllowedWorkerGroup(workerGroup);
        verifyExistingExecutionBelongsToAuthGroup(auth, parentExecutionId);

        ShardSummaryStats summary = localTransport.getShardSummary(parentExecutionId);
        return new GetShardSummaryResponse(summary, clock.millis());
    }

    private void verifyExecutionBelongsToAuthGroup(AuthenticatedWorker auth, String executionId) {
        Optional<JobExecution> existing = executionStore.findById(executionId);
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
    }

    private void verifyExistingExecutionBelongsToAuthGroup(AuthenticatedWorker auth, String executionId) {
        Optional<JobExecution> existing = executionStore.findById(executionId);
        if (existing.isEmpty()) {
            throw WorkerRequestException.forbidden(
                    "WORKER_GROUP_FORBIDDEN", "目标执行实例不存在或不属于当前授权工作组: " + executionId);
        }
        auth.requireAllowedWorkerGroup(existing.get().workerGroup());
    }

    private void emitTerminalEvents(JobExecution snapshot,
                                    ExecutionCompletion completion,
                                    List<ExecutionEvent> followUpEvents) {
        if (snapshot != null) {
            ExecutionEventType type = switch (completion.terminalStatus()) {
                case SUCCEEDED -> ExecutionEventType.EXECUTION_SUCCEEDED;
                case FAILED -> ExecutionEventType.EXECUTION_FAILED;
                case CANCELLED -> ExecutionEventType.EXECUTION_CANCELLED;
                default -> null;
            };
            if (type != null) {
                emitQuietly(new ExecutionEvent(
                        type,
                        completion.executionId(),
                        snapshot.tenantId(),
                        snapshot.definitionKey(),
                        snapshot.workerGroup(),
                        snapshot.handlerName(),
                        completion.attempt(),
                        completion.finishedAt(),
                        completion.resultSummary(),
                        completion.errorCode(),
                        completion.errorMessage()
                ));
            }
        }
        if (followUpEvents != null) {
            for (ExecutionEvent event : followUpEvents) {
                emitQuietly(event);
            }
        }
    }

    private void emitQuietly(ExecutionEvent event) {
        try {
            eventSink.onEvent(event);
        } catch (RuntimeException ex) {
            log.warn("中心侧旁路 ExecutionEventSink 发布远程执行事件异常: type={}, executionId={}",
                    event.type(), event.executionId(), ex);
        }
    }

    private boolean isCompleteIdempotentReplay(String key,
                                               CompleteExecutionPayload payload,
                                               String normalizedOutput,
                                               long nowMs) {
        if (key != null) {
            CompleteFingerprint cached = completeIdempotencyCache.getIfValid(key, nowMs);
            if (cached != null
                    && cached.executionId.equals(payload.executionId())
                    && cached.leaseOwner.equals(payload.leaseOwner())
                    && cached.attempt == payload.attempt()
                    && cached.terminalStatus == payload.terminalStatus()
                    && Objects.equals(cached.outputJson, normalizedOutput)) {
                return true;
            }
        }
        if (executionStore.isActive(payload.executionId())) {
            return false;
        }
        Optional<JobExecution> settledOpt = executionStore.findById(payload.executionId());
        if (settledOpt.isEmpty()) {
            return false;
        }
        JobExecution settled = settledOpt.get();
        if (settled.status() != payload.terminalStatus()
                || !Objects.equals(settled.leaseOwner(), payload.leaseOwner())
                || settled.attempt() != payload.attempt()) {
            return false;
        }
        // 比对终态错误码、结果摘要与结构化输出，防止调度器租约超时落盘 FAILED(LEASE_EXPIRED) 后被僵尸节点迟报误判为幂等成功
        return Objects.equals(settled.errorCode(), payload.errorCode())
                && Objects.equals(settled.errorMessage(), payload.errorMessage())
                && Objects.equals(settled.resultSummary(), payload.resultSummary())
                && Objects.equals(settled.outputJson(), normalizedOutput);
    }

    private void recordRetryIdempotency(String key,
                                        String executionId,
                                        String leaseOwner,
                                        int attempt,
                                        long nowMs) {
        retryIdempotencyCache.put(
                key,
                new RetryFingerprint(executionId, leaseOwner, attempt),
                nowMs,
                nowMs + IDEMPOTENCY_TTL_MS);
    }

    private boolean isRetryIdempotentReplay(String key, RetryExecutionPayload payload, long nowMs) {
        RetryFingerprint cached = retryIdempotencyCache.getIfValid(key, nowMs);
        if (cached != null
                && cached.executionId.equals(payload.executionId())
                && cached.leaseOwner.equals(payload.leaseOwner())
                && cached.attempt == payload.attempt()) {
            return true;
        }
        // 跨多副本 Hub 切流后的兜底核查：带 Idempotency-Key 且 attempt 已精确 +1（含已被快速重新认领的 RUNNING 态）且错误摘要一致
        if (!executionStore.isActive(payload.executionId())) {
            return false;
        }
        Optional<JobExecution> currentOpt = executionStore.findById(payload.executionId());
        if (currentOpt.isEmpty()) {
            return false;
        }
        JobExecution current = currentOpt.get();
        boolean validStatus = current.status() == JobExecutionStatus.PENDING
                || current.status() == JobExecutionStatus.RUNNING;
        return validStatus
                && !current.cancelRequested()
                && current.attempt() == payload.attempt() + 1
                && Objects.equals(current.errorCode(), payload.errorCode())
                && Objects.equals(current.errorMessage(), payload.errorMessage());
    }

    private long resolveLeaseDuration(long requestedLeaseMs) {
        if (requestedLeaseMs <= 0L) {
            return defaultLeaseDurationMs;
        }
        return clampLeaseDuration(requestedLeaseMs);
    }

    private long clampLeaseDuration(long durationMs) {
        return Math.min(maxLeaseDurationMs, Math.max(minLeaseDurationMs, durationMs));
    }

    private static void requirePayload(Object payload, String endpoint) {
        if (payload == null) {
            throw WorkerRequestException.badRequest("INVALID_ARGUMENT", endpoint + " 请求体不能为空");
        }
    }

    private static String requireNonBlank(String value, String fieldName) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            throw WorkerRequestException.badRequest("INVALID_ARGUMENT", fieldName + " 不能为空白");
        }
        return trimmed;
    }

    private static String requireValidNodeId(String value, String fieldName) {
        if (value == null) {
            throw WorkerRequestException.badRequest("INVALID_ARGUMENT", fieldName + " 不能为空白");
        }
        try {
            NodeIdentitySupport.rejectControlChars(value, fieldName);
        } catch (IllegalArgumentException ex) {
            throw WorkerRequestException.badRequest("INVALID_ARGUMENT", ex.getMessage());
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            throw WorkerRequestException.badRequest("INVALID_ARGUMENT", fieldName + " 不能为空白");
        }
        if (trimmed.length() > NodeIdentitySupport.MAX_NODE_ID_LENGTH) {
            throw WorkerRequestException.badRequest(
                    "INVALID_ARGUMENT",
                    fieldName + " 长度不能超过 " + NodeIdentitySupport.MAX_NODE_ID_LENGTH
                            + " 个字符（当前 " + trimmed.length() + "）");
        }
        return trimmed;
    }

    private static String formatWorkerActor(String nodeId) {
        String candidate = "worker:" + nodeId;
        if (candidate.length() <= JobInputValidator.MAX_ACTOR_LENGTH) {
            return candidate;
        }
        return candidate.substring(0, JobInputValidator.MAX_ACTOR_LENGTH);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static long saturatedAdd(long base, long delta) {
        if (delta <= 0L) {
            return base;
        }
        return base > Long.MAX_VALUE - delta ? Long.MAX_VALUE : base + delta;
    }

    private record CompleteFingerprint(
            String executionId, String leaseOwner, int attempt, JobExecutionStatus terminalStatus, String outputJson) {
    }

    private record RetryFingerprint(String executionId, String leaseOwner, int attempt) {
    }

    private record DispatchShardsFingerprint(
            String parentExecutionId,
            String mapExecutionId,
            String leaseOwner,
            int mapAttempt,
            int shardTotal,
            int itemCount,
            int firstShardIndex,
            int lastShardIndex) {
    }
}
