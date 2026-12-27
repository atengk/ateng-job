package io.github.atengk.job.engine;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝隔离契约测试：不初始化任何 JDBC 数据库，验证 {@link JobEngine} 完全经由四大接缝协作。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class JobEngineSeamContractTest {

    @Test
    void runsPurelyAgainstInMemorySeamAdaptersWithoutJdbc() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T04:00:00Z"), ZoneOffset.UTC);
        ConcurrentHashMap<String, JobDefinition> definitions = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, JobExecution> executions = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, JobExecution> active = new ConcurrentHashMap<>();
        CopyOnWriteArrayList<ExecutionLogEntry> logs = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        JobDefinitionStore defStore = new JobDefinitionStore() {
            @Override
            public boolean insertIfAbsent(JobDefinition definition) {
                return definitions.putIfAbsent(definition.tenantId() + ":" + definition.definitionKey(), definition) == null;
            }

            @Override
            public Optional<JobDefinition> findByKey(String tenantId, String definitionKey) {
                return Optional.ofNullable(definitions.get(tenantId + ":" + definitionKey));
            }

            @Override
            public List<JobDefinition> findDueDefinitions(long nowMs, int limit) {
                return definitions.values().stream()
                        .filter(d -> d.enabled() && d.nextFireAt() != null && d.nextFireAt() <= nowMs)
                        .limit(limit)
                        .toList();
            }

            @Override
            public boolean advanceSchedule(String definitionId, long expectedVersion,
                                           Long nextFireAt, Long lastFireAt, long updatedAt,
                                           JobExecution executionToDispatch) {
                return false;
            }
        };

        JobExecutionStore execStore = new JobExecutionStore() {
            @Override
            public EnqueueOutcome enqueue(JobExecution execution, BizKeyConflictPolicy conflictPolicy) {
                active.put(execution.id(), execution);
                executions.put(execution.id(), execution);
                return new EnqueueOutcome(execution.id(), true);
            }

            @Override
            public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey, long nowMs) {
                return CancelResult.NOT_FOUND;
            }

            @Override
            public Optional<JobExecution> findById(String executionId) {
                return Optional.ofNullable(executions.get(executionId));
            }

            @Override
            public boolean isActive(String executionId) {
                return active.containsKey(executionId);
            }

            @Override
            public List<JobExecution> findByDefinition(String tenantId, String definitionKey, int limit) {
                return executions.values().stream()
                        .filter(e -> e.tenantId().equals(tenantId) && e.definitionKey().equals(definitionKey))
                        .limit(limit)
                        .toList();
            }
        };

        JobLogStore logStore = new JobLogStore() {
            @Override
            public void appendBatch(List<ExecutionLogEntry> entries) {
                logs.addAll(entries);
            }

            @Override
            public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
                return logs.stream()
                        .filter(e -> e.executionId().equals(executionId) && e.attempt() == attempt && e.seq() > afterSeq)
                        .limit(limit)
                        .toList();
            }
        };

        ExecutionTransport transport = new ExecutionTransport() {
            @Override
            public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup,
                                                     Collection<String> handlerNames,
                                                     long nowMs, long leaseUntilMs, int maxBatch) {
                List<ClaimedExecution> claimed = new ArrayList<>();
                for (JobExecution exec : new ArrayList<>(active.values())) {
                    if (claimed.size() >= maxBatch) {
                        break;
                    }
                    if (exec.status() == JobExecutionStatus.PENDING && handlerNames.contains(exec.handlerName())) {
                        JobExecution running = new JobExecution(
                                exec.id(), exec.tenantId(), exec.definitionId(), exec.definitionKey(),
                                exec.workerGroup(), exec.handlerName(), exec.triggerSource(), exec.triggeredBy(),
                                JobExecutionStatus.RUNNING, exec.scheduledAt(), nowMs, null,
                                exec.attempt(), exec.maxRetries(), exec.failoverAttempts(), nodeId,
                                false, exec.bizKey(), exec.paramsSnapshot(), null, null, null, null,
                                exec.traceParent(), exec.targetNodeId(), exec.parentExecutionId(),
                                exec.rootExecutionId(), exec.createdAt(), nowMs
                        );
                        if (active.replace(exec.id(), exec, running)) {
                            executions.put(exec.id(), running);
                            claimed.add(new ClaimedExecution(
                                    exec.id(), exec.tenantId(), exec.definitionId(), exec.definitionKey(),
                                    exec.workerGroup(), exec.handlerName(), exec.attempt(), nodeId, leaseUntilMs,
                                    exec.paramsSnapshot(), 0L, exec.maxRetries(), exec.failoverAttempts(),
                                    exec.traceParent(), exec.scheduledAt(), nowMs
                            ));
                        }
                    }
                }
                return claimed;
            }

            @Override
            public HeartbeatResponse heartbeat(HeartbeatRequest request) {
                return HeartbeatResponse.empty();
            }

            @Override
            public void appendLogs(List<ExecutionLogEntry> entries) {
                logStore.appendBatch(entries);
            }

            @Override
            public boolean complete(ExecutionCompletion completion) {
                JobExecution removed = active.remove(completion.executionId());
                if (removed == null) {
                    return false;
                }
                executions.put(removed.id(), new JobExecution(
                        removed.id(), removed.tenantId(), removed.definitionId(), removed.definitionKey(),
                        removed.workerGroup(), removed.handlerName(), removed.triggerSource(), removed.triggeredBy(),
                        completion.terminalStatus(), removed.scheduledAt(), removed.startedAt(), completion.finishedAt(),
                        removed.attempt(), removed.maxRetries(), removed.failoverAttempts(), completion.leaseOwner(),
                        removed.cancelRequested(), removed.bizKey(), removed.paramsSnapshot(),
                        completion.resultSummary(), completion.errorCode(), completion.errorMessage(),
                        completion.errorStack(), removed.traceParent(), removed.targetNodeId(),
                        removed.parentExecutionId(), removed.rootExecutionId(), removed.createdAt(),
                        completion.finishedAt()
                ));
                completed.countDown();
                return true;
            }

            @Override
            public boolean retry(ExecutionRetryRequest request) {
                return false;
            }

            @Override
            public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
                // 内存测试适配器忽略心跳持久化
            }
        };

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "seam-job";
            }

            @Override
            public JobResult execute(JobContext context) {
                context.logInfo("seam-ok");
                return JobResult.ok("pure-seam");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("mem-node")
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(100))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(defStore)
                .executionStore(execStore)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .eventSink(events::add)
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(handler)
                .build()) {
            engine.start();
            String id = engine.client().enqueue(EnqueueRequest.immediate("seam-job", null));

            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(engine.client().findExecution(id).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(engine.client().isExecutionActive(id)).isFalse();
            assertThat(engine.client().queryLogs(id, 1, 0, 10)).hasSize(1);
            assertThat(events).extracting(ExecutionEvent::type)
                    .contains(ExecutionEventType.EXECUTION_SUCCEEDED);
        }
    }
}
