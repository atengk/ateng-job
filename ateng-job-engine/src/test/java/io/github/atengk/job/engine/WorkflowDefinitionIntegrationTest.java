package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.UpdateExclusionCalendarRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowConditionBranch;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowDefinitionQuery;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowJoinPolicy;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRevisionDiff;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.ThreadBoundConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import io.github.atengk.job.storage.jdbc.repository.JdbcDefinitionRevisionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcExclusionCalendarStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowRevisionStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 1 {@code WorkflowDefinition} 全生命周期、Cron + {@code ExclusionCalendar} 联动、
 * {@code WorkflowRevision} Append-Only 审计回滚与跨聚合引用删除保护集成测试。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class WorkflowDefinitionIntegrationTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-31T00:00:00Z");

    private JdbcDataSource dataSource;
    private ThreadBoundConnectionProvider connectionProvider;
    private DefaultJobJsonCodec jsonCodec;
    private JobEngine engine;
    private JobClient jobClient;
    private WorkflowClient workflowClient;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:wf_def_it_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        connectionProvider = new ThreadBoundConnectionProvider(dataSource);
        SqlDialect dialect = DialectDetector.detect(connectionProvider);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        jsonCodec = new DefaultJobJsonCodec();

        new JdbcSchemaMigrator(connectionProvider, dialect, clock, new SchemaMigrationConfig(true)).migrate();

        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(connectionProvider, dialect, jsonCodec, clock);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(connectionProvider, dialect, jsonCodec, clock);
        JdbcJobLogStore logStore = new JdbcJobLogStore(connectionProvider, dialect);
        JdbcWorkerNodeStore nodeStore = new JdbcWorkerNodeStore(connectionProvider, jsonCodec);
        JdbcExclusionCalendarStore calStore = new JdbcExclusionCalendarStore(connectionProvider, dialect);
        JdbcDefinitionRevisionStore defRevStore = new JdbcDefinitionRevisionStore(connectionProvider, dialect);
        JdbcWorkflowDefinitionStore wfStore = new JdbcWorkflowDefinitionStore(connectionProvider, dialect, jsonCodec);
        JdbcWorkflowRevisionStore wfRevStore = new JdbcWorkflowRevisionStore(connectionProvider, dialect);

        engine = JobEngine.builder()
                .clock(clock)
                .config(JobEngineConfig.builder()
                        .schedulerEnabled(false)
                        .workerEnabled(false)
                        .retentionEnabled(false)
                        .build())
                .definitionStore(defStore)
                .executionStore(execStore)
                .logStore(logStore)
                .workerNodeStore(nodeStore)
                .calendarStore(calStore)
                .definitionRevisionStore(defRevStore)
                .workflowDefinitionStore(wfStore)
                .workflowRevisionStore(wfRevStore)
                .executionTransport(new DirectJdbcTransport(connectionProvider, dialect, logStore, jsonCodec, clock))
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .transactionHookRegistry(connectionProvider)
                .jsonCodec(jsonCodec)
                .build();
        jobClient = engine.client();
        workflowClient = engine.workflowClient();
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    void fullWorkflowLifecycleCalendarLinkageAppendOnlyRevisionAndRollback() throws Exception {
        // 1. 准备同租户 JobDefinition 与 ExclusionCalendar（排除 2027-01-01 元旦）
        createJobDef("tenant-a", "orders-extract", "orders");
        createJobDef("tenant-a", "risk-audit", "risk");
        createJobDef("tenant-a", "notify-merchant", "notify");

        ExclusionCalendar cal = jobClient.createCalendar(
                CreateExclusionCalendarRequest.builder("cn-holidays")
                        .tenantId("tenant-a")
                        .displayName("租户节假日")
                        .zoneId("UTC")
                        .rules(new ExclusionCalendarRules(List.of("2027-01-01"), List.of(), List.of(), List.of()))
                        .updatedBy("ops")
                        .build());

        WorkflowDag v1Dag = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("extract", "orders-extract"))
                .addNode(WorkflowDagNode.conditionBuilder("route")
                        .addBranch(WorkflowConditionBranch.ruleTree(
                                "high",
                                "{\"path\":\"$.nodes.extract.output.amount\",\"op\":\">=\",\"value\":1000}",
                                "audit"))
                        .defaultTargetNodeId("wait")
                        .build())
                .addNode(WorkflowDagNode.task("audit", "risk-audit"))
                .addNode(WorkflowDagNode.delay("wait", 10_000L))
                .addEdge("extract", "route")
                .addEdge("route", "audit")
                .addEdge("route", "wait")
                .build();

        // 2. 创建每日 01:00 UTC 触发的工作流：2026-12-31 00:00 -> 首次触发 2026-12-31 01:00 UTC
        WorkflowDefinition created = workflowClient.createWorkflow(
                CreateWorkflowDefinitionRequest.builder("daily-settle")
                        .tenantId("tenant-a")
                        .displayName("日终结算工作流 v1")
                        .dag(v1Dag)
                        .cron("0 0 1 * * *", ZoneId.of("UTC"))
                        .calendarKey("cn-holidays")
                        .overlappingPolicy(OverlappingPolicy.SKIP)
                        .failurePolicy(WorkflowFailurePolicy.FAIL_FAST)
                        .defaultInput("{\"currency\":\"CNY\"}")
                        .updatedBy("alice")
                        .reason("初始创建")
                        .build());
        assertThat(created.version()).isEqualTo(1L);
        assertThat(created.enabled()).isTrue();
        assertThat(created.nextFireAt()).isEqualTo(Instant.parse("2026-12-31T01:00:00Z").toEpochMilli());

        // 同租户重复键抛出 WORKFLOW_ALREADY_EXISTS
        assertThatThrownBy(() -> workflowClient.createWorkflow(
                CreateWorkflowDefinitionRequest.builder("daily-settle")
                        .tenantId("tenant-a")
                        .dag(v1Dag)
                        .build()))
                .isInstanceOf(JobConflictException.class)
                .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                        .isEqualTo(JobConflictException.CODE_WORKFLOW_ALREADY_EXISTS));

        // 3. 更新排除日历额外排除 2026-12-31：联动重算工作流 next_fire_at 跳过 2026-12-31 与 2027-01-01，落至 2027-01-02 01:00 UTC
        jobClient.updateCalendar(UpdateExclusionCalendarRequest.builder("cn-holidays", cal.version())
                .tenantId("tenant-a")
                .rules(new ExclusionCalendarRules(List.of("2026-12-31", "2027-01-01"), List.of(), List.of(), List.of()))
                .updatedBy("ops")
                .build());
        WorkflowDefinition afterCalUpdate = workflowClient.findWorkflow("tenant-a", "daily-settle").orElseThrow();
        assertThat(afterCalUpdate.nextFireAt()).isEqualTo(Instant.parse("2027-01-02T01:00:00Z").toEpochMilli());

        // 4. 乐观锁更新：过时版本号拒绝 VERSION_CONFLICT；正确版本号成功升级拓扑（新增 notify 汇合节点）并写入修订 2
        WorkflowDag v2Dag = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("extract", "orders-extract"))
                .addNode(WorkflowDagNode.conditionBuilder("route")
                        .addBranch(WorkflowConditionBranch.ruleTree(
                                "high",
                                "{\"path\":\"$.nodes.extract.output.amount\",\"op\":\">=\",\"value\":1000}",
                                "audit"))
                        .defaultTargetNodeId("wait")
                        .build())
                .addNode(WorkflowDagNode.task("audit", "risk-audit"))
                .addNode(WorkflowDagNode.delay("wait", 10_000L))
                .addNode(WorkflowDagNode.taskBuilder("notify", "notify-merchant")
                        .joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS)
                        .build())
                .addEdge("extract", "route")
                .addEdge("route", "audit")
                .addEdge("route", "wait")
                .addEdge("audit", "notify")
                .addEdge("wait", "notify")
                .build();

        assertThatThrownBy(() -> workflowClient.updateWorkflow(
                UpdateWorkflowDefinitionRequest.builder("daily-settle", 1L)
                        .tenantId("tenant-a")
                        .displayName("stale")
                        .build()))
                .isInstanceOf(JobConflictException.class)
                .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                        .isEqualTo(JobConflictException.CODE_VERSION_CONFLICT));

        WorkflowDefinition updated = workflowClient.updateWorkflow(
                UpdateWorkflowDefinitionRequest.builder("daily-settle", afterCalUpdate.version())
                        .tenantId("tenant-a")
                        .displayName("日终结算工作流 v2")
                        .dag(v2Dag)
                        .failurePolicy(WorkflowFailurePolicy.WAIT_ACTIVE)
                        .updatedBy("bob")
                        .reason("增加通知汇合节点")
                        .build());
        assertThat(updated.failurePolicy()).isEqualTo(WorkflowFailurePolicy.WAIT_ACTIVE);

        // 5. 停用（rev 3，幂等重复停用不递增修订）与启用（rev 4，按最新日历重算 nextFireAt）
        WorkflowDefinition disabled = workflowClient.disableWorkflow("tenant-a", "daily-settle", "bob", "例行维护");
        assertThat(disabled.enabled()).isFalse();
        assertThat(disabled.nextFireAt()).isNull();
        // 幂等重复停用不产生多余修订
        assertThat(workflowClient.disableWorkflow("tenant-a", "daily-settle", "bob", "重复停用").version())
                .isEqualTo(disabled.version());

        WorkflowDefinition reEnabled = workflowClient.enableWorkflow("tenant-a", "daily-settle", "alice", "维护恢复");
        assertThat(reEnabled.enabled()).isTrue();
        assertThat(reEnabled.nextFireAt()).isEqualTo(Instant.parse("2027-01-02T01:00:00Z").toEpochMilli());

        // 6. 核验修订链 1..4 与拓扑 Diff 摘要
        List<WorkflowRevision> revsBeforeRollback = workflowClient.listWorkflowRevisions("tenant-a", "daily-settle");
        assertThat(revsBeforeRollback).extracting(WorkflowRevision::revisionNo).containsExactly(1L, 2L, 3L, 4L);
        assertThat(revsBeforeRollback).extracting(WorkflowRevision::action)
                .containsExactly(
                        WorkflowRevisionAction.CREATE,
                        WorkflowRevisionAction.UPDATE,
                        WorkflowRevisionAction.DISABLE,
                        WorkflowRevisionAction.ENABLE);
        WorkflowRevisionDiff rev2Diff = revsBeforeRollback.get(1).parseDiff(jsonCodec);
        assertThat(rev2Diff.dagDiff().addedNodes()).containsExactly("notify");
        assertThat(rev2Diff.dagDiff().addedEdges()).containsExactlyInAnyOrder("audit->notify", "wait->notify");
        assertThat(rev2Diff.changes()).anySatisfy(c -> {
            assertThat(c.field()).isEqualTo("failurePolicy");
            assertThat(c.before()).isEqualTo("FAIL_FAST");
            assertThat(c.after()).isEqualTo("WAIT_ACTIVE");
        });

        // 7. 一键追加式回滚至版本 1：拓扑与配置准确还原，历史修订 1..4 零删改，新追加 rev 5 标注 rollbackFromRevision=1
        RollbackWorkflowResult rollback = workflowClient.rollbackWorkflow(
                RollbackWorkflowDefinitionRequest.builder("daily-settle", 1L)
                        .tenantId("tenant-a")
                        .expectedVersion(reEnabled.version())
                        .updatedBy("alice")
                        .reason("回退至初始稳定版")
                        .build());
        assertThat(rollback.workflow().displayName()).isEqualTo("日终结算工作流 v1");
        assertThat(rollback.workflow().failurePolicy()).isEqualTo(WorkflowFailurePolicy.FAIL_FAST);
        assertThat(rollback.workflow().dagJson()).isEqualTo(created.dagJson());
        // 回滚后结合当前最新排除日历重算 next_fire_at（跳过 12-31 与 01-01 -> 01-02 01:00 UTC）
        assertThat(rollback.workflow().nextFireAt()).isEqualTo(Instant.parse("2027-01-02T01:00:00Z").toEpochMilli());
        assertThat(rollback.revision().revisionNo()).isEqualTo(5L);
        assertThat(rollback.revision().action()).isEqualTo(WorkflowRevisionAction.ROLLBACK);
        assertThat(rollback.revision().rollbackFromRevision()).isEqualTo(1L);
        assertThat(rollback.revision().parseDiff(jsonCodec).dagDiff().removedNodes()).containsExactly("notify");

        PageResult<WorkflowRevision> rollbackPage = workflowClient.queryWorkflowRevisions(
                "tenant-a", "daily-settle", WorkflowRevisionAction.ROLLBACK, 1, 10);
        assertThat(rollbackPage.total()).isEqualTo(1L);
        assertThat(workflowClient.listWorkflowRevisions("tenant-a", "daily-settle")).hasSize(5);

        // 8. 活跃 WorkflowRun 阻塞删除（ACTIVE_WORKFLOW_RUNS_EXIST），终态后正常删除
        insertWorkflowRunRow(rollback.workflow().id(), "tenant-a", "daily-settle", "RUNNING");
        assertThatThrownBy(() -> workflowClient.deleteWorkflow("tenant-a", "daily-settle"))
                .isInstanceOf(JobConflictException.class)
                .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                        .isEqualTo(JobConflictException.CODE_ACTIVE_WORKFLOW_RUNS_EXIST));

        markAllRunsTerminal(rollback.workflow().id(), "SUCCEEDED");
        workflowClient.deleteWorkflow("tenant-a", "daily-settle");
        assertThat(workflowClient.findWorkflow("tenant-a", "daily-settle")).isEmpty();
        assertThatThrownBy(() -> workflowClient.deleteWorkflow("tenant-a", "daily-settle"))
                .isInstanceOf(JobResourceNotFoundException.class);
    }

    @Test
    void enforcesCrossAggregateReferenceDeleteProtectionForJobDefinitionAndExclusionCalendar() {
        // 1. 准备同租户定义（含前缀相近名 order 与 order-sync 验证无前缀误伤）与 global 公共日历
        createJobDef("tenant-a", "order", "orders");
        createJobDef("tenant-a", "order-sync", "orders");
        createJobDef("tenant-a", "billing-close", "billing");

        jobClient.createCalendar(CreateExclusionCalendarRequest.builder("global-freeze")
                .tenantId(TenantScope.GLOBAL_ID)
                .displayName("全局封网日历")
                .zoneId("UTC")
                .rules(new ExclusionCalendarRules(List.of("2027-01-01"), List.of(), List.of(), List.of()))
                .build());

        WorkflowDag dag = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("step1", "order-sync"))
                .addNode(WorkflowDagNode.task("step2", "billing-close"))
                .addEdge("step1", "step2")
                .build();

        WorkflowDefinition wf = workflowClient.createWorkflow(
                CreateWorkflowDefinitionRequest.builder("cross-group-wf")
                        .tenantId("tenant-a")
                        .dag(dag)
                        .cron("0 0 2 * * *", ZoneId.of("UTC"))
                        .calendarKey("global-freeze")
                        .build());

        // 2. 被工作流引用的 JobDefinition 禁止删除 -> DEFINITION_IN_USE_BY_WORKFLOW
        assertThatThrownBy(() -> jobClient.deleteDefinition("tenant-a", "order-sync"))
                .isInstanceOf(JobConflictException.class)
                .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                        .isEqualTo(JobConflictException.CODE_DEFINITION_IN_USE_BY_WORKFLOW));

        // 前缀相近但未被引用的 order 允许正常删除（确保基于解析后精确匹配，非粗糙 LIKE）
        jobClient.deleteDefinition("tenant-a", "order");
        assertThat(jobClient.findDefinition("tenant-a", "order")).isEmpty();

        // 3. 被工作流跨租户引用的 global 日历禁止删除 -> CALENDAR_IN_USE
        assertThatThrownBy(() -> jobClient.deleteCalendar(TenantScope.GLOBAL_ID, "global-freeze"))
                .isInstanceOf(JobConflictException.class)
                .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                        .isEqualTo(JobConflictException.CODE_CALENDAR_IN_USE));

        // 4. 修改工作流解除对 order-sync 的引用并解绑 global-freeze 日历
        WorkflowDag reducedDag = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("step2", "billing-close"))
                .build();
        workflowClient.updateWorkflow(UpdateWorkflowDefinitionRequest.builder("cross-group-wf", wf.version())
                .tenantId("tenant-a")
                .dag(reducedDag)
                .calendarKey("")
                .build());

        // 解除引用后，原定义与原日历均可正常删除；仍被引用的 billing-close 依然受保护
        jobClient.deleteDefinition("tenant-a", "order-sync");
        jobClient.deleteCalendar(TenantScope.GLOBAL_ID, "global-freeze");
        assertThatThrownBy(() -> jobClient.deleteDefinition("tenant-a", "billing-close"))
                .isInstanceOf(JobConflictException.class)
                .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                        .isEqualTo(JobConflictException.CODE_DEFINITION_IN_USE_BY_WORKFLOW));

        // 删除工作流后，billing-close 亦可正常删除
        workflowClient.deleteWorkflow("tenant-a", "cross-group-wf");
        jobClient.deleteDefinition("tenant-a", "billing-close");
        assertThat(jobClient.findDefinition("tenant-a", "billing-close")).isEmpty();
    }

    @Test
    void enforcesTenantIsolationAndQueryFilteringForWorkflows() {
        createJobDef("tenant-a", "shared-job", "orders");
        createJobDef("tenant-b", "shared-job", "orders");

        WorkflowDag dag = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("t1", "shared-job"))
                .build();
        workflowClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("same-key")
                .tenantId("tenant-a")
                .displayName("租户A工作流")
                .dag(dag)
                .manual()
                .build());
        workflowClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("same-key")
                .tenantId("tenant-b")
                .displayName("租户B定时流")
                .dag(dag)
                .cron("0 0 3 * * *", ZoneId.of("UTC"))
                .build());

        // 跨租户引用不存在任务立即拦截
        WorkflowDag invalidDag = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("t1", "only-in-a"))
                .build();
        createJobDef("tenant-a", "only-in-a", "orders");
        assertThatThrownBy(() -> workflowClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("cross-ref")
                .tenantId("tenant-b")
                .dag(invalidDag)
                .build()))
                .isInstanceOf(JobValidationException.class)
                .satisfies(ex -> assertThat(((JobValidationException) ex).errorCode())
                        .isEqualTo(JobValidationException.CODE_WORKFLOW_DEFINITION_REF_NOT_FOUND));

        PageResult<WorkflowDefinition> tenantAPage = workflowClient.queryWorkflows(
                new WorkflowDefinitionQuery("tenant-a", "租户A", TriggerType.MANUAL, true, 1, 10));
        assertThat(tenantAPage.total()).isEqualTo(1L);
        assertThat(tenantAPage.items().get(0).tenantId()).isEqualTo("tenant-a");
        assertThat(workflowClient.listAllWorkflows()).hasSize(2);
    }

    private void createJobDef(String tenantId, String key, String workerGroup) {
        jobClient.createDefinition(CreateJobDefinitionRequest.builder(key, key)
                .tenantId(tenantId)
                .workerGroup(workerGroup)
                .manual()
                .build());
    }

    private void insertWorkflowRunRow(String workflowId, String tenantId, String workflowKey, String status)
            throws Exception {
        long now = ZonedDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC).toInstant().toEpochMilli();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO ateng_job_workflow_run (
                         id, tenant_id, workflow_id, workflow_key, trigger_source, triggered_by,
                         status, failure_policy, scheduled_at, started_at, finished_at, cancel_requested,
                         biz_key, active_biz_key_hash, input_json, dag_snapshot_json, resumed_from_run_id,
                         result_summary, error_code, error_message, version, created_at, updated_at
                     ) VALUES (?, ?, ?, ?, 'MANUAL', 'test', ?, 'FAIL_FAST', ?, ?, NULL, 0,
                               NULL, NULL, NULL, '{}', NULL, NULL, NULL, NULL, 1, ?, ?)
                     """)) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, tenantId);
            ps.setString(3, workflowId);
            ps.setString(4, workflowKey);
            ps.setString(5, status);
            ps.setLong(6, now);
            ps.setLong(7, now);
            ps.setLong(8, now);
            ps.setLong(9, now);
            ps.executeUpdate();
        }
    }

    private void markAllRunsTerminal(String workflowId, String terminalStatus) throws Exception {
        long now = FIXED_NOW.toEpochMilli();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE ateng_job_workflow_run SET status = ?, finished_at = ?, updated_at = ? WHERE workflow_id = ?")) {
            ps.setString(1, terminalStatus);
            ps.setLong(2, now);
            ps.setLong(3, now);
            ps.setString(4, workflowId);
            ps.executeUpdate();
        }
    }
}
