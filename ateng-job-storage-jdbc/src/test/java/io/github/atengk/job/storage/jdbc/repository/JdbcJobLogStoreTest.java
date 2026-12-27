package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JdbcJobLogStore} 游标分页、跨 attempt 分段留痕与 50,000 行裁剪护栏集成测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class JdbcJobLogStoreTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-27T08:00:00Z"), ZoneOffset.UTC);

    private ConnectionProvider createMigratedProvider() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_log_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        new JdbcSchemaMigrator(provider, FIXED_CLOCK).migrate();
        return provider;
    }

    @Test
    void supportsExactCursorPaginationAndIsolatedAttemptSegments() {
        ConnectionProvider provider = createMigratedProvider();
        JdbcJobLogStore store = new JdbcJobLogStore(provider);
        String executionId = "exec-page-1";

        List<ExecutionLogEntry> attempt1 = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            attempt1.add(new ExecutionLogEntry(
                    executionId, 1, i, "default", LogLevel.INFO, 1000L + i, "a1-msg-" + i));
        }
        List<ExecutionLogEntry> attempt2 = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            attempt2.add(new ExecutionLogEntry(
                    executionId, 2, i, "default", LogLevel.WARN, 2000L + i, "a2-msg-" + i));
        }
        store.appendBatch(attempt1);
        store.appendBatch(attempt2);

        List<ExecutionLogEntry> page1 = store.query(executionId, 1, 0, 2);
        List<ExecutionLogEntry> page2 = store.query(executionId, 1, 2, 2);
        List<ExecutionLogEntry> page3 = store.query(executionId, 1, 4, 2);
        List<ExecutionLogEntry> page4 = store.query(executionId, 1, 5, 2);

        assertThat(page1).extracting(ExecutionLogEntry::seq).containsExactly(1L, 2L);
        assertThat(page2).extracting(ExecutionLogEntry::seq).containsExactly(3L, 4L);
        assertThat(page3).extracting(ExecutionLogEntry::seq).containsExactly(5L);
        assertThat(page4).isEmpty();

        // attempt 2 独立分段，绝不覆盖 attempt 1
        List<ExecutionLogEntry> attempt2Logs = store.query(executionId, 2, 0, 10);
        assertThat(attempt2Logs)
                .extracting(ExecutionLogEntry::message)
                .containsExactly("a2-msg-1", "a2-msg-2", "a2-msg-3");
        assertThat(store.query(executionId, 1, 0, 10)).hasSize(5);
    }

    @Test
    void enforcesDefaultFiftyThousandLineSoftLimitAndAppendsSingleSystemNotice() {
        ConnectionProvider provider = createMigratedProvider();
        JdbcJobLogStore store = new JdbcJobLogStore(provider);
        String executionId = "exec-50k";

        int batchSize = 1000;
        int totalAttempted = JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION + 50;
        for (int offset = 0; offset < totalAttempted; offset += batchSize) {
            int end = Math.min(totalAttempted, offset + batchSize);
            List<ExecutionLogEntry> batch = new ArrayList<>(end - offset);
            for (int seq = offset + 1; seq <= end; seq++) {
                batch.add(new ExecutionLogEntry(
                        executionId, 1, seq, "default", LogLevel.INFO, 10_000L + seq, "line-" + seq));
            }
            store.appendBatch(batch);
        }

        // 超限后再次追加一批，必须完全忽略且不新增第二条 SYSTEM 截断提示
        store.appendBatch(List.of(
                new ExecutionLogEntry(executionId, 1, 60_001L, "default", LogLevel.ERROR, 99_999L, "late-line")
        ));

        // 核验最后几条记录：第 50,000 条为正常业务日志，第 50,001 条为唯一 SYSTEM 截断提示，之后为空
        List<ExecutionLogEntry> tailEntries = store.query(executionId, 1, 49_998L, 10);
        assertThat(tailEntries).hasSize(3);
        assertThat(tailEntries.get(0).seq()).isEqualTo(49_999L);
        assertThat(tailEntries.get(0).level()).isEqualTo(LogLevel.INFO);
        assertThat(tailEntries.get(1).seq()).isEqualTo(50_000L);
        assertThat(tailEntries.get(1).message()).isEqualTo("line-50000");
        assertThat(tailEntries.get(2).seq()).isEqualTo(50_001L);
        assertThat(tailEntries.get(2).level()).isEqualTo(LogLevel.SYSTEM);
        assertThat(tailEntries.get(2).message()).contains("50000");
        assertThat(JobLogStore.isTruncationNotice(tailEntries.get(2))).isTrue();
    }

    @Test
    void doesNotTruncateWhenExactlyAtSoftLimitAndTruncatesAcrossAttempts() {
        ConnectionProvider provider = createMigratedProvider();
        JdbcJobLogStore store = new JdbcJobLogStore(provider, 5);

        // 1. 恰好等于软上限 5 行时不触发截断提示
        String exactExec = "exec-exact";
        List<ExecutionLogEntry> fiveEntries = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            fiveEntries.add(new ExecutionLogEntry(exactExec, 1, i, "default", LogLevel.INFO, 100L + i, "m" + i));
        }
        store.appendBatch(fiveEntries);
        List<ExecutionLogEntry> exactLogs = store.query(exactExec, 1, 0, 20);
        assertThat(exactLogs).hasSize(5);
        assertThat(exactLogs).noneMatch(e -> e.level() == LogLevel.SYSTEM);

        // 2. 跨 attempt 累计超过软上限（attempt 1 写 3 行，attempt 2 写 4 行 -> 保留 2 行 + 1 条 SYSTEM）
        String retryExec = "exec-cross-attempt";
        store.appendBatch(List.of(
                new ExecutionLogEntry(retryExec, 1, 1, "default", LogLevel.INFO, 100L, "a1-1"),
                new ExecutionLogEntry(retryExec, 1, 2, "default", LogLevel.INFO, 101L, "a1-2"),
                new ExecutionLogEntry(retryExec, 1, 3, "default", LogLevel.INFO, 102L, "a1-3")
        ));
        store.appendBatch(List.of(
                new ExecutionLogEntry(retryExec, 2, 1, "default", LogLevel.INFO, 200L, "a2-1"),
                new ExecutionLogEntry(retryExec, 2, 2, "default", LogLevel.INFO, 201L, "a2-2"),
                new ExecutionLogEntry(retryExec, 2, 3, "default", LogLevel.INFO, 202L, "a2-3"),
                new ExecutionLogEntry(retryExec, 2, 4, "default", LogLevel.INFO, 203L, "a2-4")
        ));

        assertThat(store.query(retryExec, 1, 0, 20)).hasSize(3);
        List<ExecutionLogEntry> attempt2Logs = store.query(retryExec, 2, 0, 20);
        assertThat(attempt2Logs).hasSize(3);
        assertThat(attempt2Logs.get(0).message()).isEqualTo("a2-1");
        assertThat(attempt2Logs.get(1).message()).isEqualTo("a2-2");
        assertThat(attempt2Logs.get(2).level()).isEqualTo(LogLevel.SYSTEM);
        assertThat(attempt2Logs.get(2).seq()).isEqualTo(3L);
        assertThat(JobLogStore.isTruncationNotice(attempt2Logs.get(2))).isTrue();
    }

    @Test
    void acceptsUpstreamTruncationNoticeWithoutDuplicatingSystemMessage() {
        ConnectionProvider provider = createMigratedProvider();
        JdbcJobLogStore store = new JdbcJobLogStore(provider, 3);
        String executionId = "exec-upstream-notice";

        store.appendBatch(List.of(
                new ExecutionLogEntry(executionId, 1, 1, "default", LogLevel.INFO, 100L, "l1"),
                new ExecutionLogEntry(executionId, 1, 2, "default", LogLevel.INFO, 101L, "l2"),
                new ExecutionLogEntry(executionId, 1, 3, "default", LogLevel.INFO, 102L, "l3"),
                new ExecutionLogEntry(executionId, 1, 4, "default", LogLevel.SYSTEM, 103L,
                        JobLogStore.formatTruncationNotice(3))
        ));
        // 后续再来任意日志均应忽略
        store.appendBatch(List.of(
                new ExecutionLogEntry(executionId, 1, 5, "default", LogLevel.INFO, 104L, "l4")
        ));

        List<ExecutionLogEntry> all = store.query(executionId, 1, 0, 20);
        assertThat(all).hasSize(4);
        assertThat(all.stream().filter(JobLogStore::isTruncationNotice).count()).isEqualTo(1L);
        assertThat(all.get(3).seq()).isEqualTo(4L);
    }

    @Test
    void tailsLiveLogsWithDefault500msPollingAcrossAttemptsAndCompletesAfterTerminalDrain() throws Exception {
        ConnectionProvider provider = createMigratedProvider();
        JdbcJobLogStore store = new JdbcJobLogStore(provider);
        assertThat(store.tailPollInterval()).isEqualTo(Duration.ofMillis(500));

        String executionId = "exec-tail-live";
        insertExecutionRow(provider, executionId, JobExecutionStatus.RUNNING);
        store.appendBatch(List.of(
                new ExecutionLogEntry(executionId, 1, 1, "default", LogLevel.INFO, 1000L, "a1-1")
        ));

        CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
        CountDownLatch firstLogLatch = new CountDownLatch(1);
        CountDownLatch completedLatch = new CountDownLatch(1);
        AtomicInteger completeCount = new AtomicInteger(0);

        try (AutoCloseable ignored = store.tail(executionId, 1, 0, new LogTailListener() {
            @Override
            public void onLogs(List<ExecutionLogEntry> entries) {
                received.addAll(entries);
                firstLogLatch.countDown();
            }

            @Override
            public void onComplete() {
                completeCount.incrementAndGet();
                completedLatch.countDown();
            }
        })) {
            assertThat(firstLogLatch.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(completedLatch.getCount()).isEqualTo(1L);

            // 追加 attempt 1 后续日志与 attempt 2 尾批日志，然后进入终态
            store.appendBatch(List.of(
                    new ExecutionLogEntry(executionId, 1, 2, "default", LogLevel.WARN, 1100L, "a1-2"),
                    new ExecutionLogEntry(executionId, 2, 1, "default", LogLevel.INFO, 1200L, "a2-1"),
                    new ExecutionLogEntry(executionId, 2, 2, "default", LogLevel.INFO, 1300L, "a2-2")
            ));
            updateExecutionStatus(provider, executionId, JobExecutionStatus.SUCCEEDED);

            assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(completeCount.get()).isEqualTo(1);
            assertThat(received).extracting(ExecutionLogEntry::message)
                    .containsExactly("a1-1", "a1-2", "a2-1", "a2-2");
        }
    }

    @Test
    void resumesTailFromExactAttemptAndSeqCursorWithoutDuplicateOrGap() throws Exception {
        ConnectionProvider provider = createMigratedProvider();
        JdbcJobLogStore store = JdbcJobLogStore.builder(provider)
                .tailPollInterval(Duration.ofMillis(30))
                .tailBatchSize(2)
                .build();

        String executionId = "exec-tail-resume";
        insertExecutionRow(provider, executionId, JobExecutionStatus.SUCCEEDED);
        store.appendBatch(List.of(
                new ExecutionLogEntry(executionId, 1, 1, "default", LogLevel.INFO, 1000L, "a1-1"),
                new ExecutionLogEntry(executionId, 1, 2, "default", LogLevel.INFO, 1001L, "a1-2"),
                new ExecutionLogEntry(executionId, 1, 3, "default", LogLevel.INFO, 1002L, "a1-3"),
                new ExecutionLogEntry(executionId, 2, 1, "default", LogLevel.WARN, 1003L, "a2-1"),
                new ExecutionLogEntry(executionId, 2, 2, "default", LogLevel.ERROR, 1004L, "a2-2")
        ));

        CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
        CountDownLatch completedLatch = new CountDownLatch(1);
        try (AutoCloseable ignored = store.tail(executionId, 1, 2L, new LogTailListener() {
            @Override
            public void onLogs(List<ExecutionLogEntry> entries) {
                received.addAll(entries);
            }

            @Override
            public void onComplete() {
                completedLatch.countDown();
            }
        })) {
            assertThat(completedLatch.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(received).extracting(ExecutionLogEntry::message)
                    .containsExactly("a1-3", "a2-1", "a2-2");
        }
    }

    @Test
    void stopsTailImmediatelyWhenSubscriptionClosed() throws Exception {
        ConnectionProvider provider = createMigratedProvider();
        JdbcJobLogStore store = JdbcJobLogStore.builder(provider)
                .tailPollInterval(Duration.ofMillis(50))
                .build();

        String executionId = "exec-tail-close";
        insertExecutionRow(provider, executionId, JobExecutionStatus.RUNNING);
        store.appendBatch(List.of(
                new ExecutionLogEntry(executionId, 1, 1, "default", LogLevel.INFO, 1000L, "before-close")
        ));

        CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
        CountDownLatch firstSeen = new CountDownLatch(1);
        AtomicInteger completeCount = new AtomicInteger(0);

        AutoCloseable subscription = store.tail(executionId, 1, 0L, new LogTailListener() {
            @Override
            public void onLogs(List<ExecutionLogEntry> entries) {
                received.addAll(entries);
                firstSeen.countDown();
            }

            @Override
            public void onComplete() {
                completeCount.incrementAndGet();
            }
        });

        assertThat(firstSeen.await(3, TimeUnit.SECONDS)).isTrue();
        subscription.close();

        store.appendBatch(List.of(
                new ExecutionLogEntry(executionId, 1, 2, "default", LogLevel.INFO, 1100L, "after-close")
        ));
        updateExecutionStatus(provider, executionId, JobExecutionStatus.SUCCEEDED);
        Thread.sleep(150);

        assertThat(received).extracting(ExecutionLogEntry::message).containsExactly("before-close");
        assertThat(completeCount.get()).isZero();
    }

    @Test
    void handlesConcurrentAppendIdempotentlyAndRespectsSoftLimitUnderContention() throws Exception {
        ConnectionProvider provider = createMigratedProvider();
        JdbcJobLogStore store = new JdbcJobLogStore(provider, 20);
        String executionId = "exec-concurrent-log";

        // 4 个并发线程向同一 executionId 写入总计 40 行，验证不超 20 行业务日志且恰好 1 条 SYSTEM 截断提示
        CountDownLatch startGun = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(4);
        for (int t = 0; t < 4; t++) {
            final int workerIdx = t;
            Thread thread = new Thread(() -> {
                try {
                    startGun.await();
                    List<ExecutionLogEntry> batch = new ArrayList<>();
                    for (int i = 1; i <= 10; i++) {
                        long seq = workerIdx * 10L + i;
                        batch.add(new ExecutionLogEntry(
                                executionId, 1, seq, "default", LogLevel.INFO, 1000L + seq, "c-" + seq));
                    }
                    store.appendBatch(batch);
                } catch (Exception ignored) {
                } finally {
                    done.countDown();
                }
            });
            thread.start();
        }
        startGun.countDown();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();

        List<ExecutionLogEntry> all = store.query(executionId, 1, 0L, 100);
        long businessCount = all.stream().filter(e -> !JobLogStore.isTruncationNotice(e)).count();
        long noticeCount = all.stream().filter(JobLogStore::isTruncationNotice).count();
        assertThat(businessCount).isEqualTo(20L);
        assertThat(noticeCount).isEqualTo(1L);

        // 幂等重放相同 (executionId, attempt, seq) 不抛主键冲突且不重复计数
        String idempotentExec = "exec-idempotent-replay";
        List<ExecutionLogEntry> batch = List.of(
                new ExecutionLogEntry(idempotentExec, 1, 1, "default", LogLevel.INFO, 1000L, "m1"),
                new ExecutionLogEntry(idempotentExec, 1, 2, "default", LogLevel.INFO, 1001L, "m2")
        );
        store.appendBatch(batch);
        store.appendBatch(batch);
        assertThat(store.query(idempotentExec, 1, 0L, 10)).hasSize(2);
    }

    @Test
    void waitsGracePollsWhenExecutionRowBecomesVisibleShortlyAfterTailStarts() throws Exception {
        ConnectionProvider provider = createMigratedProvider();
        JdbcJobLogStore store = JdbcJobLogStore.builder(provider)
                .tailPollInterval(Duration.ofMillis(40))
                .build();

        String executionId = "exec-delayed-visibility";
        CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
        CountDownLatch completedLatch = new CountDownLatch(1);

        // 模拟事务尚未提交前已开启 tail 订阅
        try (AutoCloseable ignored = store.tail(executionId, 1, 0L, new LogTailListener() {
            @Override
            public void onLogs(List<ExecutionLogEntry> entries) {
                received.addAll(entries);
            }

            @Override
            public void onComplete() {
                completedLatch.countDown();
            }
        })) {
            // 在宽限窗口内冷表行提交可见并产生日志，最终进入终态
            Thread.sleep(30);
            insertExecutionRow(provider, executionId, JobExecutionStatus.RUNNING);
            store.appendBatch(List.of(
                    new ExecutionLogEntry(executionId, 1, 1, "default", LogLevel.INFO, 1000L, "late-commit-log")
            ));
            Thread.sleep(60);
            updateExecutionStatus(provider, executionId, JobExecutionStatus.SUCCEEDED);

            assertThat(completedLatch.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(received).extracting(ExecutionLogEntry::message).containsExactly("late-commit-log");
        }
    }

    private void insertExecutionRow(ConnectionProvider provider, String executionId, JobExecutionStatus status)
            throws Exception {
        String sql = """
                INSERT INTO ateng_job_execution (
                    id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                    trigger_source, status, scheduled_at, attempt, max_retries, failover_attempts,
                    cancel_requested, created_at, updated_at
                ) VALUES (?, 'default', 'def-1', 'demo-job', 'default', 'demo-job',
                    'MANUAL', ?, 1000, 1, 0, 0, 0, 1000, 1000)
                """;
        Connection conn = provider.getConnection();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, executionId);
            ps.setString(2, status.name());
            ps.executeUpdate();
        } finally {
            provider.releaseConnection(conn);
        }
    }

    private void updateExecutionStatus(ConnectionProvider provider, String executionId, JobExecutionStatus status)
            throws Exception {
        Connection conn = provider.getConnection();
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE ateng_job_execution SET status = ?, updated_at = 2000 WHERE id = ?")) {
            ps.setString(1, status.name());
            ps.setString(2, executionId);
            ps.executeUpdate();
        } finally {
            provider.releaseConnection(conn);
        }
    }
}
