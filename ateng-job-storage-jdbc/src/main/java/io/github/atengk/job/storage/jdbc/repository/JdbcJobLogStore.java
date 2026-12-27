package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 基于 {@code ateng_job_execution_log} 裁剪日志表的默认 {@link JobLogStore} 实现。
 *
 * <p>核心能力与护栏：</p>
 * <ol>
 *   <li>内置单次 {@code JobExecution} 维度软上限裁剪护栏（默认 {@code 50,000} 行，跨 {@code attempt} 累计），
 *       通过条带化 {@link ReentrantLock} 保护同执行并发写入并在超限时追加唯一一条 {@link LogLevel#SYSTEM} 截断提示；</li>
 *   <li>支持按 {@code (executionId, attempt, afterSeq, limit)} 精确游标分页以及幂等去重刷盘重试；</li>
 *   <li>提供默认 500ms 轻量数据库轮询实时尾随订阅（按 {@code (attempt ASC, seq ASC)} 推进，终态排空后收口）。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcJobLogStore implements JobLogStore {

    /**
     * 实时日志尾随默认轻量轮询间隔（500ms，面向 M1 SSE 日志流）。
     */
    public static final Duration DEFAULT_TAIL_POLL_INTERVAL = Duration.ofMillis(500);

    /**
     * 实时日志尾随单批最大拉取条数。
     */
    public static final int DEFAULT_TAIL_BATCH_SIZE = 200;

    private static final Logger log = LoggerFactory.getLogger(JdbcJobLogStore.class);
    private static final int EXECUTION_LOCK_STRIPES = 64;
    private static final int TAIL_NOT_FOUND_GRACE_POLLS = 3;
    private static final String TRUNCATION_LIKE_PATTERN = JobLogStore.TRUNCATION_NOTICE_PREFIX + "%";

    /**
     * 常规路径仅扫描索引与短 VARCHAR level 列，不触碰 CLOB message 列。
     */
    private static final String COUNT_EXECUTION_LOGS_FAST_SQL = """
            SELECT COUNT(*) AS total_cnt,
                   COALESCE(SUM(CASE WHEN level = 'SYSTEM' THEN 1 ELSE 0 END), 0) AS sys_cnt
            FROM ateng_job_execution_log
            WHERE execution_id = ?
            """;

    /**
     * 仅在已存在 SYSTEM 日志时执行，精准识别是否已写入软上限截断提示。
     */
    private static final String COUNT_TRUNCATION_NOTICES_SQL = """
            SELECT COUNT(*) AS trunc_cnt
            FROM ateng_job_execution_log
            WHERE execution_id = ? AND level = 'SYSTEM' AND message LIKE ?
            """;

    private static final String MAX_ATTEMPT_SEQ_SQL = """
            SELECT COALESCE(MAX(seq), 0)
            FROM ateng_job_execution_log
            WHERE execution_id = ? AND attempt = ?
            """;

    private static final String SELECT_EXISTING_SEQS_SQL = """
            SELECT seq
            FROM ateng_job_execution_log
            WHERE execution_id = ? AND attempt = ? AND seq >= ? AND seq <= ?
            """;

    private static final String INSERT_LOG_SQL = """
            INSERT INTO ateng_job_execution_log (
                execution_id, attempt, seq, tenant_id, level, logged_at, message
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String QUERY_LOGS_BASE_SQL = """
            SELECT execution_id, attempt, seq, tenant_id, level, logged_at, message
            FROM ateng_job_execution_log
            WHERE execution_id = ? AND attempt = ? AND seq > ?
            ORDER BY seq ASC
            """;

    private static final String QUERY_TAIL_LOGS_BASE_SQL = """
            SELECT execution_id, attempt, seq, tenant_id, level, logged_at, message
            FROM ateng_job_execution_log
            WHERE execution_id = ? AND (attempt > ? OR (attempt = ? AND seq > ?))
            ORDER BY attempt ASC, seq ASC
            """;

    private static final String QUERY_EXECUTION_STATUS_SQL = """
            SELECT status FROM ateng_job_execution WHERE id = ?
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final String queryLogsSql;
    private final String queryTailLogsSql;
    private final int maxLinesPerExecution;
    private final Duration tailPollInterval;
    private final int tailBatchSize;
    private final ReentrantLock[] executionLocks;

    public JdbcJobLogStore(ConnectionProvider connectionProvider) {
        this(connectionProvider, JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION);
    }

    public JdbcJobLogStore(ConnectionProvider connectionProvider, int maxLinesPerExecution) {
        this(connectionProvider, DialectDetector.detect(connectionProvider),
                maxLinesPerExecution, DEFAULT_TAIL_POLL_INTERVAL, DEFAULT_TAIL_BATCH_SIZE);
    }

    public JdbcJobLogStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this(connectionProvider, dialect,
                JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION, DEFAULT_TAIL_POLL_INTERVAL, DEFAULT_TAIL_BATCH_SIZE);
    }

    public JdbcJobLogStore(ConnectionProvider connectionProvider, SqlDialect dialect, int maxLinesPerExecution) {
        this(connectionProvider, dialect,
                maxLinesPerExecution, DEFAULT_TAIL_POLL_INTERVAL, DEFAULT_TAIL_BATCH_SIZE);
    }

    private JdbcJobLogStore(ConnectionProvider connectionProvider,
                            SqlDialect dialect,
                            int maxLinesPerExecution,
                            Duration tailPollInterval,
                            int tailBatchSize) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        String limit = dialect.limitClause();
        this.queryLogsSql = QUERY_LOGS_BASE_SQL + limit;
        this.queryTailLogsSql = QUERY_TAIL_LOGS_BASE_SQL + limit;
        if (maxLinesPerExecution <= 0) {
            throw new IllegalArgumentException("maxLinesPerExecution 必须大于 0");
        }
        Objects.requireNonNull(tailPollInterval, "tailPollInterval 不能为空");
        if (tailPollInterval.toMillis() <= 0L) {
            throw new IllegalArgumentException("tailPollInterval 必须至少为 1ms");
        }
        if (tailBatchSize <= 0) {
            throw new IllegalArgumentException("tailBatchSize 必须大于 0");
        }
        this.maxLinesPerExecution = maxLinesPerExecution;
        this.tailPollInterval = tailPollInterval;
        this.tailBatchSize = tailBatchSize;
        this.executionLocks = new ReentrantLock[EXECUTION_LOCK_STRIPES];
        for (int i = 0; i < EXECUTION_LOCK_STRIPES; i++) {
            this.executionLocks[i] = new ReentrantLock();
        }
    }

    public static Builder builder(ConnectionProvider connectionProvider) {
        return new Builder(connectionProvider);
    }

    public int maxLinesPerExecution() {
        return maxLinesPerExecution;
    }

    public Duration tailPollInterval() {
        return tailPollInterval;
    }

    public int tailBatchSize() {
        return tailBatchSize;
    }

    @Override
    public void appendBatch(List<ExecutionLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        Map<String, List<ExecutionLogEntry>> groupedByExecution = new LinkedHashMap<>();
        for (ExecutionLogEntry entry : entries) {
            if (entry == null || entry.executionId() == null || entry.executionId().isBlank()) {
                continue;
            }
            groupedByExecution.computeIfAbsent(entry.executionId(), ignored -> new ArrayList<>()).add(entry);
        }
        if (groupedByExecution.isEmpty()) {
            return;
        }

        // 按固定条带序号加锁防止 AB-BA 死锁，保证同一 executionId 并发追加时的软上限与唯一截断提示语义
        List<Integer> lockStripes = groupedByExecution.keySet().stream()
                .map(JdbcJobLogStore::stripeIndex)
                .distinct()
                .sorted()
                .toList();
        for (int stripe : lockStripes) {
            executionLocks[stripe].lock();
        }
        try {
            persistGroupedEntries(groupedByExecution, entries.size());
        } finally {
            for (int i = lockStripes.size() - 1; i >= 0; i--) {
                executionLocks[lockStripes.get(i)].unlock();
            }
        }
    }

    private void persistGroupedEntries(Map<String, List<ExecutionLogEntry>> groupedByExecution, int initialCapacity) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                List<ExecutionLogEntry> accepted = new ArrayList<>(initialCapacity);
                for (Map.Entry<String, List<ExecutionLogEntry>> group : groupedByExecution.entrySet()) {
                    filterAndGuardExecutionLogs(conn, group.getKey(), group.getValue(), accepted);
                }
                if (!accepted.isEmpty()) {
                    try (PreparedStatement ps = conn.prepareStatement(INSERT_LOG_SQL)) {
                        for (ExecutionLogEntry entry : accepted) {
                            ps.setString(1, entry.executionId());
                            ps.setInt(2, entry.attempt());
                            ps.setLong(3, entry.seq());
                            ps.setString(4, entry.tenantId());
                            ps.setString(5, entry.level().name());
                            ps.setLong(6, entry.loggedAt());
                            JdbcSupport.setNullableClob(
                                    ps, 7, entry.message() == null ? "" : entry.message(), dialect.clobSqlType());
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }
                conn.commit();
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("批量写入执行日志失败", e);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private void filterAndGuardExecutionLogs(Connection conn,
                                             String executionId,
                                             List<ExecutionLogEntry> incoming,
                                             List<ExecutionLogEntry> acceptedOut) throws SQLException {
        long existingTotal = 0L;
        long existingSystemCount = 0L;
        try (PreparedStatement ps = conn.prepareStatement(COUNT_EXECUTION_LOGS_FAST_SQL)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    existingTotal = rs.getLong("total_cnt");
                    existingSystemCount = rs.getLong("sys_cnt");
                }
            }
        }

        long existingTruncNotices = 0L;
        if (existingSystemCount > 0L) {
            try (PreparedStatement ps = conn.prepareStatement(COUNT_TRUNCATION_NOTICES_SQL)) {
                ps.setString(1, executionId);
                ps.setString(2, TRUNCATION_LIKE_PATTERN);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        existingTruncNotices = rs.getLong("trunc_cnt");
                    }
                }
            }
        }
        // 已写入过截断提示的执行直接丢弃所有后续写入，杜绝重复提示与库表膨胀
        if (existingTruncNotices > 0L) {
            return;
        }

        // 幂等去重：当刷盘重试或重放同一批 seq 时，仅针对已有数据的 attempt 检查重叠序号并跳过已落盘行
        Map<Integer, Set<Long>> existingSeqsByAttempt = existingTotal > 0L
                ? loadOverlappingExistingSeqs(conn, executionId, incoming)
                : Map.of();

        long businessCount = Math.max(0L, existingTotal - existingTruncNotices);
        Map<Integer, Long> batchMaxSeqByAttempt = new HashMap<>();
        Set<String> seenInBatch = new HashSet<>(incoming.size());

        for (ExecutionLogEntry entry : incoming) {
            if (JobLogStore.isTruncationNotice(entry)) {
                long safeSeq = resolveSafeNoticeSeq(conn, executionId, entry.attempt(), entry.seq(), batchMaxSeqByAttempt);
                acceptedOut.add(new ExecutionLogEntry(
                        executionId,
                        entry.attempt(),
                        safeSeq,
                        entry.tenantId(),
                        LogLevel.SYSTEM,
                        entry.loggedAt(),
                        entry.message()
                ));
                return;
            }

            Set<Long> existingForAttempt = existingSeqsByAttempt.get(entry.attempt());
            if ((existingForAttempt != null && existingForAttempt.contains(entry.seq()))
                    || !seenInBatch.add(entry.attempt() + ":" + entry.seq())) {
                continue;
            }

            if (businessCount < maxLinesPerExecution) {
                acceptedOut.add(entry);
                businessCount++;
                batchMaxSeqByAttempt.merge(entry.attempt(), entry.seq(), Math::max);
            } else {
                // 超过单次执行软上限：生成唯一 SYSTEM 截断提示并丢弃本批及后续所有写入
                long safeSeq = resolveSafeNoticeSeq(conn, executionId, entry.attempt(), 0L, batchMaxSeqByAttempt);
                acceptedOut.add(new ExecutionLogEntry(
                        executionId,
                        entry.attempt(),
                        safeSeq,
                        entry.tenantId(),
                        LogLevel.SYSTEM,
                        entry.loggedAt(),
                        JobLogStore.formatTruncationNotice(maxLinesPerExecution)
                ));
                return;
            }
        }
    }

    private Map<Integer, Set<Long>> loadOverlappingExistingSeqs(Connection conn,
                                                                String executionId,
                                                                List<ExecutionLogEntry> incoming) throws SQLException {
        Map<Integer, long[]> minMaxByAttempt = new HashMap<>();
        for (ExecutionLogEntry entry : incoming) {
            if (JobLogStore.isTruncationNotice(entry)) {
                continue;
            }
            minMaxByAttempt.compute(entry.attempt(), (k, range) -> {
                if (range == null) {
                    return new long[]{entry.seq(), entry.seq()};
                }
                range[0] = Math.min(range[0], entry.seq());
                range[1] = Math.max(range[1], entry.seq());
                return range;
            });
        }
        Map<Integer, Set<Long>> result = new HashMap<>();
        for (Map.Entry<Integer, long[]> attemptRange : minMaxByAttempt.entrySet()) {
            int attempt = attemptRange.getKey();
            long minSeq = attemptRange.getValue()[0];
            long maxSeq = attemptRange.getValue()[1];
            long dbMaxSeq = queryMaxSeq(conn, executionId, attempt);
            // 绝大多数顺序追加场景下 minSeq > dbMaxSeq，直接跳过范围查询零额外开销
            if (dbMaxSeq < minSeq) {
                continue;
            }
            Set<Long> seqs = new HashSet<>();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_EXISTING_SEQS_SQL)) {
                ps.setString(1, executionId);
                ps.setInt(2, attempt);
                ps.setLong(3, minSeq);
                ps.setLong(4, maxSeq);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        seqs.add(rs.getLong(1));
                    }
                }
            }
            if (!seqs.isEmpty()) {
                result.put(attempt, seqs);
            }
        }
        return result;
    }

    private long resolveSafeNoticeSeq(Connection conn,
                                      String executionId,
                                      int attempt,
                                      long preferredSeq,
                                      Map<Integer, Long> batchMaxSeqByAttempt) throws SQLException {
        long dbMaxSeq = queryMaxSeq(conn, executionId, attempt);
        long currentMax = Math.max(dbMaxSeq, batchMaxSeqByAttempt.getOrDefault(attempt, 0L));
        return preferredSeq > currentMax ? preferredSeq : currentMax + 1L;
    }

    private long queryMaxSeq(Connection conn, String executionId, int attempt) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(MAX_ATTEMPT_SEQ_SQL)) {
            ps.setString(1, executionId);
            ps.setInt(2, attempt);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    @Override
    public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
        if (executionId == null || executionId.isBlank() || attempt <= 0 || limit <= 0) {
            return List.of();
        }
        List<ExecutionLogEntry> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(queryLogsSql)) {
                ps.setString(1, executionId);
                ps.setInt(2, attempt);
                ps.setLong(3, afterSeq);
                ps.setInt(4, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(mapLogEntry(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("查询执行日志失败: " + executionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public AutoCloseable tail(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId 不能为空");
        }
        Objects.requireNonNull(listener, "listener 不能为空");

        int initialAttempt = Math.max(1, lastAttempt);
        long initialSeq = lastAttempt <= 0 ? 0L : Math.max(0L, lastSeq);
        TailSubscription subscription = new TailSubscription(executionId, initialAttempt, initialSeq, listener);
        subscription.start();
        return subscription;
    }

    private List<ExecutionLogEntry> queryAfterCursor(String executionId, int afterAttempt, long afterSeq, int limit) {
        List<ExecutionLogEntry> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(queryTailLogsSql)) {
                ps.setString(1, executionId);
                ps.setInt(2, afterAttempt);
                ps.setInt(3, afterAttempt);
                ps.setLong(4, afterSeq);
                ps.setInt(5, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(mapLogEntry(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("尾随查询执行日志失败: " + executionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private ExecutionPresence probeExecutionPresence(String executionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(QUERY_EXECUTION_STATUS_SQL)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return ExecutionPresence.NOT_FOUND;
                    }
                    return JobExecutionStatus.valueOf(rs.getString("status")).isTerminal()
                            ? ExecutionPresence.TERMINAL
                            : ExecutionPresence.ACTIVE;
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询执行终态状态失败: " + executionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private static ExecutionLogEntry mapLogEntry(ResultSet rs) throws SQLException {
        return new ExecutionLogEntry(
                rs.getString("execution_id"),
                rs.getInt("attempt"),
                rs.getLong("seq"),
                rs.getString("tenant_id"),
                LogLevel.valueOf(rs.getString("level")),
                rs.getLong("logged_at"),
                rs.getString("message")
        );
    }

    private static int stripeIndex(String executionId) {
        return Math.floorMod(executionId.hashCode(), EXECUTION_LOCK_STRIPES);
    }

    private enum ExecutionPresence {
        ACTIVE,
        TERMINAL,
        NOT_FOUND
    }

    private final class TailSubscription implements AutoCloseable {

        private final String executionId;
        private final LogTailListener listener;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final ReentrantLock waitLock = new ReentrantLock();
        private final Condition stopCondition = waitLock.newCondition();

        private int cursorAttempt;
        private long cursorSeq;
        private Thread tailThread;

        private TailSubscription(String executionId, int initialAttempt, long initialSeq, LogTailListener listener) {
            this.executionId = executionId;
            this.cursorAttempt = initialAttempt;
            this.cursorSeq = initialSeq;
            this.listener = listener;
        }

        private void start() {
            this.tailThread = new Thread(this::runLoop, "ateng-job-log-tail-" + executionId);
            this.tailThread.setDaemon(true);
            this.tailThread.start();
        }

        private void runLoop() {
            long pollIntervalMs = tailPollInterval.toMillis();
            int consecutiveNotFound = 0;
            try {
                while (!closed.get()) {
                    // 先观测终态再排空日志：Worker 严格先刷盘日志再提交终态，因此此处可无竞态地排净全部尾批日志
                    ExecutionPresence presence = probeExecutionPresence(executionId);
                    boolean receivedAny = drainAvailableLogs();
                    if (closed.get()) {
                        return;
                    }
                    if (presence == ExecutionPresence.TERMINAL) {
                        if (!receivedAny) {
                            listener.onComplete();
                            return;
                        }
                        continue;
                    }
                    if (presence == ExecutionPresence.NOT_FOUND) {
                        if (receivedAny) {
                            consecutiveNotFound = 0;
                            continue;
                        }
                        // 对事务尚未提交或短暂读延迟给予宽限轮次，避免提前误发 onComplete
                        consecutiveNotFound++;
                        if (consecutiveNotFound >= TAIL_NOT_FOUND_GRACE_POLLS) {
                            listener.onComplete();
                            return;
                        }
                    } else {
                        consecutiveNotFound = 0;
                    }
                    awaitPollInterval(pollIntervalMs);
                }
            } catch (Throwable ex) {
                if (!closed.get()) {
                    log.warn("ateng-job 执行日志尾随订阅异常退出: executionId={}", executionId, ex);
                    try {
                        listener.onError(ex);
                    } catch (Throwable callbackError) {
                        log.warn("ateng-job 日志尾随 onError 回调异常: executionId={}", executionId, callbackError);
                    }
                }
            }
        }

        private boolean drainAvailableLogs() {
            boolean receivedAny = false;
            while (!closed.get()) {
                List<ExecutionLogEntry> batch = queryAfterCursor(
                        executionId, cursorAttempt, cursorSeq, tailBatchSize);
                if (batch.isEmpty()) {
                    return receivedAny;
                }
                receivedAny = true;
                ExecutionLogEntry last = batch.get(batch.size() - 1);
                cursorAttempt = last.attempt();
                cursorSeq = last.seq();
                listener.onLogs(List.copyOf(batch));
                if (batch.size() < tailBatchSize) {
                    return true;
                }
            }
            return receivedAny;
        }

        private void awaitPollInterval(long pollIntervalMs) {
            waitLock.lock();
            try {
                if (!closed.get()) {
                    stopCondition.await(pollIntervalMs, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                if (closed.get()) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                waitLock.unlock();
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            waitLock.lock();
            try {
                stopCondition.signalAll();
            } finally {
                waitLock.unlock();
            }
            Thread thread = this.tailThread;
            if (thread != null && thread != Thread.currentThread()) {
                thread.interrupt();
                try {
                    thread.join(1000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    public static final class Builder {

        private final ConnectionProvider connectionProvider;
        private SqlDialect dialect;
        private int maxLinesPerExecution = JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION;
        private Duration tailPollInterval = DEFAULT_TAIL_POLL_INTERVAL;
        private int tailBatchSize = DEFAULT_TAIL_BATCH_SIZE;

        private Builder(ConnectionProvider connectionProvider) {
            this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        }

        public Builder dialect(SqlDialect dialect) {
            this.dialect = dialect;
            return this;
        }

        public Builder maxLinesPerExecution(int maxLinesPerExecution) {
            this.maxLinesPerExecution = maxLinesPerExecution;
            return this;
        }

        public Builder tailPollInterval(Duration tailPollInterval) {
            this.tailPollInterval = tailPollInterval;
            return this;
        }

        public Builder tailBatchSize(int tailBatchSize) {
            this.tailBatchSize = tailBatchSize;
            return this;
        }

        public JdbcJobLogStore build() {
            SqlDialect resolved = this.dialect != null ? this.dialect : DialectDetector.detect(connectionProvider);
            return new JdbcJobLogStore(
                    connectionProvider, resolved, maxLinesPerExecution, tailPollInterval, tailBatchSize);
        }
    }
}
