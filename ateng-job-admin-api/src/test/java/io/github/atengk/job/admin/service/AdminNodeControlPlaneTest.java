package io.github.atengk.job.admin.service;

import io.github.atengk.job.admin.dto.CleanupOfflineNodesResponse;
import io.github.atengk.job.admin.dto.OverviewMetricsResponse;
import io.github.atengk.job.admin.dto.WorkerNodeDetailResponse;
import io.github.atengk.job.admin.dto.WorkerNodeResponse;
import io.github.atengk.job.admin.exception.AdminConflictException;
import io.github.atengk.job.admin.exception.AdminNotFoundException;
import io.github.atengk.job.admin.exception.AdminWorkerGroupForbiddenException;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.AllowAllAtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMetricsSummary;
import io.github.atengk.job.core.model.ExecutionQuery;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeOfflineReason;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证控制面单节点详情、离线节点单删/批量清理权限边界、{@code serverTimeMs}、
 * 按 {@code leaseOwner} 过滤执行历史及大盘 {@code workerGroup} 筛选。
 *
 * @author Ateng
 * @since 2027-01-02
 */
class AdminNodeControlPlaneTest {

    private static final Instant FIXED_NOW = Instant.parse("2027-01-02T00:00:00Z");
    private static final long NOW_MS = FIXED_NOW.toEpochMilli();

