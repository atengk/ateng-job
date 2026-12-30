package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.model.WorkflowRunCleanupBatch;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JdbcRetentionStore} 集成测试：验证分批淘汰终态执行、非活跃日志与离线节点，并严格保护活跃数据。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class JdbcRetentionStoreTest {

    @Test
    void deletesOnlyExpiredTerminalExecutionsInactiveLogsAndOfflineNodesInBatches() throws SQLException {
        Instant now = Instant.parse("2026-12-27T10:00:00Z");
        long nowMs = now.toEpochMilli();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_ret_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        DataSourceConnectionProvider provider = new DataSourceConnectionProvider(ds);
        new JdbcSchemaMigrator(provider, Clock.fixed(now, ZoneOffset.UTC)).migrate();
        JdbcRetentionStore store = new JdbcRetentionStore(provider);

        long oldExecAt = nowMs - 31L * 86_400_000L;
        long freshExecAt = nowMs - 10L * 86_400_000L;
        long oldLogAt = nowMs - 8L * 86_400_000L;
        long oldNodeAt = nowMs - 25L * 3_600_000L;

        // 1. 插入 4 条超期终态执行（覆盖 SUCCEEDED/FAILED/CANCELLED/DISCARDED）、1 条未超期终态、1 条 PENDING 与 1 条 RUNNING
        insertColdExec(ds, "old-succ", "SUCCEEDED", oldExecAt, nowMs);
        insertColdExec(ds, "old-fail", "FAILED", oldExecAt + 1, nowMs);
        insertColdExec(ds, "old-cancel", "CANCELLED", oldExecAt + 2, nowMs);
        insertColdExec(ds, "old-disc", "DISCARDED", oldExecAt + 3, nowMs);
        insertColdExec(ds, "fresh-succ", "SUCCEEDED", freshExecAt, nowMs);
        insertActiveAndCold(ds, "active-pend", "PENDING", oldExecAt);
        insertActiveAndCold(ds, "active-run", "RUNNING", oldExecAt);

        // 2. 插入旧日志：非活跃任务日志应删除，活跃任务旧日志必须保留
        insertLog(ds, "old-succ", 1, 1, oldLogAt);
        insertLog(ds, "old-fail", 1, 1, oldLogAt + 1);
        insertLog(ds, "active-run", 1, 1, oldLogAt);
        insertLog(ds, "fresh-succ", 1, 1, nowMs - 86_400_000L);

        // 3. 插入节点：超期 OFFLINE 删除，超期但 ONLINE 保留，未超期 OFFLINE 保留
        insertNode(ds, "node-old-off", "OFFLINE", oldNodeAt);
        insertNode(ds, "node-old-on", "ONLINE", oldNodeAt);
        insertNode(ds, "node-fresh-off", "OFFLINE", nowMs - 3_600_000L);

        // 单批限制 2 条：首批删 2 条，次批删 2 条，三批 0 条
        long execCutoff = nowMs - 30L * 86_400_000L;
        assertThat(store.deleteExpiredTerminalExecutions(execCutoff, 2)).isEqualTo(2);
        assertThat(store.deleteExpiredTerminalExecutions(execCutoff, 2)).isEqualTo(2);
        assertThat(store.deleteExpiredTerminalExecutions(execCutoff, 2)).isZero();
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_execution")).isEqualTo(3);

        long logCutoff = nowMs - 7L * 86_400_000L;
        assertThat(store.deleteExpiredLogs(logCutoff, 10)).isEqualTo(2);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_execution_log WHERE execution_id = 'active-run'"))
                .isEqualTo(1);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_execution_log WHERE execution_id = 'fresh-succ'"))
                .isEqualTo(1);

        long nodeCutoff = nowMs - 24L * 3_600_000L;
        assertThat(store.deleteExpiredOfflineWorkerNodes(nodeCutoff, 10)).isEqualTo(1);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_worker_node")).isEqualTo(2);
    }

    @Test
    void trimsOldestExcessDefinitionRevisionsInBatchesAndKeepsNewestN() throws SQLException {
        Instant now = Instant.parse("2026-12-29T10:00:00Z");
        long nowMs = now.toEpochMilli();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_ret_rev_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        DataSourceConnectionProvider provider = new DataSourceConnectionProvider(ds);
        new JdbcSchemaMigrator(provider, Clock.fixed(now, ZoneOffset.UTC)).migrate();
        JdbcRetentionStore store = new JdbcRetentionStore(provider);

        // def-a 有 7 条修订（1..7），def-b 有 4 条修订（1..4），def-c 仅 2 条（不超限）
        for (long r = 1; r <= 7; r++) {
            insertRevision(ds, "rev-a-" + r, "def-a", "job-a", r, nowMs + r);
        }
        for (long r = 1; r <= 4; r++) {
            insertRevision(ds, "rev-b-" + r, "def-b", "job-b", r, nowMs + r);
        }
        for (long r = 1; r <= 2; r++) {
            insertRevision(ds, "rev-c-" + r, "def-c", "job-c", r, nowMs + r);
        }

        // 每定义保留最新 3 条，单批上限 2 条：总需删 def-a(4 条: 1..4) + def-b(1 条: 1) = 5 条
        assertThat(store.deleteExcessDefinitionRevisions(3, 2)).isEqualTo(2);
        // 验证首批优先删除 def-a 最旧的 rev 1 与 rev 2
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_definition_revision WHERE definition_id = 'def-a' AND revision_no <= 2"))
                .isZero();
        assertThat(store.deleteExcessDefinitionRevisions(3, 2)).isEqualTo(2);
        assertThat(store.deleteExcessDefinitionRevisions(3, 2)).isEqualTo(1);
        assertThat(store.deleteExcessDefinitionRevisions(3, 2)).isZero();

        // 核验每个定义均保留最新 N 条，未超限定义完好无损
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_definition_revision WHERE definition_id = 'def-a'")).isEqualTo(3);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_definition_revision WHERE definition_id = 'def-a' AND revision_no IN (5, 6, 7)"))
                .isEqualTo(3);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_definition_revision WHERE definition_id = 'def-b'")).isEqualTo(3);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_definition_revision WHERE definition_id = 'def-b' AND revision_no IN (2, 3, 4)"))
                .isEqualTo(3);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_definition_revision WHERE definition_id = 'def-c'")).isEqualTo(2);
    }

    @Test
    void deletesExpiredTerminalWorkflowRunsNodesAndExcessWorkflowRevisionsWithoutTouchingActive() throws SQLException {
        Instant now = Instant.parse("2026-12-30T10:00:00Z");
        long nowMs = now.toEpochMilli();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_ret_wf_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        DataSourceConnectionProvider provider = new DataSourceConnectionProvider(ds);
        new JdbcSchemaMigrator(provider, Clock.fixed(now, ZoneOffset.UTC)).migrate();
        JdbcRetentionStore store = new JdbcRetentionStore(provider);

        long oldAt = nowMs - 31L * 86_400_000L;
        long freshAt = nowMs - 5L * 86_400_000L;

        // 1. 写入 3 条过期终态 WorkflowRun（各带 2 个节点）、1 条未过期终态、1 条旧 PENDING 与 1 条旧 RUNNING（各带 1 个节点）
        insertWorkflowRun(ds, "wf-old-succ", "SUCCEEDED", oldAt, oldAt);
        insertWorkflowNodeRun(ds, "nr-old-1a", "wf-old-succ", "n1", "SUCCEEDED", oldAt);
        insertWorkflowNodeRun(ds, "nr-old-1b", "wf-old-succ", "n2", "SUCCEEDED", oldAt);

        insertWorkflowRun(ds, "wf-old-fail", "FAILED", oldAt + 1, oldAt + 1);
        insertWorkflowNodeRun(ds, "nr-old-2a", "wf-old-fail", "n1", "FAILED", oldAt + 1);
        insertWorkflowNodeRun(ds, "nr-old-2b", "wf-old-fail", "n2", "PENDING", oldAt + 1);

        insertWorkflowRun(ds, "wf-old-cancel", "CANCELLED", oldAt + 2, oldAt + 2);
        insertWorkflowNodeRun(ds, "nr-old-3a", "wf-old-cancel", "n1", "CANCELLED", oldAt + 2);

        insertWorkflowRun(ds, "wf-fresh-succ", "SUCCEEDED", freshAt, freshAt);
        insertWorkflowNodeRun(ds, "nr-fresh-1", "wf-fresh-succ", "n1", "SUCCEEDED", freshAt);

        insertWorkflowRun(ds, "wf-active-pend", "PENDING", null, oldAt);
        insertWorkflowNodeRun(ds, "nr-pend-1", "wf-active-pend", "n1", "PENDING", oldAt);

        insertWorkflowRun(ds, "wf-active-run", "RUNNING", null, oldAt);
        insertWorkflowNodeRun(ds, "nr-run-1", "wf-active-run", "n1", "WAITING_DELAY", oldAt);

        // 2. 分批清理（batchSize = 2）：首批删 2 条 Run + 4 条 NodeRun，次批删 1 条 Run + 1 条 NodeRun，三批 0 条
        long cutoff = nowMs - 30L * 86_400_000L;
        WorkflowRunCleanupBatch b1 = store.deleteExpiredTerminalWorkflowRuns(cutoff, 2);
        assertThat(b1.deletedRuns()).isEqualTo(2);
        assertThat(b1.deletedNodeRuns()).isEqualTo(4);

        WorkflowRunCleanupBatch b2 = store.deleteExpiredTerminalWorkflowRuns(cutoff, 2);
        assertThat(b2.deletedRuns()).isEqualTo(1);
        assertThat(b2.deletedNodeRuns()).isEqualTo(1);

        WorkflowRunCleanupBatch b3 = store.deleteExpiredTerminalWorkflowRuns(cutoff, 2);
        assertThat(b3.deletedRuns()).isZero();
        assertThat(b3.deletedNodeRuns()).isZero();

        // 验证未过期终态、PENDING 与 RUNNING 及其节点快照 100% 保留
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_workflow_run")).isEqualTo(3);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_workflow_node_run")).isEqualTo(3);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_workflow_run WHERE id = 'wf-active-run'")).isEqualTo(1);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_workflow_node_run WHERE run_id = 'wf-active-run'")).isEqualTo(1);

        // 3. 写入 WorkflowRevision：wf-1 有 6 条（1..6）、wf-2 有 2 条（不超限）
        for (long r = 1; r <= 6; r++) {
            insertWorkflowRevision(ds, "wf-rev-1-" + r, "wf-1", "dag-1", r, nowMs + r);
        }
        for (long r = 1; r <= 2; r++) {
            insertWorkflowRevision(ds, "wf-rev-2-" + r, "wf-2", "dag-2", r, nowMs + r);
        }
        // 每工作流保留最新 3 条，单批 2 条：首批删 2 条(1,2)，次批删 1 条(3)，三批 0 条
        assertThat(store.deleteExcessWorkflowRevisions(3, 2)).isEqualTo(2);
        assertThat(store.deleteExcessWorkflowRevisions(3, 2)).isEqualTo(1);
        assertThat(store.deleteExcessWorkflowRevisions(3, 2)).isZero();
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_workflow_revision WHERE workflow_id = 'wf-1' AND revision_no IN (4, 5, 6)"))
                .isEqualTo(3);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_workflow_revision WHERE workflow_id = 'wf-1'")).isEqualTo(3);
        assertThat(count(ds, "SELECT COUNT(*) FROM ateng_job_workflow_revision WHERE workflow_id = 'wf-2'")).isEqualTo(2);
    }

    private void insertWorkflowRun(JdbcDataSource ds, String id, String status, Long finishedAt, long createdAt)
            throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO ateng_job_workflow_run (
                         id, tenant_id, workflow_id, workflow_key, trigger_source, status,
                         failure_policy, scheduled_at, finished_at, cancel_requested,
                         dag_snapshot_json, version, created_at, updated_at
                     ) VALUES (?, 'default', 'wf-1', 'dag-1', 'MANUAL', ?, 'FAIL_FAST', ?, ?, 0, '{"nodes":[],"edges":[]}', 0, ?, ?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, status);
            ps.setLong(3, createdAt);
            if (finishedAt == null) {
                ps.setNull(4, java.sql.Types.BIGINT);
            } else {
                ps.setLong(4, finishedAt);
            }
            ps.setLong(5, createdAt);
            ps.setLong(6, finishedAt != null ? finishedAt : createdAt);
            ps.executeUpdate();
        }
    }

    private void insertWorkflowNodeRun(JdbcDataSource ds,
                                       String id,
                                       String runId,
                                       String nodeId,
                                       String status,
                                       long createdAt) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO ateng_job_workflow_node_run (
                         id, run_id, tenant_id, node_id, node_type, status,
                         version, created_at, updated_at
                     ) VALUES (?, ?, 'default', ?, 'TASK', ?, 0, ?, ?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, runId);
            ps.setString(3, nodeId);
            ps.setString(4, status);
            ps.setLong(5, createdAt);
            ps.setLong(6, createdAt);
            ps.executeUpdate();
        }
    }

    private void insertWorkflowRevision(JdbcDataSource ds,
                                        String id,
                                        String workflowId,
                                        String workflowKey,
                                        long revisionNo,
                                        long createdAt) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO ateng_job_workflow_revision (
                         id, tenant_id, workflow_id, workflow_key, revision_no, action,
                         snapshot_json, diff_summary, created_at
                     ) VALUES (?, 'default', ?, ?, ?, 'UPDATE', '{}', '{"changes":[]}', ?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, workflowId);
            ps.setString(3, workflowKey);
            ps.setLong(4, revisionNo);
            ps.setLong(5, createdAt);
            ps.executeUpdate();
        }
    }

    private void insertColdExec(JdbcDataSource ds, String id, String status, long finishedAt, long createdAt)
            throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO ateng_job_execution (
                         id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                         trigger_source, status, scheduled_at, finished_at, attempt, max_retries,
                         failover_attempts, cancel_requested, created_at, updated_at
                     ) VALUES (?, 'default', 'def-1', 'k', 'default', 'k', 'MANUAL', ?, ?, ?, 1, 0, 0, 0, ?, ?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, status);
            ps.setLong(3, createdAt);
            ps.setLong(4, finishedAt);
            ps.setLong(5, createdAt);
            ps.setLong(6, finishedAt);
            ps.executeUpdate();
        }
    }

    private void insertActiveAndCold(JdbcDataSource ds, String id, String status, long createdAt) throws SQLException {
        insertColdExec(ds, id, status, createdAt, createdAt);
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO ateng_job_execution_active (
                         id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                         status, scheduled_at, attempt, cancel_requested, version, created_at
                     ) VALUES (?, 'default', 'def-1', 'k', 'default', 'k', ?, ?, 1, 0, 0, ?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, status);
            ps.setLong(3, createdAt);
            ps.setLong(4, createdAt);
            ps.executeUpdate();
        }
    }

    private void insertLog(JdbcDataSource ds, String execId, int attempt, long seq, long loggedAt) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO ateng_job_execution_log (
                         execution_id, attempt, seq, tenant_id, level, logged_at, message
                     ) VALUES (?, ?, ?, 'default', 'INFO', ?, 'msg')
                     """)) {
            ps.setString(1, execId);
            ps.setInt(2, attempt);
            ps.setLong(3, seq);
            ps.setLong(4, loggedAt);
            ps.executeUpdate();
        }
    }

    private void insertNode(JdbcDataSource ds, String nodeId, String status, long lastHb) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO ateng_job_worker_node (
                         node_id, worker_group, roles_mask, registered_handlers,
                         max_concurrency, active_count, status, started_at, last_heartbeat_at
                     ) VALUES (?, 'default', 2, '[]', 4, 0, ?, ?, ?)
                     """)) {
            ps.setString(1, nodeId);
            ps.setString(2, status);
            ps.setLong(3, lastHb);
            ps.setLong(4, lastHb);
            ps.executeUpdate();
        }
    }

    private void insertRevision(JdbcDataSource ds,
                                String id,
                                String definitionId,
                                String definitionKey,
                                long revisionNo,
                                long createdAt) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO ateng_job_definition_revision (
                         id, tenant_id, definition_id, definition_key, revision_no, action,
                         snapshot_json, diff_summary, created_at
                     ) VALUES (?, 'default', ?, ?, ?, 'UPDATE', '{}', '{"changes":[]}', ?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, definitionId);
            ps.setString(3, definitionKey);
            ps.setLong(4, revisionNo);
            ps.setLong(5, createdAt);
            ps.executeUpdate();
        }
    }

    private long count(JdbcDataSource ds, String sql) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
