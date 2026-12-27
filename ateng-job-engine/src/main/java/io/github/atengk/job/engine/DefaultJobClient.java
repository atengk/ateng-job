package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.JobObservationListener;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.TraceContextProvider;
import io.github.atengk.job.core.spi.TransactionHookRegistry;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link JobClient} 的默认实现，封装 UUIDv7 生成、参数快照序列化、热冷双表入队与唤醒通知。
 *
 * @author Ateng
 * @since 2026-12-27
 */
final class DefaultJobClient implements JobClient {

    private static final Logger log = LoggerFactory.getLogger(DefaultJobClient.class);

    private final Clock clock;
    private final UuidV7Generator idGenerator;
    private final JobDefinitionStore definitionStore;
    private final JobExecutionStore executionStore;
    private final JobLogStore logStore;
    private final ScheduleWakeupNotifier wakeupNotifier;
    private final JobJsonCodec jsonCodec;
    private final TransactionHookRegistry transactionHookRegistry;
    private final WorkerNodeStore workerNodeStore;
    private final TraceContextProvider traceContextProvider;
    private final JobObservationListener observationListener;

    DefaultJobClient(Clock clock,
                     UuidV7Generator idGenerator,
                     JobDefinitionStore definitionStore,
                     JobExecutionStore executionStore,
                     JobLogStore logStore,
                     ScheduleWakeupNotifier wakeupNotifier,
                     TransactionHookRegistry transactionHookRegistry,
                     WorkerNodeStore workerNodeStore,
                     JobJsonCodec jsonCodec) {
        this(clock, idGenerator, definitionStore, executionStore, logStore, wakeupNotifier,
                transactionHookRegistry, workerNodeStore, jsonCodec,
                TraceContextProvider.noop(), JobObservationListener.noop());
    }

    DefaultJobClient(Clock clock,
                     UuidV7Generator idGenerator,
                     JobDefinitionStore definitionStore,
                     JobExecutionStore executionStore,
                     JobLogStore logStore,
                     ScheduleWakeupNotifier wakeupNotifier,
                     TransactionHookRegistry transactionHookRegistry,
                     WorkerNodeStore workerNodeStore,
                     JobJsonCodec jsonCodec,
                     TraceContextProvider traceContextProvider,
                     JobObservationListener observationListener) {
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator 不能为空");
        this.definitionStore = Objects.requireNonNull(definitionStore, "definitionStore 不能为空");
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore 不能为空");
        this.logStore = Objects.requireNonNull(logStore, "logStore 不能为空");
        this.wakeupNotifier = Objects.requireNonNull(wakeupNotifier, "wakeupNotifier 不能为空");
        this.transactionHookRegistry = Objects.requireNonNull(
                transactionHookRegistry, "transactionHookRegistry 不能为空");
        this.workerNodeStore = Objects.requireNonNull(workerNodeStore, "workerNodeStore 不能为空");
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.traceContextProvider = traceContextProvider != null ? traceContextProvider : TraceContextProvider.noop();
        this.observationListener = observationListener != null ? observationListener : JobObservationListener.noop();
    }