    @Test
    void inspectsNodeDetailEnforcesOfflineDeleteGuardsAndFiltersByLeaseOwnerAndWorkerGroup() {
        Map<String, WorkerNodeInfo> nodes = new LinkedHashMap<>();
        nodes.put("order@host-1:8080", new WorkerNodeInfo(
                "order@host-1:8080", "order", "host-1", "10.0.0.1",
                NodeRole.WORKER.bit(), List.of("order.sync"), 8, 1,
                WorkerNodeStatus.ONLINE, NOW_MS - 60_000L, NOW_MS - 5_000L,
                WorkerTransportMode.HTTP_PULL, null, "{\"appName\":\"order-svc\",\"port\":8080}"
        ));
        nodes.put("order@host-2-deadbeef", new WorkerNodeInfo(
                "order@host-2-deadbeef", "order", "host-2", "10.0.0.2",
                NodeRole.WORKER.bit(), List.of("order.sync"), 8, 0,
                WorkerNodeStatus.OFFLINE, NOW_MS - 120_000L, NOW_MS - 90_000L,
                WorkerTransportMode.HTTP_PULL, WorkerNodeOfflineReason.GRACEFUL_SHUTDOWN, null
        ));
        nodes.put("pay@host-3-cafebabe", new WorkerNodeInfo(
                "pay@host-3-cafebabe", "pay", "host-3", "10.0.0.3",
                NodeRole.WORKER.bit(), List.of("pay.reconcile"), 4, 0,
                WorkerNodeStatus.OFFLINE, NOW_MS - 180_000L, NOW_MS - 120_000L,
                WorkerTransportMode.DIRECT_JDBC, WorkerNodeOfflineReason.HEARTBEAT_TIMEOUT, null
        ));

        JobExecution runningExec = new JobExecution(
                "exec-running-1", "default", "def-1", "order.sync", "order", "order.sync",
                TriggerSource.MANUAL, "ops", JobExecutionStatus.RUNNING, NOW_MS - 5_000L,
                NOW_MS - 4_000L, null, 1, 0, 0, "order@host-1:8080", false, null, "{}",
                null, null, null, null, null, null, null, null,
                NOW_MS - 5_000L, NOW_MS - 4_000L, ExecutionKind.STANDARD
        );
        AtomicReference<ExecutionQuery> capturedQuery = new AtomicReference<>();
        AtomicReference<Set<String>> capturedMetricsGroups = new AtomicReference<>();

        AdminControlPlaneService service = createService(nodes, List.of(runningExec), capturedQuery, capturedMetricsGroups);

        // 1. 节点列表返回 serverTimeMs、offlineReason 与 runtimeMetadata
        AdminRequestContext adminCtx = contextWith(EnumSet.allOf(JobPermission.class), Set.of());
        PageResult<WorkerNodeResponse> page = service.listNodes(adminCtx, null, null, 1, 20);
        assertThat(page.total()).isEqualTo(3L);
        assertThat(page.items().get(0).serverTimeMs()).isEqualTo(NOW_MS);
        assertThat(page.items().get(0).runtimeMetadata()).contains("\"appName\":\"order-svc\"");

        // 2. 节点详情聚合在途任务与近期执行，且受工作组权限隔离保护
        WorkerNodeDetailResponse detail = service.getNodeDetail(adminCtx, "order@host-1:8080");
        assertThat(detail.serverTimeMs()).isEqualTo(NOW_MS);
        assertThat(detail.activeExecutions()).hasSize(1);
        assertThat(detail.activeExecutions().get(0).id()).isEqualTo("exec-running-1");
        assertThat(capturedQuery.get().leaseOwner()).isEqualTo("order@host-1:8080");

        AdminRequestContext payOnlyCtx = contextWith(
                EnumSet.of(JobPermission.READ, JobPermission.DEFINITION_WRITE), Set.of("pay"));
        assertThatThrownBy(() -> service.getNodeDetail(payOnlyCtx, "order@host-1:8080"))
                .isInstanceOf(AdminWorkerGroupForbiddenException.class);

        // 3. 删除 ONLINE 节点返回 409 Conflict，越权删除返回 403，删除离线节点成功
        assertThatThrownBy(() -> service.deleteOfflineNode(adminCtx, "order@host-1:8080"))
                .isInstanceOf(AdminConflictException.class)
                .hasMessageContaining("禁止删除在线中");
        assertThatThrownBy(() -> service.deleteOfflineNode(payOnlyCtx, "order@host-2-deadbeef"))
                .isInstanceOf(AdminWorkerGroupForbiddenException.class);

        service.deleteOfflineNode(adminCtx, "order@host-2-deadbeef");
        assertThat(nodes).doesNotContainKey("order@host-2-deadbeef");
        assertThatThrownBy(() -> service.deleteOfflineNode(adminCtx, "order@host-2-deadbeef"))
                .isInstanceOf(AdminNotFoundException.class);

        // 4. 受限主体批量清理离线节点仅影响允许工作组
        CleanupOfflineNodesResponse cleaned = service.cleanupOfflineNodes(payOnlyCtx, null);
        assertThat(cleaned.deletedCount()).isEqualTo(1);
        assertThat(cleaned.serverTimeMs()).isEqualTo(NOW_MS);
        assertThat(nodes).containsOnlyKeys("order@host-1:8080");

        // 5. 大盘支持按 workerGroup 精确过滤并校验数据域
        OverviewMetricsResponse metrics = service.overviewMetrics(adminCtx, NOW_MS - 3_600_000L, NOW_MS, 6, "order");
        assertThat(metrics.onlineNodes()).isEqualTo(1L);
        assertThat(metrics.offlineNodes()).isEqualTo(0L);
        assertThat(capturedMetricsGroups.get()).containsExactly("order");
        assertThatThrownBy(() -> service.overviewMetrics(payOnlyCtx, NOW_MS - 3_600_000L, NOW_MS, 6, "order"))
                .isInstanceOf(AdminWorkerGroupForbiddenException.class);
    }

