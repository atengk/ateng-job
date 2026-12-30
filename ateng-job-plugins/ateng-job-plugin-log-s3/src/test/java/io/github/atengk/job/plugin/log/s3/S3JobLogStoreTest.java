package io.github.atengk.job.plugin.log.s3;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝三（{@code JobLogStore}）S3/MinIO 热缓冷归与兜底补归可控本地 HTTP 桩全面单元测试。
 *
 * <p>完整覆盖：
 * <ol>
 *   <li>运行期热表写入、终态压缩 {@code .jsonl.gz} 归档至规范对象键、确认 200 OK 后删除热行与透明冷热分页查询；</li>
 *   <li>S3 429/503 退避重试成功与 S3 持续故障时严守“绝不提前删除 JDBC 热表行”不变量；</li>
 *   <li>运行期超 {@code segmentArchiveThreshold} 分段归档、分段期冷热无缝查询与终态单文件合并清理；</li>
 *   <li>宕机补归混沌演练：关闭异步归档后残留热行经 {@link S3ArchivingRetentionStore} 周期扫表幂等补归并清空热行，
 *       重复扫表幂等无错，S3 故障时保护性暂缓删表；</li>
 *   <li>冷热透明实时 {@code tail()}（覆盖热表实时推进 + 已归档终态透明回落 S3 + 取消零泄漏 + 虚拟线程并发安全）。</li>
 * </ol>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class S3JobLogStoreTest {

    @Test
    void archivesTerminalExecutionToExpectedObjectKeyDeletesHotRowsAndQueriesColdStreamTransparently() throws Exception {
        try (LocalS3StubServer stub = new LocalS3StubServer()) {
            JdbcDataSource ds = createMigratedH2();
            ConnectionProvider provider = new DataSourceConnectionProvider(ds);
            SqlDialect dialect = DialectDetector.detect(provider);
            Instant fixedNow = Instant.parse("2026-12-29T10:00:00Z");
            Clock clock = Clock.fixed(fixedNow, ZoneOffset.UTC);

            // 注入 1 次 503 瞬态失败验证 PUT 指数退避重试
            stub.remainingPutFailures.set(1);

            S3LogStoreConfig config = S3LogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .region("us-east-1")
                    .bucket("ateng-logs")
                    .accessKey("test-ak")
                    .secretKey("test-sk")
                    .retryInitialBackoff(Duration.ofMillis(15))
                    .archiveGracePeriod(Duration.ZERO)
                    .segmentArchiveThreshold(0)
                    .build();

            String execId = "exec-s3-basic";
            long createdAt = fixedNow.toEpochMilli() - 5_000L;
            insertExecutionRow(ds, execId, "tenant-alpha", JobExecutionStatus.RUNNING, 2, createdAt, null);

            try (S3JobLogStore store = new S3JobLogStore(config, provider, dialect, clock)) {
                // 1. 运行期写入 attempt=1 与 attempt=2 日志到 JDBC 热表
                store.appendBatch(List.of(
                        new ExecutionLogEntry(execId, 1, 1, "tenant-alpha", LogLevel.INFO, createdAt + 10, "a1-line-1"),
                        new ExecutionLogEntry(execId, 1, 2, "tenant-alpha", LogLevel.WARN, createdAt + 20, "a1-line-2"),
                        new ExecutionLogEntry(execId, 2, 1, "tenant-alpha", LogLevel.INFO, createdAt + 30, "a2-line-1"),
                        new ExecutionLogEntry(execId, 2, 2, "tenant-alpha", LogLevel.INFO, createdAt + 40, "a2-line-2"),
                        new ExecutionLogEntry(execId, 2, 3, "tenant-alpha", LogLevel.ERROR, createdAt + 50, "a2-line-3")
                ));
                assertThat(countHotRows(ds, execId)).isEqualTo(5);
                // 运行期热查零 S3 GET
                assertThat(store.query(execId, 1, 0L, 10)).extracting(ExecutionLogEntry::message)
                        .containsExactly("a1-line-1", "a1-line-2");
                assertThat(stub.getCount.get()).isZero();

                // 2. 切入终态并执行归档：校验标准 SigV4 头、规范对象键与热表清空
                markExecutionTerminal(ds, execId, JobExecutionStatus.SUCCEEDED, fixedNow.toEpochMilli());
                int archived = store.archiveExecutionNow(execId);
                assertThat(archived).isEqualTo(5);
                assertThat(countHotRows(ds, execId)).isZero();

                String expectedKey1 = "tenants/tenant-alpha/2026/12/29/" + execId + "/attempt-1.jsonl.gz";
                String expectedKey2 = "tenants/tenant-alpha/2026/12/29/" + execId + "/attempt-2.jsonl.gz";
                assertThat(stub.objects).containsKeys(expectedKey1, expectedKey2);
                assertThat(stub.lastAuthHeader.get()).startsWith("AWS4-HMAC-SHA256 Credential=test-ak/");

                // 3. 热表已清空后历史查询透明从 S3 流式解压返回一致日志与游标分页
                List<ExecutionLogEntry> coldA1 = store.query(execId, 1, 0L, 10);
                assertThat(coldA1).extracting(ExecutionLogEntry::message)
                        .containsExactly("a1-line-1", "a1-line-2");
                List<ExecutionLogEntry> coldA2Page = store.query(execId, 2, 1L, 1);
                assertThat(coldA2Page).extracting(ExecutionLogEntry::seq).containsExactly(2L);
                assertThat(coldA2Page).extracting(ExecutionLogEntry::message).containsExactly("a2-line-2");

                // 4. 针对已归档终态执行发起 tail() 也能透明从冷对象回落交付并回调唯一 onComplete
                CopyOnWriteArrayList<ExecutionLogEntry> tailed = new CopyOnWriteArrayList<>();
                AtomicInteger completeCount = new AtomicInteger(0);
                CountDownLatch done = new CountDownLatch(1);
                try (AutoCloseable handle = store.tail(execId, 1, 1L, new LogTailListener() {
                    @Override
                    public void onLogs(List<ExecutionLogEntry> entries) {
                        tailed.addAll(entries);
                    }

                    @Override
                    public void onComplete() {
                        completeCount.incrementAndGet();
                        done.countDown();
                    }
                })) {
                    assertThat(done.await(3, TimeUnit.SECONDS)).isTrue();
                }
                assertThat(completeCount.get()).isEqualTo(1);
                assertThat(tailed).extracting(ExecutionLogEntry::message)
                        .containsExactly("a1-line-2", "a2-line-1", "a2-line-2", "a2-line-3");
            }
        }
    }

    @Test
    void preservesHotRowsWhenS3FailsAndSweepsResidualLogsIdempotentlyViaRetentionDecorator() throws Exception {
        try (LocalS3StubServer stub = new LocalS3StubServer()) {
            JdbcDataSource ds = createMigratedH2();
            ConnectionProvider provider = new DataSourceConnectionProvider(ds);
            SqlDialect dialect = DialectDetector.detect(provider);
            Instant fixedNow = Instant.parse("2026-12-29T12:00:00Z");
            Clock clock = Clock.fixed(fixedNow, ZoneOffset.UTC);

            S3LogStoreConfig config = S3LogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .bucket("ateng-logs")
                    .accessKey("ak")
                    .secretKey("sk")
                    .maxRetries(0)
                    .asyncArchiveEnabled(false) // 模拟节点终态崩溃，不走即时异步归档
                    .archiveGracePeriod(Duration.ofSeconds(1))
                    .build();

            String execId = "exec-chaos-sweep";
            long createdAt = fixedNow.toEpochMilli() - 60_000L;
            long finishedAt = fixedNow.toEpochMilli() - 10_000L;
            insertExecutionRow(ds, execId, "default", JobExecutionStatus.FAILED, 1, createdAt, finishedAt);

            try (S3JobLogStore store = new S3JobLogStore(config, provider, dialect, clock)) {
                store.appendBatch(List.of(
                        new ExecutionLogEntry(execId, 1, 1, "default", LogLevel.INFO, createdAt + 1, "before-crash-1"),
                        new ExecutionLogEntry(execId, 1, 2, "default", LogLevel.ERROR, createdAt + 2, "before-crash-2")
                ));

                // 阶段 1：S3 故障返回 500 —— 归档失败必须保留全部热表行，且 S3ArchivingRetentionStore 暂缓删除热行与执行记录
                stub.forcePutStatus.set(500);
                assertThatThrownBy(() -> store.archiveExecutionNow(execId))
                        .hasMessageContaining("status=500");
                assertThat(countHotRows(ds, execId)).isEqualTo(2);

                S3ArchivingRetentionStore archivingRetention =
                        new S3ArchivingRetentionStore(store, new JdbcRetentionStore(provider, dialect));
                assertThat(archivingRetention.deleteExpiredLogs(fixedNow.toEpochMilli(), 100)).isZero();
                assertThat(countHotRows(ds, execId)).isEqualTo(2);

                // 阶段 2：S3 恢复 —— 触发周期 Retention 扫表兜底自动补归并清空残余热行
                stub.forcePutStatus.set(0);
                archivingRetention.deleteExpiredLogs(fixedNow.toEpochMilli(), 100);
                assertThat(countHotRows(ds, execId)).isZero();
                assertThat(store.archivedExecutionCount()).isEqualTo(1L);
                assertThat(stub.objects).containsKey("tenants/default/2026/12/29/" + execId + "/attempt-1.jsonl.gz");

                // 阶段 3：重复扫表完全幂等无报错
                S3JobLogStore.ArchiveSweepResult secondSweep = store.archivePendingTerminalExecutions();
                assertThat(secondSweep.archivedExecutions()).isZero();
                assertThat(secondSweep.failedExecutions()).isZero();
                assertThat(secondSweep.hasMorePending()).isFalse();

                // 阶段 4：查询透明从 S3 读回完整日志
                assertThat(store.query(execId, 1, 0L, 10)).extracting(ExecutionLogEntry::message)
                        .containsExactly("before-crash-1", "before-crash-2");
            }
        }
    }

    @Test
    void doesNotDoubleCountSoftLimitAcrossSegmentsAndProtectsGracePeriodAndBacklogRetention() throws Exception {
        try (LocalS3StubServer stub = new LocalS3StubServer()) {
            JdbcDataSource ds = createMigratedH2();
            ConnectionProvider provider = new DataSourceConnectionProvider(ds);
            SqlDialect dialect = DialectDetector.detect(provider);
            Instant fixedNow = Instant.parse("2026-12-29T15:00:00Z");
            Clock clock = Clock.fixed(fixedNow, ZoneOffset.UTC);

            // 1. 验证分段归档后同一 attempt 不发生双倍计数腰斩（maxLines=10, segmentThreshold=4）
            S3LogStoreConfig segCfg = S3LogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .bucket("ateng-logs")
                    .accessKey("ak")
                    .secretKey("sk")
                    .asyncArchiveEnabled(false)
                    .segmentArchiveThreshold(4)
                    .maxLinesPerExecution(10)
                    .archiveGracePeriod(Duration.ofSeconds(10))
                    .archiveBatchSize(1)
                    .build();

            String segExec = "exec-soft-limit-seg";
            long createdAt = fixedNow.toEpochMilli() - 60_000L;
            insertExecutionRow(ds, segExec, "default", JobExecutionStatus.RUNNING, 1, createdAt, null);

            try (S3JobLogStore store = new S3JobLogStore(segCfg, provider, dialect, clock)) {
                // 写入 seq 1..6 并分段归档 1..5（热表仅留锚点 seq=6）
                List<ExecutionLogEntry> part1 = new ArrayList<>();
                for (int i = 1; i <= 6; i++) {
                    part1.add(new ExecutionLogEntry(segExec, 1, i, "default", LogLevel.INFO, createdAt + i, "L" + i));
                }
                store.appendBatch(part1);
                assertThat(store.archiveHotSegmentIfNeeded(segExec, 1)).isEqualTo(5);

                // 继续写入 seq 7..12：应准确接收完整 7..10（共 10 条业务日志，不得在 5+6=11 处误截断！）并在第 11 条追加唯一截断提示
                List<ExecutionLogEntry> part2 = new ArrayList<>();
                for (int i = 7; i <= 12; i++) {
                    part2.add(new ExecutionLogEntry(segExec, 1, i, "default", LogLevel.INFO, createdAt + i, "L" + i));
                }
                store.appendBatch(part2);

                markExecutionTerminal(ds, segExec, JobExecutionStatus.SUCCEEDED, fixedNow.toEpochMilli() - 500L);
                // 2. 宽限期防误删验证：该终态执行仅完结 500ms（仍在 10s archiveGracePeriod 内），Retention 不得提前删除其热表旧日志或执行元数据
                S3ArchivingRetentionStore retention =
                        new S3ArchivingRetentionStore(store, new JdbcRetentionStore(provider, dialect));
                assertThat(retention.deleteExpiredLogs(fixedNow.toEpochMilli(), 100)).isZero();
                assertThat(retention.deleteExpiredTerminalExecutions(fixedNow.toEpochMilli(), 100)).isZero();
                assertThat(countHotRows(ds, segExec)).isGreaterThan(0);

                // 3. 归档合并后验证精确 10 条业务日志 + 1 条 SYSTEM 截断提示（seq 1..11）
                store.archiveExecutionNow(segExec);
                List<ExecutionLogEntry> finalLogs = store.query(segExec, 1, 0L, 20);
                assertThat(finalLogs).hasSize(11);
                assertThat(finalLogs.subList(0, 10)).extracting(ExecutionLogEntry::message)
                        .containsExactly("L1", "L2", "L3", "L4", "L5", "L6", "L7", "L8", "L9", "L10");
                assertThat(finalLogs.get(10).level()).isEqualTo(LogLevel.SYSTEM);

                // 4. 积压超 archiveBatchSize=1 验证：3 个老终态任务经单次 Retention 循环分批全部补归后再安全放行删库
                for (int k = 1; k <= 3; k++) {
                    String backlogId = "exec-backlog-" + k;
                    long oldTs = fixedNow.toEpochMilli() - 120_000L + k * 1000L;
                    insertExecutionRow(ds, backlogId, "default", JobExecutionStatus.SUCCEEDED, 1, oldTs, oldTs);
                    store.appendBatch(List.of(
                            new ExecutionLogEntry(backlogId, 1, 1, "default", LogLevel.INFO, oldTs, "backlog-" + k)
                    ));
                }
                int deletedExecs = retention.deleteExpiredTerminalExecutions(fixedNow.toEpochMilli() - 30_000L, 10);
                assertThat(deletedExecs).isEqualTo(3);
                for (int k = 1; k <= 3; k++) {
                    assertThat(countHotRows(ds, "exec-backlog-" + k)).isZero();
                    assertThat(stub.objects)
                            .containsKey("tenants/default/2026/12/29/exec-backlog-" + k + "/attempt-1.jsonl.gz");
                }

                // 5. 验证 S3ArchivingRetentionStore 正确委派工作流运行记录与工作流修订裁剪清理
                long expiredWfAt = fixedNow.toEpochMilli() - 120_000L;
                try (Connection c = ds.getConnection()) {
                    try (PreparedStatement ps = c.prepareStatement("""
                            INSERT INTO ateng_job_workflow_run (
                                id, tenant_id, workflow_id, workflow_key, trigger_source, status,
                                failure_policy, scheduled_at, finished_at, cancel_requested,
                                dag_snapshot_json, version, created_at, updated_at
                            ) VALUES ('s3-wf-run-1', 'default', 'wf-s3', 'wf-s3-key', 'MANUAL', 'SUCCEEDED',
                                      'FAIL_FAST', ?, ?, 0, '{"nodes":[],"edges":[]}', 0, ?, ?)
                            """)) {
                        ps.setLong(1, expiredWfAt);
                        ps.setLong(2, expiredWfAt);
                        ps.setLong(3, expiredWfAt);
                        ps.setLong(4, expiredWfAt);
                        ps.executeUpdate();
                    }
                    try (PreparedStatement ps = c.prepareStatement("""
                            INSERT INTO ateng_job_workflow_node_run (
                                id, run_id, tenant_id, node_id, node_type, status, version, created_at, updated_at
                            ) VALUES ('s3-wf-nr-1', 's3-wf-run-1', 'default', 'n1', 'TASK', 'SUCCEEDED', 0, ?, ?)
                            """)) {
                        ps.setLong(1, expiredWfAt);
                        ps.setLong(2, expiredWfAt);
                        ps.executeUpdate();
                    }
                    for (long rev = 1; rev <= 3; rev++) {
                        try (PreparedStatement ps = c.prepareStatement("""
                                INSERT INTO ateng_job_workflow_revision (
                                    id, tenant_id, workflow_id, workflow_key, revision_no, action,
                                    snapshot_json, diff_summary, created_at
                                ) VALUES (?, 'default', 'wf-s3', 'wf-s3-key', ?, 'UPDATE', '{}', '{}', ?)
                                """)) {
                            ps.setString(1, "s3-wf-rev-" + rev);
                            ps.setLong(2, rev);
                            ps.setLong(3, expiredWfAt + rev);
                            ps.executeUpdate();
                        }
                    }
                }
                var wfBatch = retention.deleteExpiredTerminalWorkflowRuns(fixedNow.toEpochMilli() - 30_000L, 10);
                assertThat(wfBatch.deletedRuns()).isEqualTo(1);
                assertThat(wfBatch.deletedNodeRuns()).isEqualTo(1);
                assertThat(retention.deleteExcessWorkflowRevisions(1, 10)).isEqualTo(2);
            }
        }
    }

    @Test
    void tailBackfillsCrossAttemptArchivedGapAndCompletesOrphanHotLogs() throws Exception {
        try (LocalS3StubServer stub = new LocalS3StubServer()) {
            // 强制 ListObjectsV2 每页最多返回 1 个键，同时覆盖多页 ContinuationToken 翻页逻辑
            stub.listMaxKeys.set(1);

            JdbcDataSource ds = createMigratedH2();
            ConnectionProvider provider = new DataSourceConnectionProvider(ds);
            SqlDialect dialect = DialectDetector.detect(provider);
            Instant fixedNow = Instant.parse("2026-12-29T16:00:00Z");
            Clock clock = Clock.fixed(fixedNow, ZoneOffset.UTC);

            S3LogStoreConfig config = S3LogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .bucket("ateng-logs")
                    .accessKey("ak")
                    .secretKey("sk")
                    .asyncArchiveEnabled(false)
                    .segmentArchiveThreshold(2)
                    .tailPollInterval(Duration.ofMillis(25))
                    .archiveGracePeriod(Duration.ZERO)
                    .build();

            String execId = "exec-cross-attempt-tail";
            long createdAt = fixedNow.toEpochMilli() - 5_000L;
            insertExecutionRow(ds, execId, "t-ca", JobExecutionStatus.RUNNING, 2, createdAt, null);

            try (S3JobLogStore store = new S3JobLogStore(config, provider, dialect, clock)) {
                // 模拟 attempt=1 已全部写入冷归档并清空热表，attempt=2 前 3 条已被分段归档，热表仅剩 (2, 4)
                byte[] coldA1 = S3LogJsonlCodec.encodeGzipJsonl(List.of(
                        new ExecutionLogEntry(execId, 1, 1, "t-ca", LogLevel.INFO, createdAt + 1, "a1-cold-1"),
                        new ExecutionLogEntry(execId, 1, 2, "t-ca", LogLevel.WARN, createdAt + 2, "a1-cold-2")
                ));
                stub.objects.put(config.buildArchiveObjectKey("t-ca", createdAt, execId, 1), coldA1);

                store.appendBatch(List.of(
                        new ExecutionLogEntry(execId, 2, 1, "t-ca", LogLevel.INFO, createdAt + 3, "a2-seg-1"),
                        new ExecutionLogEntry(execId, 2, 2, "t-ca", LogLevel.INFO, createdAt + 4, "a2-seg-2"),
                        new ExecutionLogEntry(execId, 2, 3, "t-ca", LogLevel.INFO, createdAt + 5, "a2-seg-3"),
                        new ExecutionLogEntry(execId, 2, 4, "t-ca", LogLevel.INFO, createdAt + 6, "a2-hot-4")
                ));
                assertThat(store.archiveHotSegmentIfNeeded(execId, 2)).isEqualTo(3);

                markExecutionTerminal(ds, execId, JobExecutionStatus.SUCCEEDED, fixedNow.toEpochMilli());
                CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
                CountDownLatch done = new CountDownLatch(1);
                try (AutoCloseable handle = store.tail(execId, 1, 0L, new LogTailListener() {
                    @Override
                    public void onLogs(List<ExecutionLogEntry> entries) {
                        received.addAll(entries);
                    }

                    @Override
                    public void onComplete() {
                        done.countDown();
                    }
                })) {
                    assertThat(done.await(3, TimeUnit.SECONDS)).isTrue();
                }

                // 跨 attempt 跃迁必须完整补回 attempt=1 全部冷日志 + attempt=2 分段与热表日志，零漏行
                assertThat(received).extracting(ExecutionLogEntry::message).containsExactly(
                        "a1-cold-1", "a1-cold-2", "a2-seg-1", "a2-seg-2", "a2-seg-3", "a2-hot-4");

                // 孤儿热表日志（无主表执行记录）经宽限轮次后正常回调 onComplete 收口，不得死循环
                String orphanId = "exec-orphan-hot";
                store.appendBatch(List.of(
                        new ExecutionLogEntry(orphanId, 1, 1, "default", LogLevel.INFO, createdAt, "orphan-1")
                ));
                CountDownLatch orphanDone = new CountDownLatch(1);
                CopyOnWriteArrayList<ExecutionLogEntry> orphanLogs = new CopyOnWriteArrayList<>();
                try (AutoCloseable handle = store.tail(orphanId, 1, 0L, new LogTailListener() {
                    @Override
                    public void onLogs(List<ExecutionLogEntry> entries) {
                        orphanLogs.addAll(entries);
                    }

                    @Override
                    public void onComplete() {
                        orphanDone.countDown();
                    }
                })) {
                    assertThat(orphanDone.await(3, TimeUnit.SECONDS)).isTrue();
                }
                assertThat(orphanLogs).extracting(ExecutionLogEntry::message).containsExactly("orphan-1");
            }
        }
    }

    @Test
    void supportsMidRunSegmentArchivingTransparentMergedQueryAndTerminalConsolidation() throws Exception {
        try (LocalS3StubServer stub = new LocalS3StubServer()) {
            JdbcDataSource ds = createMigratedH2();
            ConnectionProvider provider = new DataSourceConnectionProvider(ds);
            SqlDialect dialect = DialectDetector.detect(provider);
            Instant fixedNow = Instant.parse("2026-12-29T14:00:00Z");
            Clock clock = Clock.fixed(fixedNow, ZoneOffset.UTC);

            S3LogStoreConfig config = S3LogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .bucket("ateng-logs")
                    .accessKey("ak")
                    .secretKey("sk")
                    .asyncArchiveEnabled(false) // 测试期显式驱动分段归档确保确定性
                    .segmentArchiveThreshold(5)
                    .archiveGracePeriod(Duration.ZERO)
                    .build();

            String execId = "exec-segmented";
            long createdAt = fixedNow.toEpochMilli() - 5_000L;
            insertExecutionRow(ds, execId, "t-seg", JobExecutionStatus.RUNNING, 1, createdAt, null);

            try (S3JobLogStore store = new S3JobLogStore(config, provider, dialect, clock)) {
                List<ExecutionLogEntry> firstBatch = new ArrayList<>();
                for (int i = 1; i <= 7; i++) {
                    firstBatch.add(new ExecutionLogEntry(execId, 1, i, "t-seg", LogLevel.INFO, createdAt + i, "seg-" + i));
                }
                store.appendBatch(firstBatch);

                // 运行期触发分段归档：应归档 seq 1..6 并保留最新锚点 seq=7 在热表
                int segArchived = store.archiveHotSegmentIfNeeded(execId, 1);
                assertThat(segArchived).isEqualTo(6);
                assertThat(countHotRows(ds, execId)).isEqualTo(1);
                assertThat(stub.objects)
                        .containsKey("tenants/t-seg/2026/12/29/" + execId + "/attempt-1.part-0000000001-0000000006.jsonl.gz");

                // 继续追加热行 seq 8..9
                store.appendBatch(List.of(
                        new ExecutionLogEntry(execId, 1, 8, "t-seg", LogLevel.INFO, createdAt + 8, "seg-8"),
                        new ExecutionLogEntry(execId, 1, 9, "t-seg", LogLevel.WARN, createdAt + 9, "seg-9")
                ));

                // 运行期冷热融合查询：一次跨分段 S3 与热表无缝拼回 seq 1..9
                List<ExecutionLogEntry> midRun = store.query(execId, 1, 0L, 20);
                assertThat(midRun).extracting(ExecutionLogEntry::seq)
                        .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);

                // 终态归档：合并分段 + 剩余热行写出权威单文件 attempt-1.jsonl.gz，清空热表并删除临时 part 文件
                markExecutionTerminal(ds, execId, JobExecutionStatus.SUCCEEDED, fixedNow.toEpochMilli());
                store.archiveExecutionNow(execId);
                assertThat(countHotRows(ds, execId)).isZero();
                String finalKey = "tenants/t-seg/2026/12/29/" + execId + "/attempt-1.jsonl.gz";
                assertThat(stub.objects).containsOnlyKeys(finalKey);

                List<ExecutionLogEntry> afterFinal = store.query(execId, 1, 0L, 20);
                assertThat(afterFinal).extracting(ExecutionLogEntry::message)
                        .containsExactly("seg-1", "seg-2", "seg-3", "seg-4", "seg-5", "seg-6", "seg-7", "seg-8", "seg-9");
            }
        }
    }

    @Test
    void handlesVirtualThreadConcurrencyAndCleanTailCancellation() throws Exception {
        try (LocalS3StubServer stub = new LocalS3StubServer()) {
            JdbcDataSource ds = createMigratedH2();
            ConnectionProvider provider = new DataSourceConnectionProvider(ds);
            SqlDialect dialect = DialectDetector.detect(provider);

            S3LogStoreConfig config = S3LogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .bucket("ateng-logs")
                    .accessKey("ak")
                    .secretKey("sk")
                    .tailPollInterval(Duration.ofMillis(30))
                    .archiveGracePeriod(Duration.ZERO)
                    .build();

            long now = System.currentTimeMillis();
            insertExecutionRow(ds, "exec-vt-tail", "default", JobExecutionStatus.RUNNING, 1, now, null);

            try (S3JobLogStore store = new S3JobLogStore(config, provider, dialect, Clock.systemUTC())) {
                // 取消活跃 tail 订阅零泄漏
                AutoCloseable sub = store.tail("exec-vt-tail", 1, 0L, entries -> {
                });
                assertThat(store.activeTailCount()).isEqualTo(1);
                sub.close();
                sub.close();
                assertThat(store.activeTailCount()).isZero();

                // 虚拟线程并发写入与归档回归
                ExecutorService executor = newVirtualOrFixedExecutor(12);
                try {
                    int tasks = 12;
                    CountDownLatch done = new CountDownLatch(tasks);
                    AtomicReference<Throwable> err = new AtomicReference<>();
                    for (int i = 0; i < tasks; i++) {
                        final int idx = i;
                        String eid = "vt-exec-" + idx;
                        insertExecutionRow(ds, eid, "default", JobExecutionStatus.SUCCEEDED, 1, now, now);
                        executor.submit(() -> {
                            try {
                                store.appendBatch(List.of(
                                        new ExecutionLogEntry(eid, 1, 1, "default", LogLevel.INFO, now, "vt-" + idx)
                                ));
                                store.archiveExecutionNow(eid);
                                List<ExecutionLogEntry> q = store.query(eid, 1, 0L, 10);
                                assertThat(q).extracting(ExecutionLogEntry::message).containsExactly("vt-" + idx);
                            } catch (Throwable ex) {
                                err.compareAndSet(null, ex);
                            } finally {
                                done.countDown();
                            }
                        });
                    }
                    assertThat(done.await(15, TimeUnit.SECONDS)).isTrue();
                    assertThat(err.get()).isNull();
                } finally {
                    executor.shutdownNow();
                }
            }
        }
    }

    private static JdbcDataSource createMigratedH2() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_s3_ut_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        new JdbcSchemaMigrator(new DataSourceConnectionProvider(ds), Clock.systemUTC()).migrate();
        return ds;
    }

    private static void insertExecutionRow(JdbcDataSource ds,
                                           String execId,
                                           String tenantId,
                                           JobExecutionStatus status,
                                           int attempt,
                                           long createdAt,
                                           Long finishedAt) throws Exception {
        String sql = """
                INSERT INTO ateng_job_execution (
                    id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                    trigger_source, status, scheduled_at, finished_at, attempt, max_retries,
                    failover_attempts, cancel_requested, created_at, updated_at
                ) VALUES (?, ?, 'def-1', 'demo-def', 'default', 'demo-handler',
                          'MANUAL', ?, ?, ?, ?, 0, 0, 0, ?, ?)
                """;
        try (Connection conn = ds.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, execId);
            ps.setString(2, tenantId);
            ps.setString(3, status.name());
            ps.setLong(4, createdAt);
            if (finishedAt == null) {
                ps.setNull(5, java.sql.Types.BIGINT);
            } else {
                ps.setLong(5, finishedAt);
            }
            ps.setInt(6, attempt);
            ps.setLong(7, createdAt);
            ps.setLong(8, createdAt);
            ps.executeUpdate();
        }
    }

    private static void markExecutionTerminal(JdbcDataSource ds,
                                              String execId,
                                              JobExecutionStatus status,
                                              long finishedAt) throws Exception {
        String sql = "UPDATE ateng_job_execution SET status = ?, finished_at = ?, updated_at = ? WHERE id = ?";
        try (Connection conn = ds.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status.name());
            ps.setLong(2, finishedAt);
            ps.setLong(3, finishedAt);
            ps.setString(4, execId);
            ps.executeUpdate();
        }
    }

    private static int countHotRows(JdbcDataSource ds, String execId) throws Exception {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM ateng_job_execution_log WHERE execution_id = ?")) {
            ps.setString(1, execId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static ExecutorService newVirtualOrFixedExecutor(int fallbackThreads) {
        try {
            return (ExecutorService) Executors.class.getMethod("newVirtualThreadPerTaskExecutor").invoke(null);
        } catch (ReflectiveOperationException ignored) {
            return Executors.newFixedThreadPool(fallbackThreads);
        }
    }

    /**
     * 纯 JDK 17 实现的可控本地 S3 HTTP 测试桩（支持 Path-Style PUT/GET/HEAD/DELETE/ListObjectsV2 与故障注入）。
     */
    private static final class LocalS3StubServer implements AutoCloseable {

        private final ServerSocket serverSocket;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final ConcurrentHashMap<String, byte[]> objects = new ConcurrentHashMap<>();
        private final AtomicInteger getCount = new AtomicInteger(0);
        private final AtomicInteger listMaxKeys = new AtomicInteger(1000);
        private final AtomicInteger remainingPutFailures = new AtomicInteger(0);
        private final AtomicInteger forcePutStatus = new AtomicInteger(0);
        private final AtomicReference<String> lastAuthHeader = new AtomicReference<>("");

        private LocalS3StubServer() throws IOException {
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            executor.submit(this::acceptLoop);
        }

        String baseUrl() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort();
        }

        private void acceptLoop() {
            while (running.get()) {
                try {
                    Socket socket = serverSocket.accept();
                    executor.submit(() -> handle(socket));
                } catch (IOException ex) {
                    if (running.get()) {
                        return;
                    }
                }
            }
        }

        private void handle(Socket socket) {
            try (socket) {
                BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();

                String reqLine = readAsciiLine(in);
                if (reqLine == null || reqLine.isBlank()) {
                    return;
                }
                String[] parts = reqLine.split(" ");
                String method = parts[0];
                String fullPath = parts.length > 1 ? parts[1] : "/";

                Map<String, String> headers = new LinkedHashMap<>();
                String line;
                while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                                line.substring(colon + 1).trim());
                    }
                }
                if (headers.containsKey("authorization")) {
                    lastAuthHeader.set(headers.get("authorization"));
                }

                int contentLength = Integer.parseInt(headers.getOrDefault("content-length", "0"));
                byte[] body = contentLength > 0 ? readExactBytes(in, contentLength) : new byte[0];

                int qIdx = fullPath.indexOf('?');
                String pathPart = qIdx >= 0 ? fullPath.substring(0, qIdx) : fullPath;
                String queryPart = qIdx >= 0 ? fullPath.substring(qIdx + 1) : "";
                // Path-Style: /<bucket>/<key>
                String trimmed = pathPart.startsWith("/") ? pathPart.substring(1) : pathPart;
                int slash = trimmed.indexOf('/');
                String key = slash >= 0 ? URLDecoder.decode(trimmed.substring(slash + 1), StandardCharsets.UTF_8) : "";

                if ("GET".equalsIgnoreCase(method) && key.isEmpty() && queryPart.contains("list-type=2")) {
                    handleListObjectsV2(queryPart, out);
                    return;
                }
                if ("PUT".equalsIgnoreCase(method)) {
                    if (key.isEmpty()) {
                        writeResponse(out, 200, "text/plain", new byte[0]);
                        return;
                    }
                    int forced = forcePutStatus.get();
                    if (forced > 0) {
                        writeResponse(out, forced, "text/plain", ("forced " + forced).getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    int rem = remainingPutFailures.getAndUpdate(v -> v > 0 ? v - 1 : 0);
                    if (rem > 0) {
                        writeResponse(out, 503, "text/plain", "slow down".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    objects.put(key, body);
                    writeResponse(out, 200, "text/plain", new byte[0]);
                } else if ("GET".equalsIgnoreCase(method)) {
                    getCount.incrementAndGet();
                    byte[] data = objects.get(key);
                    if (data == null) {
                        writeResponse(out, 404, "application/xml", "<Error><Code>NoSuchKey</Code></Error>".getBytes(StandardCharsets.UTF_8));
                    } else {
                        writeResponse(out, 200, "application/gzip", data);
                    }
                } else if ("HEAD".equalsIgnoreCase(method)) {
                    if (key.isEmpty() || objects.containsKey(key)) {
                        writeHeadResponse(out, 200);
                    } else {
                        writeHeadResponse(out, 404);
                    }
                } else if ("DELETE".equalsIgnoreCase(method)) {
                    objects.remove(key);
                    writeResponse(out, 204, "text/plain", new byte[0]);
                } else {
                    writeResponse(out, 405, "text/plain", new byte[0]);
                }
            } catch (Exception ignored) {
            }
        }

        private void handleListObjectsV2(String queryPart, OutputStream out) throws IOException {
            String prefix = "";
            String token = null;
            for (String pair : queryPart.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String k = pair.substring(0, eq);
                    String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                    if ("prefix".equals(k)) {
                        prefix = v;
                    } else if ("continuation-token".equals(k)) {
                        token = v;
                    }
                }
            }
            List<String> matched = new ArrayList<>();
            for (String k : new TreeMap<>(objects).keySet()) {
                if (k.startsWith(prefix)) {
                    matched.add(k);
                }
            }
            int offset = token == null ? 0 : Integer.parseInt(token);
            int maxKeys = Math.max(1, listMaxKeys.get());
            int end = Math.min(matched.size(), offset + maxKeys);
            boolean truncated = end < matched.size();

            StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .append("<ListBucketResult><IsTruncated>").append(truncated).append("</IsTruncated>");
            if (truncated) {
                xml.append("<NextContinuationToken>").append(end).append("</NextContinuationToken>");
            }
            for (int i = offset; i < end; i++) {
                xml.append("<Contents><Key>").append(matched.get(i)).append("</Key></Contents>");
            }
            xml.append("</ListBucketResult>");
            writeResponse(out, 200, "application/xml", xml.toString().getBytes(StandardCharsets.UTF_8));
        }

        private static void writeResponse(OutputStream out, int status, String contentType, byte[] body)
                throws IOException {
            String headers = "HTTP/1.1 " + status + " Status\r\n"
                    + "Content-Type: " + contentType + "\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
            out.write(body);
            out.flush();
        }

        private static void writeHeadResponse(OutputStream out, int status) throws IOException {
            String headers = "HTTP/1.1 " + status + " Status\r\n"
                    + "Content-Length: 0\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }

        private static String readAsciiLine(InputStream in) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            int prev = -1;
            int ch;
            while ((ch = in.read()) != -1) {
                if (ch == '\n') {
                    byte[] bytes = baos.toByteArray();
                    int len = (prev == '\r' && bytes.length > 0) ? bytes.length - 1 : bytes.length;
                    return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
                }
                baos.write(ch);
                prev = ch;
            }
            return baos.size() == 0 ? null : baos.toString(StandardCharsets.ISO_8859_1);
        }

        private static byte[] readExactBytes(InputStream in, int length) throws IOException {
            byte[] data = new byte[length];
            int offset = 0;
            while (offset < length) {
                int n = in.read(data, offset, length - offset);
                if (n < 0) {
                    break;
                }
                offset += n;
            }
            return data;
        }

        @Override
        public void close() throws IOException {
            running.set(false);
            serverSocket.close();
            executor.shutdownNow();
        }
    }
}