    @Override
    public String enqueue(EnqueueRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        JobDefinition definition = definitionStore.findByKey(request.tenantId(), request.definitionKey())
                .orElseThrow(() -> new AtengJobException(
                        "未找到目标 JobDefinition: tenantId=" + request.tenantId()
                                + ", definitionKey=" + request.definitionKey()));

        long nowMs = clock.millis();
        long scheduledAt = resolveScheduledAt(request, nowMs);
        String paramsSnapshot;
        if (request.params() instanceof RawJson rawJson) {
            paramsSnapshot = rawJson.json();
        } else if (request.params() != null) {
            paramsSnapshot = jsonCodec.toJson(request.params());
        } else {
            paramsSnapshot = definition.defaultParams();
        }
        String traceParent = (request.traceParent() != null && !request.traceParent().isBlank())
                ? request.traceParent()
                : resolveTraceParentQuietly();

        JobExecution execution = new JobExecution(
                idGenerator.generate(),
                definition.tenantId(),
                definition.id(),
                definition.definitionKey(),
                definition.workerGroup(),
                definition.handlerName(),
                request.triggerSource(),
                request.triggeredBy(),
                JobExecutionStatus.PENDING,
                scheduledAt,
                null,
                null,
                1,
                definition.maxRetries(),
                0,
                null,
                false,
                request.bizKey(),
                paramsSnapshot,
                null,
                null,
                null,
                null,
                traceParent,
                null,
                null,
                null,
                nowMs,
                nowMs
        );

        EnqueueOutcome outcome = executionStore.enqueue(execution, request.conflictPolicy());
        String workerGroup = definition.workerGroup();
        String tenantId = definition.tenantId();
        String definitionKey = definition.definitionKey();
        boolean wakeupNeeded = outcome.wakeupNeeded();
        // 若处于外部事务内，入队指标与唤醒信号严格推迟到事务成功提交后触发，避免回滚导致指标虚增或误唤醒
        transactionHookRegistry.afterCommit(() -> {
            try {
                observationListener.onEnqueue(tenantId, definitionKey, workerGroup, wakeupNeeded);
            } catch (Exception e) {
                log.warn("观测监听器 onEnqueue 回调异常: definitionKey={}", definitionKey, e);
            }
            if (wakeupNeeded) {
                wakeupNotifier.notifyDue(workerGroup);
            }
        });
        return outcome.executionId();
    }

    private String resolveTraceParentQuietly() {
        try {
            String value = traceContextProvider.currentTraceParent();
            return (value == null || value.isBlank()) ? null : value;
        } catch (Exception e) {
            log.warn("提取当前线程 W3C traceparent 失败，已忽略", e);
            return null;
        }
    }

    @Override
    public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey) {
        if (definitionKey == null || definitionKey.isBlank()) {
            throw new IllegalArgumentException("cancelByBizKey 的 definitionKey 不能为空");
        }
        String effectiveTenantId = (tenantId == null || tenantId.isBlank())
                ? TenantScope.DEFAULT_ID
                : tenantId;
        return executionStore.cancelByBizKey(effectiveTenantId, definitionKey, bizKey, clock.millis());
    }

    @Override
    public CancelResult cancelById(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return CancelResult.NOT_FOUND;
        }
        return executionStore.cancelById(executionId, clock.millis());
    }

    private static long resolveScheduledAt(EnqueueRequest request, long nowMs) {
        if (request.scheduledAt() != null) {
            return request.scheduledAt();
        }
        if (request.delay() != null) {
            try {
                return Math.addExact(nowMs, request.delay().toMillis());
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("EnqueueRequest.delay 超出时间戳可表示范围: " + request.delay(), ex);
            }
        }
        return nowMs;
    }

    @Override
    public Optional<JobExecution> findExecution(String executionId) {
        return executionStore.findById(executionId);
    }

    @Override
    public boolean isExecutionActive(String executionId) {
        return executionStore.isActive(executionId);
    }

    @Override
    public List<ExecutionLogEntry> queryLogs(String executionId, int attempt, long afterSeq, int limit) {
        return logStore.query(executionId, attempt, afterSeq, limit);
    }

    @Override
    public AutoCloseable tailLogs(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
        return logStore.tail(executionId, lastAttempt, lastSeq, listener);
    }

    @Override
    public Optional<JobDefinition> findDefinition(String tenantId, String definitionKey) {
        return definitionStore.findByKey(tenantId, definitionKey);
    }

    @Override
    public List<JobExecution> findExecutionsByDefinition(String tenantId, String definitionKey, int limit) {
        return executionStore.findByDefinition(tenantId, definitionKey, limit);
    }

    @Override
    public Optional<WorkerNodeInfo> findWorkerNode(String nodeId) {
        return workerNodeStore.findByNodeId(nodeId);
    }

    @Override
    public List<WorkerNodeInfo> listWorkerNodes() {
        return workerNodeStore.findAll();
    }

    @Override
    public List<JobDefinition> listDefinitions(String tenantId) {
        return definitionStore.findAllByTenant(tenantId);
    }

    @Override
    public List<JobDefinition> listAllDefinitions() {
        return definitionStore.findAll();
    }
}