    private static AdminControlPlaneService createService(Map<String, WorkerNodeInfo> nodes,
                                                          List<JobExecution> executions,
                                                          AtomicReference<ExecutionQuery> capturedQuery,
                                                          AtomicReference<Set<String>> capturedMetricsGroups) {
        JobDefinitionStore defStore = (JobDefinitionStore) Proxy.newProxyInstance(
                JobDefinitionStore.class.getClassLoader(),
                new Class<?>[]{JobDefinitionStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findAllByTenant", "findAll", "findDueDefinitions" -> List.of();
                    case "findByKey" -> Optional.empty();
                    case "insertIfAbsent", "advanceSchedule" -> false;
                    default -> null;
                }
        );

        WorkerNodeStore nodeStore = new WorkerNodeStore() {
            @Override
            public int markOfflineBefore(long cutoffTimestampMs) {
                return 0;
            }

            @Override
            public Optional<WorkerNodeInfo> findByNodeId(String nodeId) {
                return Optional.ofNullable(nodes.get(nodeId));
            }

            @Override
            public List<WorkerNodeInfo> findAll() {
                return new ArrayList<>(nodes.values());
            }

            @Override
            public boolean deleteOfflineByNodeId(String nodeId) {
                WorkerNodeInfo existing = nodes.get(nodeId);
                if (existing == null || existing.status() != WorkerNodeStatus.OFFLINE) {
                    return false;
                }
                nodes.remove(nodeId);
                return true;
            }

            @Override
            public int deleteOfflineNodes(String workerGroup, Set<String> allowedWorkerGroups) {
                List<String> toDelete = nodes.values().stream()
                        .filter(n -> n.status() == WorkerNodeStatus.OFFLINE)
                        .filter(n -> workerGroup == null || workerGroup.equals(n.workerGroup()))
                        .filter(n -> allowedWorkerGroups == null || allowedWorkerGroups.isEmpty()
                                || allowedWorkerGroups.contains(n.workerGroup()))
                        .map(WorkerNodeInfo::nodeId)
                        .toList();
                toDelete.forEach(nodes::remove);
                return toDelete.size();
            }
        };

        JobExecutionStore execStore = new JobExecutionStore() {
            @Override
            public EnqueueOutcome enqueue(JobExecution execution, BizKeyConflictPolicy conflictPolicy) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey, long nowMs) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<JobExecution> findById(String executionId) {
                return executions.stream().filter(e -> e.id().equals(executionId)).findFirst();
            }

            @Override
            public boolean isActive(String executionId) {
                return true;
            }

            @Override
            public List<JobExecution> findByDefinition(String tenantId, String definitionKey, int limit) {
                return executions;
            }

            @Override
            public List<JobExecution> findActiveByLeaseOwner(String tenantId,
                                                             Set<String> allowedWorkerGroups,
                                                             String leaseOwner,
                                                             int limit) {
                return executions.stream().filter(e -> leaseOwner.equals(e.leaseOwner())).toList();
            }

            @Override
            public PageResult<JobExecution> query(ExecutionQuery query) {
                capturedQuery.set(query);
                List<JobExecution> matched = executions.stream()
                        .filter(e -> query.leaseOwner() == null || query.leaseOwner().equals(e.leaseOwner()))
                        .toList();
                return new PageResult<>(query.page(), query.size(), matched.size(), matched);
            }

            @Override
            public ExecutionMetricsSummary aggregateMetrics(String tenantId,
                                                            Set<String> allowedWorkerGroups,
                                                            long fromMs,
                                                            long toMs,
                                                            int bucketCount) {
                capturedMetricsGroups.set(allowedWorkerGroups);
                return ExecutionMetricsSummary.empty();
            }
        };

        JobLogStore logStore = (JobLogStore) Proxy.newProxyInstance(
                JobLogStore.class.getClassLoader(),
                new Class<?>[]{JobLogStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "query" -> List.of();
                    case "tail" -> (AutoCloseable) () -> {};
                    default -> null;
                }
        );

        ExecutionTransport transport = (ExecutionTransport) Proxy.newProxyInstance(
                ExecutionTransport.class.getClassLoader(),
                new Class<?>[]{ExecutionTransport.class},
                (proxy, method, args) -> null
        );

        JobEngine engine = JobEngine.builder()
                .clock(Clock.fixed(FIXED_NOW, ZoneOffset.UTC))
                .config(JobEngineConfig.builder()
                        .schedulerEnabled(false)
                        .workerEnabled(false)
                        .consoleEnabled(true)
                        .build())
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(nodeStore)
                .logStore(logStore)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .build();

        AdminContextResolver resolver = new AdminContextResolver(
                new AllowAllAtengJobAuthProvider(), null, defStore);
        return new AdminControlPlaneService(engine, resolver, "/ateng-job", "1.1.0-SNAPSHOT");
    }

    private static AdminRequestContext contextWith(EnumSet<JobPermission> perms, Set<String> groups) {
        JobPrincipal principal = new JobPrincipal("ops-1", "运维", perms, groups);
        return new AdminRequestContext(
                principal, TenantScope.DEFAULT, false, List.of(TenantScope.DEFAULT_ID), "test");
    }
}
