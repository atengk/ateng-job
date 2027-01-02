package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.ExecutionQuery;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeOfflineReason;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 {@code V004} 节点观测元数据、重启刷新 {@code started_at}、离线归因、离线清理及按 {@code leaseOwner} 检索契约。
 *
 * @author Ateng
 * @since 2027-01-02
 */
class JdbcWorkerNodeAndLeaseQueryTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-02T00:00:00Z"), ZoneOffset.UTC);

    private JdbcWorkerNodeStore nodeStore;
    private DirectJdbcTransport transport;
    private JdbcJobDefinitionStore definitionStore;
    private JdbcJobExecutionStore executionStore;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:v004_node_test_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        H2Dialect dialect = new H2Dialect();
        new JdbcSchemaMigrator(provider, dialect, FIXED_CLOCK).migrate();

        DefaultJobJsonCodec codec = new DefaultJobJsonCodec();
        this.nodeStore = new JdbcWorkerNodeStore(provider, codec);
        this.transport = new DirectJdbcTransport(provider, dialect, new JdbcJobLogStore(provider, dialect), codec);
        this.definitionStore = new JdbcJobDefinitionStore(provider, dialect);
        this.executionStore = new JdbcJobExecutionStore(provider, dialect);
    }

    @Test
    void refreshesStartedAtTracksOfflineReasonsSortsOnlineFirstAndSupportsOfflineCleanup() {
        String metaV1 = "{\"appName\":\"order-svc\",\"port\":8080,\"pid\":1001}";
        String metaV2 = "{\"appName\":\"order-svc\",\"port\":8080,\"pid\":2002}";

        // 1. 节点 A 上线、优雅停机、再重启后 started_at 与 runtime_metadata 均应刷新且 offline_reason 清空
        transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                "order@host-1:8080", "order", "host-1", "10.0.0.1",
                NodeRole.WORKER.bit(), List.of("order.sync"), 8, 1,
                1_000L, 1_500L, WorkerTransportMode.DIRECT_JDBC, metaV1
        ));
        transport.deregisterNode("order@host-1:8080", 2_000L);

        WorkerNodeInfo afterGraceful = nodeStore.findByNodeId("order@host-1:8080").orElseThrow();
        assertThat(afterGraceful.status()).isEqualTo(WorkerNodeStatus.OFFLINE);
        assertThat(afterGraceful.offlineReason()).isEqualTo(WorkerNodeOfflineReason.GRACEFUL_SHUTDOWN);
        assertThat(afterGraceful.runtimeMetadata()).isEqualTo(metaV1);

        transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                "order@host-1:8080", "order", "host-1", "10.0.0.1",
                NodeRole.WORKER.bit(), List.of("order.sync"), 8, 0,
                3_000L, 3_500L, WorkerTransportMode.DIRECT_JDBC, metaV2
        ));
        WorkerNodeInfo afterRestart = nodeStore.findByNodeId("order@host-1:8080").orElseThrow();
        assertThat(afterRestart.status()).isEqualTo(WorkerNodeStatus.ONLINE);
        assertThat(afterRestart.offlineReason()).isNull();
        assertThat(afterRestart.startedAt()).isEqualTo(3_000L);
        assertThat(afterRestart.runtimeMetadata()).isEqualTo(metaV2);

        // 2. 节点 B 心跳超时标记 OFFLINE，应记录 HEARTBEAT_TIMEOUT；节点 C 优雅停机直接物理删除
        transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                "pay@host-2:8081", "pay", "host-2", "10.0.0.2",
                NodeRole.WORKER.bit(), List.of("pay.check"), 4, 0,
                1_000L, 1_100L, WorkerTransportMode.HTTP_PULL, null
        ));
        transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                "ephemeral@host-3-abcd1234", "order", "host-3", "10.0.0.3",
                NodeRole.WORKER.bit(), List.of("order.sync"), 4, 0,
                1_000L, 1_200L, WorkerTransportMode.HTTP_PULL, null
        ));
        transport.deregisterNode("ephemeral@host-3-abcd1234", 1_300L, true);
        assertThat(nodeStore.findByNodeId("ephemeral@host-3-abcd1234")).isEmpty();

        assertThat(nodeStore.markOfflineBefore(2_000L)).isEqualTo(1);
        WorkerNodeInfo timedOut = nodeStore.findByNodeId("pay@host-2:8081").orElseThrow();
        assertThat(timedOut.status()).isEqualTo(WorkerNodeStatus.OFFLINE);
        assertThat(timedOut.offlineReason()).isEqualTo(WorkerNodeOfflineReason.HEARTBEAT_TIMEOUT);

        // 3. findAll 按 ONLINE 置顶、last_heartbeat_at DESC 排序
        List<WorkerNodeInfo> ordered = nodeStore.findAll();
        assertThat(ordered).extracting(WorkerNodeInfo::nodeId)
                .containsExactly("order@host-1:8080", "pay@host-2:8081");

        // 4. 在线节点原子拒删，离线节点受 allowedWorkerGroups 边界约束清理
        assertThat(nodeStore.deleteOfflineByNodeId("order@host-1:8080")).isFalse();
        assertThat(nodeStore.deleteOfflineNodes(null, Set.of("order"))).isZero();
        assertThat(nodeStore.deleteOfflineNodes("pay", Set.of("pay"))).isEqualTo(1);
        assertThat(nodeStore.findByNodeId("pay@host-2:8081")).isEmpty();
    }

    @Test
    void queriesColdAndActiveExecutionsByLeaseOwner() {
        definitionStore.insertIfAbsent(new JobDefinition(
                "def-1", "default", "demo.job", "demo", "demo.handler",
                "Demo Job", null, TriggerType.MANUAL, "{}", "{}", null,
                OverlappingPolicy.CONCURRENT, MisfirePolicy.IGNORE, 60_000L,
                4, 0, 0, 0, 1_000L, 1, 60_000L, true, null, null,
                0, 3, 60_000L, null, 0, null, DefinitionSource.CODE, "test",
                1L, 1_000L, 1_000L, ExecutionMode.CLUSTER
        ));
        JobExecution e1 = new JobExecution(
                "exec-1", "default", "def-1", "demo.job", "demo", "demo.handler",
                TriggerSource.MANUAL, "tester", JobExecutionStatus.PENDING, 1_000L,
                null, null, 1, 0, 0, null, false, null, "{}",
                null, null, null, null, null, null, null, null,
                1_000L, 1_000L, ExecutionKind.STANDARD
        );
        JobExecution e2 = new JobExecution(
                "exec-2", "default", "def-1", "demo.job", "demo", "demo.handler",
                TriggerSource.MANUAL, "tester", JobExecutionStatus.PENDING, 1_000L,
                null, null, 1, 0, 0, null, false, null, "{}",
                null, null, null, null, null, null, null, null,
                1_001L, 1_001L, ExecutionKind.STANDARD
        );
        executionStore.enqueue(e1, BizKeyConflictPolicy.IGNORE_EXISTING);
        executionStore.enqueue(e2, BizKeyConflictPolicy.IGNORE_EXISTING);

        var claimed1 = transport.claimBatch("node-alpha", "demo", List.of("demo.handler"), 2_000L, 62_000L, 1);
        var claimed2 = transport.claimBatch("node-beta", "demo", List.of("demo.handler"), 2_000L, 62_000L, 1);
        assertThat(claimed1).hasSize(1);
        assertThat(claimed2).hasSize(1);

        // 查询 node-alpha 当前在途执行
        List<JobExecution> activeAlpha = executionStore.findActiveByLeaseOwner(
                "default", Set.of("demo"), "node-alpha", 20);
        assertThat(activeAlpha).extracting(JobExecution::id).containsExactly(claimed1.get(0).id());

        // 按 leaseOwner 分页检索冷表
        PageResult<JobExecution> pageBeta = executionStore.query(new ExecutionQuery(
                "default", Set.of("demo"), null, null, null, null, null, null,
                null, null, 1, 20, null, false, "node-beta"
        ));
        assertThat(pageBeta.total()).isEqualTo(1L);
        assertThat(pageBeta.items()).extracting(JobExecution::id).containsExactly(claimed2.get(0).id());
    }
}
