package io.github.atengk.job.plugin.log.s3;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.core.store.RetentionStore;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 接缝三官方 S3 / MinIO 纯 JDK 17 零 SDK 热缓冷归 {@link JobLogStore} 实现。
 *
 * <p>核心工程架构与不变量（遵循 ADR-0010）：</p>
 * <ol>
 *   <li><strong>多副本一致短命热缓</strong>：运行期日志直接写入共享关系表 {@code ateng_job_execution_log}
 *       （委托 {@link JdbcJobLogStore}），天然支持多副本 {@code ateng-job-server} 跨节点实时 SSE 尾看与单次执行 50,000 行截断护栏；</li>
 *   <li><strong>终态与分段冷归档</strong>：执行进入终态（或单次热表行数达到 {@code segmentArchiveThreshold}）后，
 *       将日志按 {@code attempt} 压缩打包为 UTF-8 {@code .jsonl.gz} 幂等上传至
 *       {@code tenants/{tenantId}/{yyyy}/{MM}/{dd}/{executionId}/attempt-{n}.jsonl.gz}，
 *       仅在确认对象存储 {@code 200 OK} 后再按已导出精确主键删除对应的 JDBC 热表行，并基于数据库各 {@code attempt}
 *       最高 {@code seq} 锚点维持跨副本强一致的 50,000 行软上限护栏；</li>
 *   <li><strong>多副本宕机兜底补归</strong>：通过 {@link #archivePendingTerminalExecutions()} 与
 *       {@link S3ArchivingRetentionStore} 嵌入调度节点周期 Retention 巡检节拍，按最早终态顺序扫描“冷表已终态但热表仍有残余日志”的
 *       {@code execution_id} 执行幂等补归，零新增归档状态表、节点崩溃零漏归、重复扫表幂等无错；</li>
 *   <li><strong>冷热透明查询与尾看</strong>：{@link #query} 与 {@link #tail} 优先读取热表，热表已归档或分段清空时
 *       无缝流式解压 S3 冷对象并按 {@code (attempt, seq)} 严格去重升序返回（含跨 {@code attempt} 自动补洞）；</li>
 *   <li><strong>纯 JDK 零 SDK 与虚拟线程一等兼容</strong>：基于 {@link AwsSigV4Signer} + {@link S3HttpClient}，
 *       零 AWS/MinIO SDK 依赖、全链路零 {@code synchronized}。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class S3JobLogStore implements JobLogStore, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(S3JobLogStore.class);

    // =========================================================================
    // 常量与 SQL 语句（纯标准 ANSI SQL，跨 8 库 + H2 + ANSI 通用）
    // =========================================================================

    private static final int ARCHIVE_LOCK_STRIPES = 64;
    private static final int MAX_PENDING_ASYNC_TASKS = 4_096;
    private static final int HOT_EXPORT_PAGE_SIZE = 2_000;
    private static final int EXACT_DELETE_BATCH_SIZE = 500;
    private static final int TAIL_NOT_FOUND_GRACE_POLLS = 3;
    private static final String CONTENT_TYPE_GZIP_JSONL = "application/gzip";
    private static final String TRUNCATION_LIKE_PATTERN = JobLogStore.TRUNCATION_NOTICE_PREFIX + "%";

    private static final String QUERY_EXECUTION_META_SQL = """
            SELECT tenant_id, status, attempt, created_at, finished_at
            FROM ateng_job_execution
            WHERE id = ?
            """;

    private static final String QUERY_HOT_FALLBACK_META_SQL = """
            SELECT MIN(tenant_id) AS tenant_id, MIN(logged_at) AS min_logged_at
            FROM ateng_job_execution_log
            WHERE execution_id = ?
            """;

    private static final String QUERY_HOT_ATTEMPTS_SQL = """
            SELECT DISTINCT attempt
            FROM ateng_job_execution_log
            WHERE execution_id = ?
            ORDER BY attempt ASC
            """;

    /**
     * 跨副本无状态软上限核算：利用分段归档始终保留每轮 attempt 最高 seq 锚点行这一不变量，
     * 通过每轮 attempt 的 MAX(seq) 直接得出精准累计行数，既不双重计数又无需单机内存状态表。
     */
    private static final String QUERY_EXECUTION_ATTEMPT_PROGRESS_SQL = """
            SELECT attempt,
                   COUNT(*) AS row_cnt,
                   COALESCE(MIN(seq), 0) AS min_seq,
                   COALESCE(MAX(seq), 0) AS max_seq,
                   COALESCE(SUM(CASE WHEN level = 'SYSTEM' THEN 1 ELSE 0 END), 0) AS sys_cnt
            FROM ateng_job_execution_log
            WHERE execution_id = ?
            GROUP BY attempt
            """;

    private static final String COUNT_TRUNCATION_NOTICES_SQL = """
            SELECT COUNT(*) AS trunc_cnt
            FROM ateng_job_execution_log
            WHERE execution_id = ? AND level = 'SYSTEM' AND message LIKE ?
            """;

    private static final String COUNT_HOT_ATTEMPT_ROWS_SQL = """
            SELECT COUNT(*) AS cnt, COALESCE(MIN(seq), 0) AS min_seq, COALESCE(MAX(seq), 0) AS max_seq
            FROM ateng_job_execution_log
            WHERE execution_id = ? AND attempt = ?
            """;

    private static final String DELETE_HOT_LOG_EXACT_PK_SQL = """
            DELETE FROM ateng_job_execution_log
            WHERE execution_id = ? AND attempt = ? AND seq = ?
            """;

    /**
     * 优先按最早终态时间扫描待兜底补归执行（复用 idx_ateng_job_exec_retention 索引），与 Retention 清理顺序完全一致。
     */
    private static final String SELECT_PENDING_TERMINAL_EXECUTIONS_BASE_SQL = """
            SELECT e.id
            FROM ateng_job_execution e
            WHERE e.status IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'DISCARDED')
              AND e.finished_at IS NOT NULL
              AND e.finished_at <= ?
              AND EXISTS (
                  SELECT 1 FROM ateng_job_execution_log l WHERE l.execution_id = e.id
              )
            ORDER BY e.finished_at ASC, e.id ASC
            """;

    private static final String EXISTS_UNARCHIVED_TERMINAL_LOGS_ALL_BASE_SQL = """
            SELECT e.id
            FROM ateng_job_execution e
            WHERE e.status IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'DISCARDED')
              AND EXISTS (
                  SELECT 1 FROM ateng_job_execution_log l WHERE l.execution_id = e.id
              )
            """;

    private static final String EXISTS_UNARCHIVED_TERMINAL_LOGS_BEFORE_BASE_SQL = """
            SELECT e.id
            FROM ateng_job_execution e
            WHERE e.status IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'DISCARDED')
              AND e.finished_at IS NOT NULL
              AND e.finished_at < ?
              AND EXISTS (
                  SELECT 1 FROM ateng_job_execution_log l WHERE l.execution_id = e.id
              )
            """;

    private static final String QUERY_HOT_AFTER_CURSOR_BASE_SQL = """
            SELECT execution_id, attempt, seq, tenant_id, level, logged_at, message
            FROM ateng_job_execution_log
            WHERE execution_id = ? AND (attempt > ? OR (attempt = ? AND seq > ?))
            ORDER BY attempt ASC, seq ASC
            """;

    /**
     * 单轮周期兜底补归执行摘要。
     *
     * @param archivedExecutions 本轮成功完成补归的执行实例数
     * @param archivedLines      本轮归档并清理的 JDBC 热表日志总行数
     * @param failedExecutions   本轮因对象存储异常暂时补归失败的执行实例数（保留热行待下轮重试）
     * @param hasMorePending     本轮扫描是否触及 {@code archiveBatchSize} 上限仍有待补归积压
     */
    public record ArchiveSweepResult(
            int archivedExecutions,
            int archivedLines,
            int failedExecutions,
            boolean hasMorePending
    ) {
    }

    private record ExecutionMeta(
            String tenantId,
            JobExecutionStatus status,
            int maxAttempt,
            long createdAtMs,
            Long finishedAtMs
    ) {
        boolean isTerminal() {
            return status != null && status.isTerminal();
        }
    }

    private record HotRangeStats(long count, long minSeq, long maxSeq) {
    }

    private record AttemptProgress(int attempt, long rowCount, long minSeq, long maxSeq, long systemCount) {
    }

    private record SegmentCandidate(String executionId, int attempt) {
    }

    // =========================================================================
    // 核心字段
    // =========================================================================

    private final S3LogStoreConfig config;
    private final Supplier<ConnectionProvider> connectionProviderSupplier;
    private final Supplier<SqlDialect> dialectSupplier;
    private final Clock clock;
    private final S3HttpClient s3Client;

    private final ReentrantLock initLock = new ReentrantLock();
    private volatile HotStorageContext hotContext;

    private final ReentrantLock[] archiveLocks;
    private final ScheduledExecutorService archiveExecutor;
    private final Set<String> scheduledArchiveExecutions = ConcurrentHashMap.newKeySet();
    private final Set<String> scheduledSegmentKeys = ConcurrentHashMap.newKeySet();
    private final Set<S3TailSubscription> activeTails = ConcurrentHashMap.newKeySet();

    private final AtomicBoolean bucketChecked = new AtomicBoolean(false);
    private final ReentrantLock bucketInitLock = new ReentrantLock();
    private final AtomicLong archivedExecutionCount = new AtomicLong(0L);
    private final AtomicLong archivedLineCount = new AtomicLong(0L);
    private final AtomicLong segmentArchiveCount = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private record HotStorageContext(
            ConnectionProvider connectionProvider,
            SqlDialect dialect,
            JdbcJobLogStore hotLogStore,
            String selectPendingTerminalSql,
            String existsUnarchivedAllSql,
            String existsUnarchivedBeforeSql,
            String queryHotAfterCursorSql
    ) {
    }

    // =========================================================================
    // 构造器
    // =========================================================================

    /**
     * 构造纯 Java {@link S3JobLogStore}（自动探测数据库方言并使用 UTC 系统时钟）。
     */
    public S3JobLogStore(S3LogStoreConfig config, ConnectionProvider connectionProvider) {
        this(config, connectionProvider, null, Clock.systemUTC());
    }

    /**
     * 构造带显式方言与时钟的 {@link S3JobLogStore}。
     */
    public S3JobLogStore(S3LogStoreConfig config,
                         ConnectionProvider connectionProvider,
                         SqlDialect dialect,
                         Clock clock) {
        this(
                config,
                () -> Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空"),
                () -> dialect != null ? dialect : DialectDetector.detect(connectionProvider),
                () -> Objects.requireNonNull(clock, "clock 不能为空")
        );
    }

    /**
     * 懒装配构造器（供 Spring Boot 自动装配先于 {@code AtengJobAutoConfiguration} 注册时零循环依赖地延迟解析 JDBC 与集群时钟）。
     */
    public S3JobLogStore(S3LogStoreConfig config,
                         Supplier<ConnectionProvider> connectionProviderSupplier,
                         Supplier<SqlDialect> dialectSupplier,
                         Supplier<Clock> clockSupplier) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.connectionProviderSupplier = Objects.requireNonNull(connectionProviderSupplier, "connectionProviderSupplier 不能为空");
        this.dialectSupplier = dialectSupplier;
        Objects.requireNonNull(clockSupplier, "clockSupplier 不能为空");
        this.clock = new LazyDelegateClock(clockSupplier);
        this.s3Client = new S3HttpClient(config, this.clock);

        this.archiveLocks = new ReentrantLock[ARCHIVE_LOCK_STRIPES];
        for (int i = 0; i < ARCHIVE_LOCK_STRIPES; i++) {
            this.archiveLocks[i] = new ReentrantLock();
        }
        AtomicInteger workerSeq = new AtomicInteger(1);
        this.archiveExecutor = Executors.newScheduledThreadPool(config.archiveWorkerThreads(), r -> {
            Thread t = new Thread(r, "ateng-job-s3-archive-" + workerSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    public S3LogStoreConfig config() {
        return config;
    }

    /** 累计成功完成终态冷归档的执行实例次数。 */
    public long archivedExecutionCount() {
        return archivedExecutionCount.get();
    }

    /** 累计冷归档并从 JDBC 热表清理的日志总行数。 */
    public long archivedLineCount() {
        return archivedLineCount.get();
    }

    /** 累计运行期热表超阈值触发的分段归档次数。 */
    public long segmentArchiveCount() {
        return segmentArchiveCount.get();
    }

    /** 当前活跃中的 {@code tail()} 订阅数量。 */
    public int activeTailCount() {
        return activeTails.size();
    }

    /**
     * 构造只读旁路终态归档监听器（当执行进入终态时按需异步触发 S3 压缩冷归档，严禁阻断主状态机）。
     */
    public ExecutionEventSink asTerminationEventSink() {
        return this::onExecutionEvent;
    }

    /**
     * 将底层 {@link RetentionStore} 包装为带多副本宕机兜底补归能力的 {@link S3ArchivingRetentionStore}。
     */
    public RetentionStore wrapRetentionStore(RetentionStore delegate) {
        return new S3ArchivingRetentionStore(this, delegate);
    }

    // =========================================================================
    // 1. appendBatch：多副本一致热表写入 + 跨副本无状态分段软上限护栏 + 分段归档触发
    // =========================================================================

    @Override
    public void appendBatch(List<ExecutionLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        HotStorageContext ctx = requireHotContext();
        // 当开启运行期分段归档时，基于数据库每轮 attempt 的 MAX(seq) 锚点执行跨副本一致软上限校验（无单机内存状态、无双重计数）
        List<ExecutionLogEntry> effective = config.segmentArchiveThreshold() > 0
                ? enforceStatelessSegmentAwareSoftLimit(ctx, entries)
                : entries;
        if (effective.isEmpty()) {
            return;
        }
        ctx.hotLogStore().appendBatch(effective);

        if (config.asyncArchiveEnabled() && config.segmentArchiveThreshold() > 0 && !closed.get()) {
            maybeScheduleSegmentArchives(effective);
        }
    }

    /**
     * 跨副本无状态软上限保护：
     * <ul>
     *   <li>仅在检测到热表已发生过分段清理（存在某轮 {@code min_seq > 1} 或单批潜在突破上限）时精准按每轮 {@code MAX(seq)} 汇总累计行数；</li>
     *   <li>同一 {@code attempt} 的累计业务行数以 {@code MAX(existingMaxSeq, incomingSeq)} 计算，绝不叠加已分段行数导致双重计数；</li>
     *   <li>不维护任何单机内存计数器，彻底杜绝多副本失守、DB 失败污染与内存泄漏。</li>
     * </ul>
     */
    private List<ExecutionLogEntry> enforceStatelessSegmentAwareSoftLimit(HotStorageContext ctx,
                                                                          List<ExecutionLogEntry> entries) {
        Map<String, List<ExecutionLogEntry>> grouped = new LinkedHashMap<>();
        for (ExecutionLogEntry entry : entries) {
            if (entry == null || entry.executionId() == null || entry.executionId().isBlank()) {
                continue;
            }
            grouped.computeIfAbsent(entry.executionId(), ignored -> new ArrayList<>()).add(entry);
        }
        if (grouped.isEmpty()) {
            return List.of();
        }

        int maxLines = config.maxLinesPerExecution();
        List<ExecutionLogEntry> result = new ArrayList<>(entries.size());
        for (Map.Entry<String, List<ExecutionLogEntry>> group : grouped.entrySet()) {
            String execId = group.getKey();
            List<ExecutionLogEntry> incoming = group.getValue();
            List<AttemptProgress> progressList = queryAttemptProgress(ctx, execId);
            boolean hasSegmentedHistory = false;
            boolean hasSystemRow = false;
            Map<Integer, Long> maxSeqByAttempt = new HashMap<>(progressList.size());
            for (AttemptProgress p : progressList) {
                if (p.minSeq() > 1L || p.maxSeq() > p.rowCount()) {
                    hasSegmentedHistory = true;
                }
                if (p.systemCount() > 0L) {
                    hasSystemRow = true;
                }
                maxSeqByAttempt.put(p.attempt(), p.maxSeq());
            }
            // 未发生过运行期分段清理的常规任务，直接交由 JdbcJobLogStore 原生护栏处理零额外逻辑
            if (!hasSegmentedHistory) {
                result.addAll(incoming);
                continue;
            }
            if (hasSystemRow && hasExistingTruncationNotice(ctx, execId)) {
                // 已写入过截断提示的执行直接短路丢弃后续行
                continue;
            }

            long totalAccumulated = 0L;
            for (Long m : maxSeqByAttempt.values()) {
                totalAccumulated += m;
            }

            Set<String> seenInBatch = new HashSet<>(incoming.size());
            for (ExecutionLogEntry entry : incoming) {
                if (JobLogStore.isTruncationNotice(entry)) {
                    result.add(entry);
                    break;
                }
                if (!seenInBatch.add(entry.attempt() + ":" + entry.seq())) {
                    continue;
                }
                long prevAttemptMax = maxSeqByAttempt.getOrDefault(entry.attempt(), 0L);
                if (entry.seq() <= prevAttemptMax) {
                    // 低于当前高水位的重试或乱序行放行给 JdbcJobLogStore 做精确主键去重
                    result.add(entry);
                    continue;
                }
                long delta = entry.seq() - prevAttemptMax;
                if (totalAccumulated + delta <= maxLines) {
                    totalAccumulated += delta;
                    maxSeqByAttempt.put(entry.attempt(), entry.seq());
                    result.add(entry);
                } else {
                    long noticeSeq = prevAttemptMax + 1L;
                    result.add(new ExecutionLogEntry(
                            execId,
                            entry.attempt(),
                            noticeSeq,
                            entry.tenantId(),
                            LogLevel.SYSTEM,
                            entry.loggedAt(),
                            JobLogStore.formatTruncationNotice(maxLines)
                    ));
                    break;
                }
            }
        }
        return result;
    }

    private void maybeScheduleSegmentArchives(List<ExecutionLogEntry> entries) {
        int threshold = config.segmentArchiveThreshold();
        if (threshold <= 0 || scheduledSegmentKeys.size() >= MAX_PENDING_ASYNC_TASKS) {
            return;
        }
        // 按 (executionId, attempt) 维度统计本批 [minSeq, maxSeq]，仅当批次跨越 threshold 倍增边界时触发一次探测
        Map<SegmentCandidate, long[]> rangesByCandidate = new LinkedHashMap<>();
        for (ExecutionLogEntry entry : entries) {
            if (entry == null || entry.executionId() == null || entry.executionId().isBlank()) {
                continue;
            }
            SegmentCandidate cand = new SegmentCandidate(entry.executionId(), entry.attempt());
            long seq = entry.seq();
            rangesByCandidate.compute(cand, (k, r) -> {
                if (r == null) {
                    return new long[]{seq, seq};
                }
                r[0] = Math.min(r[0], seq);
                r[1] = Math.max(r[1], seq);
                return r;
            });
        }
        for (Map.Entry<SegmentCandidate, long[]> item : rangesByCandidate.entrySet()) {
            SegmentCandidate cand = item.getKey();
            long minSeq = item.getValue()[0];
            long maxSeq = item.getValue()[1];
            // 仅当本批跨越了任意 k * threshold 边界（如 10000、20000）或正好覆盖到阈值后 1 条锚点时提交异步检查
            boolean crossedBoundary = maxSeq > threshold
                    && ((minSeq - 1L) / threshold < maxSeq / threshold || (maxSeq - 1L) % threshold == 0L);
            if (!crossedBoundary) {
                continue;
            }
            String segKey = cand.executionId() + "#" + cand.attempt();
            if (scheduledSegmentKeys.add(segKey)) {
                try {
                    archiveExecutor.execute(() -> {
                        try {
                            archiveHotSegmentIfNeeded(cand.executionId(), cand.attempt());
                        } catch (Exception ex) {
                            log.warn("运行期热表分段归档 S3 失败，将保留热行待终态兜底归档 [executionId={}, attempt={}]: {}",
                                    cand.executionId(), cand.attempt(), ex.getMessage());
                        } finally {
                            scheduledSegmentKeys.remove(segKey);
                        }
                    });
                } catch (RejectedExecutionException ignored) {
                    scheduledSegmentKeys.remove(segKey);
                }
            }
        }
    }

    /**
     * 运行期热表分段归档：当指定 {@code (executionId, attempt)} 热表行数超过 {@code segmentArchiveThreshold} 时，
     * 将 {@code seq < maxSeq} 压缩上传至 {@code attempt-{n}.part-*.jsonl.gz} 并在确认 200 OK 后按精确主键释放旧热行，
     * 保留最高 {@code maxSeq} 锚点行确保多副本软上限核算与运行中写入顺序不受干扰。
     *
     * @return 本次分段归档并清理的热表行数
     */
    public int archiveHotSegmentIfNeeded(String executionId, int attempt) {
        int threshold = config.segmentArchiveThreshold();
        if (closed.get() || threshold <= 0 || executionId == null || executionId.isBlank() || attempt <= 0) {
            return 0;
        }
        ReentrantLock stripeLock = archiveLocks[stripeIndex(executionId)];
        stripeLock.lock();
        try {
            HotStorageContext ctx = requireHotContext();
            ExecutionMeta meta = loadExecutionMeta(ctx, executionId);
            if (meta == null) {
                return 0;
            }
            if (meta.isTerminal()) {
                return archiveExecutionLocked(ctx, executionId, meta);
            }
            HotRangeStats stats = queryHotRangeStats(ctx, executionId, attempt);
            // 至少保留 1 条最新锚点行，故需 count > threshold
            if (stats.count() <= threshold || stats.maxSeq() <= stats.minSeq()) {
                return 0;
            }
            long cutoffSeq = stats.maxSeq() - 1L;
            List<ExecutionLogEntry> segmentRows = loadHotAttemptLogsUpToSeq(ctx, executionId, attempt, cutoffSeq);
            if (segmentRows.isEmpty()) {
                return 0;
            }
            long startSeq = segmentRows.get(0).seq();
            long endSeq = segmentRows.get(segmentRows.size() - 1).seq();
            ensureBucketReadyIfConfigured();

            byte[] gzipBytes = S3LogJsonlCodec.encodeGzipJsonl(segmentRows);
            String segmentKey = config.buildSegmentObjectKey(
                    meta.tenantId(), meta.createdAtMs(), executionId, attempt, startSeq, endSeq);
            s3Client.putObject(segmentKey, gzipBytes, CONTENT_TYPE_GZIP_JSONL);

            // 严格按本次已导出上传的精确 seq 主键批量删除热表行，杜绝范围删误删并发乱序晚到行
            int deleted = deleteHotLogsExactSeqs(ctx, executionId, attempt, segmentRows);
            segmentArchiveCount.incrementAndGet();
            archivedLineCount.addAndGet(deleted);

            // 多副本孤儿分段防护：上传后复查若执行已切换为终态，立即触发终态合并清理临时 part-* 对象
            ExecutionMeta postMeta = loadExecutionMeta(ctx, executionId);
            if (postMeta != null && postMeta.isTerminal()) {
                archiveExecutionLocked(ctx, executionId, postMeta);
            }
            return deleted;
        } catch (IOException ex) {
            throw new AtengJobException("压缩运行期分段日志失败: executionId=" + executionId, ex);
        } finally {
            stripeLock.unlock();
        }
    }

    // =========================================================================
    // 2. query：冷热透明游标分页查询（先查热表，已归档或分段时流式解压 S3）
    // =========================================================================

    @Override
    public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
        if (executionId == null || executionId.isBlank() || attempt <= 0 || limit <= 0) {
            return List.of();
        }
        HotStorageContext ctx = requireHotContext();
        List<ExecutionLogEntry> hotEntries = ctx.hotLogStore().query(executionId, attempt, afterSeq, limit);
        boolean hasPrefixGap = !hotEntries.isEmpty() && hotEntries.get(0).seq() > afterSeq + 1L;

        // 常规热表命中且首条紧贴 afterSeq + 1（无前缀分段空洞），零 S3 往返直接返回
        if (!hotEntries.isEmpty() && !hasPrefixGap) {
            return hotEntries;
        }

        ExecutionMeta meta = loadExecutionMeta(ctx, executionId);
        if (meta == null) {
            return hotEntries;
        }

        // 1. 优先尝试权威终态冷归档单文件（区分 404 不存在 vs 200 存在但游标已读尽，杜绝末页多余 ListObjectsV2）
        String archiveKey = config.buildArchiveObjectKey(meta.tenantId(), meta.createdAtMs(), executionId, attempt);
        Optional<List<ExecutionLogEntry>> coldResult = readRangeFromS3Object(
                archiveKey, executionId, attempt, afterSeq, limit);
        if (coldResult.isPresent()) {
            List<ExecutionLogEntry> coldEntries = coldResult.get();
            if (hotEntries.isEmpty()) {
                return coldEntries;
            }
            return mergeAndLimit(coldEntries, hotEntries, afterSeq, limit);
        }

        // 2. 若未开启分段归档且热表已有连续数据，则无需列举临时分段对象
        if (config.segmentArchiveThreshold() <= 0 && !hotEntries.isEmpty()) {
            return hotEntries;
        }

        // 3. 检索运行期分段归档对象（attempt-{n}.part-*），按需流式解压合并分段与热行
        String segmentPrefix = config.buildSegmentPrefix(meta.tenantId(), meta.createdAtMs(), executionId, attempt);
        List<String> segmentKeys = listSegmentKeysQuietly(segmentPrefix);
        if (segmentKeys.isEmpty()) {
            return hotEntries;
        }

        TreeMap<Long, ExecutionLogEntry> merged = new TreeMap<>();
        for (String segKey : segmentKeys) {
            if (segmentEndsAtOrBefore(segKey, afterSeq)) {
                continue;
            }
            Optional<List<ExecutionLogEntry>> segRowsOpt = readRangeFromS3Object(
                    segKey, executionId, attempt, afterSeq, limit);
            if (segRowsOpt.isPresent()) {
                for (ExecutionLogEntry row : segRowsOpt.get()) {
                    merged.putIfAbsent(row.seq(), row);
                }
            }
            if (hasContiguousPrefix(merged, afterSeq + 1L, limit)) {
                break;
            }
        }
        for (ExecutionLogEntry hot : hotEntries) {
            if (hot.seq() > afterSeq) {
                merged.putIfAbsent(hot.seq(), hot);
            }
        }
        return takeFirstLimit(merged, limit);
    }

    // =========================================================================
    // 3. tail：多副本共享热表实时尾看 + 跨 attempt/分段无缝补洞 + 终态收口
    // =========================================================================

    @Override
    public AutoCloseable tail(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId 不能为空");
        }
        Objects.requireNonNull(listener, "listener 不能为空");
        if (closed.get()) {
            throw new IllegalStateException("S3JobLogStore 已关闭");
        }

        int initialAttempt = Math.max(1, lastAttempt);
        long initialSeq = lastAttempt <= 0 ? 0L : Math.max(0L, lastSeq);
        S3TailSubscription subscription = new S3TailSubscription(executionId, initialAttempt, initialSeq, listener);
        activeTails.add(subscription);
        if (closed.get()) {
            activeTails.remove(subscription);
            throw new IllegalStateException("S3JobLogStore 已关闭");
        }
        subscription.start();
        return subscription;
    }

    // =========================================================================
    // 4. 终态即时异步归档 + 周期 Retention 兜底补归
    // =========================================================================

    private void onExecutionEvent(ExecutionEvent event) {
        if (event == null || event.type() == null || event.executionId() == null || event.executionId().isBlank()) {
            return;
        }
        if (!isTerminalEvent(event.type()) || !config.asyncArchiveEnabled() || closed.get()) {
            return;
        }
        triggerAsyncArchive(event.executionId());
    }

    private static boolean isTerminalEvent(ExecutionEventType type) {
        return type == ExecutionEventType.EXECUTION_SUCCEEDED
                || type == ExecutionEventType.EXECUTION_FAILED
                || type == ExecutionEventType.EXECUTION_CANCELLED
                || type == ExecutionEventType.EXECUTION_DISCARDED;
    }

    /**
     * 异步提交单个终态执行的 S3 压缩冷归档任务（按 {@code archiveGracePeriod} 宽限排空后执行，自动去重防重复入队）。
     */
    public void triggerAsyncArchive(String executionId) {
        if (closed.get() || executionId == null || executionId.isBlank()) {
            return;
        }
        if (scheduledArchiveExecutions.size() >= MAX_PENDING_ASYNC_TASKS) {
            log.warn("S3 异步归档队列已达上限 {}，交由周期 Retention 兜底补归: executionId={}",
                    MAX_PENDING_ASYNC_TASKS, executionId);
            return;
        }
        if (!scheduledArchiveExecutions.add(executionId)) {
            return;
        }
        long delayMs = config.archiveGracePeriod().toMillis();
        Runnable task = () -> {
            try {
                if (!closed.get()) {
                    archiveExecutionNow(executionId);
                }
            } catch (Exception ex) {
                log.warn("S3 终态异步归档失败，已保留热表行交由周期 Retention 兜底补归 [executionId={}]: {}",
                        executionId, ex.getMessage());
            } finally {
                scheduledArchiveExecutions.remove(executionId);
            }
        };
        try {
            if (delayMs > 0L) {
                archiveExecutor.schedule(task, delayMs, TimeUnit.MILLISECONDS);
            } else {
                archiveExecutor.execute(task);
            }
        } catch (RejectedExecutionException ignored) {
            scheduledArchiveExecutions.remove(executionId);
        }
    }

    /**
     * 立即同步归档指定终态执行实例的全部残余热表日志至 S3（确认 200 OK 后再按精确主键删除 JDBC 热行；完全幂等）。
     *
     * @param executionId 执行实例 ID
     * @return 本次归档并从热表清理的日志行数
     */
    public int archiveExecutionNow(String executionId) {
        if (closed.get() || executionId == null || executionId.isBlank()) {
            return 0;
        }
        ReentrantLock stripeLock = archiveLocks[stripeIndex(executionId)];
        stripeLock.lock();
        try {
            HotStorageContext ctx = requireHotContext();
            ExecutionMeta meta = loadExecutionMeta(ctx, executionId);
            if (meta == null || !meta.isTerminal()) {
                return 0;
            }
            return archiveExecutionLocked(ctx, executionId, meta);
        } finally {
            stripeLock.unlock();
        }
    }

    /**
     * 多副本宕机兜底补归扫描：按最早终态时间优先扫描“冷表已终态（超宽限期）但热表仍有残余日志”的
     * {@code execution_id}，逐个执行幂等压缩上传 S3 并清理残余热行；重复调用幂等无错。
     *
     * @return 本轮兜底补归统计结果（含是否仍有更多待补归积压标志）
     */
    public ArchiveSweepResult archivePendingTerminalExecutions() {
        if (closed.get()) {
            return new ArchiveSweepResult(0, 0, 0, false);
        }
        HotStorageContext ctx = requireHotContext();
        long cutoffMs = clock.millis() - config.archiveGracePeriod().toMillis();
        int batchLimit = config.archiveBatchSize();
        List<String> pendingIds = queryPendingTerminalExecutionIds(ctx, cutoffMs, batchLimit);
        if (pendingIds.isEmpty()) {
            return new ArchiveSweepResult(0, 0, 0, false);
        }

        int archivedExecs = 0;
        int archivedLines = 0;
        int failedExecs = 0;
        for (String execId : pendingIds) {
            if (closed.get()) {
                break;
            }
            try {
                int lines = archiveExecutionNow(execId);
                if (lines > 0) {
                    archivedExecs++;
                    archivedLines += lines;
                }
            } catch (Exception ex) {
                failedExecs++;
                log.warn("周期兜底补归 S3 失败，保留热表行待下轮重试 [executionId={}]: {}", execId, ex.getMessage());
            }
        }
        boolean hasMorePending = pendingIds.size() >= batchLimit;
        return new ArchiveSweepResult(archivedExecs, archivedLines, failedExecs, hasMorePending);
    }

    /**
     * 检测数据库中是否存在任何“冷表已进入终态（含宽限期内）但热表仍有未归档残余日志”的执行记录。
     */
    boolean hasAnyUnarchivedTerminalLogs() {
        HotStorageContext ctx = requireHotContext();
        return existsRow(ctx, ctx.existsUnarchivedAllSql(), null);
    }

    /**
     * 检测数据库中是否存在“冷表终态早于 {@code finishedBeforeMs} 但热表仍有未归档残余日志”的执行记录。
     */
    boolean hasUnarchivedTerminalLogsFinishedBefore(long finishedBeforeMs) {
        HotStorageContext ctx = requireHotContext();
        return existsRow(ctx, ctx.existsUnarchivedBeforeSql(), finishedBeforeMs);
    }

    private int archiveExecutionLocked(HotStorageContext ctx, String executionId, ExecutionMeta meta) {
        List<Integer> hotAttempts = queryHotAttempts(ctx, executionId);
        if (hotAttempts.isEmpty()) {
            return 0;
        }
        ensureBucketReadyIfConfigured();

        int totalDeleted = 0;
        for (int attempt : hotAttempts) {
            totalDeleted += archiveSingleAttemptLocked(ctx, executionId, meta, attempt);
        }
        if (totalDeleted > 0) {
            archivedExecutionCount.incrementAndGet();
            archivedLineCount.addAndGet(totalDeleted);
        }
        return totalDeleted;
    }

    private int archiveSingleAttemptLocked(HotStorageContext ctx,
                                           String executionId,
                                           ExecutionMeta meta,
                                           int attempt) {
        // 1. 全量读取热表当前该 attempt 的全部日志行
        List<ExecutionLogEntry> hotRows = loadAllHotAttemptLogs(ctx, executionId, attempt);
        if (hotRows.isEmpty()) {
            return 0;
        }

        String archiveKey = config.buildArchiveObjectKey(meta.tenantId(), meta.createdAtMs(), executionId, attempt);
        String segmentPrefix = config.buildSegmentPrefix(meta.tenantId(), meta.createdAtMs(), executionId, attempt);

        // 2. 防并发覆盖与多段汇总：并集去重合并所有运行期分段对象 + 已有权威冷对象（若并发副本已写过）+ 热表行
        TreeMap<Long, ExecutionLogEntry> merged = new TreeMap<>();
        List<String> segmentKeys = listSegmentKeysQuietly(segmentPrefix);
        for (String segKey : segmentKeys) {
            for (ExecutionLogEntry row : readAllFromS3Object(segKey)) {
                merged.putIfAbsent(row.seq(), row);
            }
        }
        for (ExecutionLogEntry existingCold : readAllFromS3Object(archiveKey)) {
            merged.putIfAbsent(existingCold.seq(), existingCold);
        }
        for (ExecutionLogEntry hot : hotRows) {
            merged.putIfAbsent(hot.seq(), hot);
        }

        // 3. 压缩打包 UTF-8 .jsonl.gz 并幂等上传至 S3 权威对象键，仅在确认 2xx 后才删除 JDBC 热行
        byte[] gzipBytes;
        try {
            gzipBytes = S3LogJsonlCodec.encodeGzipJsonl(new ArrayList<>(merged.values()));
        } catch (IOException ex) {
            throw new AtengJobException("压缩归档日志失败: executionId=" + executionId + ", attempt=" + attempt, ex);
        }
        s3Client.putObject(archiveKey, gzipBytes, CONTENT_TYPE_GZIP_JSONL);

        // 4. 确认 200 OK 后严格按本次已上传的精确 seq 主键批量删除热表行，防止误删并发乱序晚到行
        int deleted = deleteHotLogsExactSeqs(ctx, executionId, attempt, hotRows);

        // 5. 清理已合并进权威单文件的临时分段对象（清理失败不影响本次归档正确性）
        for (String segKey : segmentKeys) {
            try {
                s3Client.deleteObject(segKey);
            } catch (Exception ex) {
                log.debug("清理已合并的 S3 临时分段对象失败 [key={}]: {}", segKey, ex.getMessage());
            }
        }
        return deleted;
    }

    // =========================================================================
    // 5. JDBC 热表辅助查询与删除
    // =========================================================================

    private HotStorageContext requireHotContext() {
        HotStorageContext existing = this.hotContext;
        if (existing != null) {
            return existing;
        }
        initLock.lock();
        try {
            if (this.hotContext != null) {
                return this.hotContext;
            }
            ConnectionProvider provider = Objects.requireNonNull(
                    connectionProviderSupplier.get(), "S3JobLogStore 缺少可用的 ConnectionProvider");
            SqlDialect suppliedDialect = dialectSupplier != null ? dialectSupplier.get() : null;
            SqlDialect resolvedDialect = suppliedDialect != null
                    ? suppliedDialect
                    : DialectDetector.detect(provider);
            JdbcJobLogStore hotStore = JdbcJobLogStore.builder(provider)
                    .dialect(resolvedDialect)
                    .maxLinesPerExecution(config.maxLinesPerExecution())
                    .tailPollInterval(config.tailPollInterval())
                    .tailBatchSize(config.tailBatchSize())
                    .build();
            HotStorageContext created = new HotStorageContext(
                    provider,
                    resolvedDialect,
                    hotStore,
                    resolvedDialect.applyLimit(SELECT_PENDING_TERMINAL_EXECUTIONS_BASE_SQL),
                    resolvedDialect.applyLimit(EXISTS_UNARCHIVED_TERMINAL_LOGS_ALL_BASE_SQL),
                    resolvedDialect.applyLimit(EXISTS_UNARCHIVED_TERMINAL_LOGS_BEFORE_BASE_SQL),
                    resolvedDialect.applyLimit(QUERY_HOT_AFTER_CURSOR_BASE_SQL)
            );
            this.hotContext = created;
            return created;
        } finally {
            initLock.unlock();
        }
    }

    private void ensureBucketReadyIfConfigured() {
        if (!config.autoCreateBucket() || bucketChecked.get()) {
            return;
        }
        bucketInitLock.lock();
        try {
            if (!bucketChecked.get()) {
                s3Client.ensureBucketExists();
                bucketChecked.set(true);
            }
        } finally {
            bucketInitLock.unlock();
        }
    }

    private ExecutionMeta loadExecutionMeta(HotStorageContext ctx, String executionId) {
        Connection conn = null;
        try {
            conn = ctx.connectionProvider().getConnection();
            try (PreparedStatement ps = conn.prepareStatement(QUERY_EXECUTION_META_SQL)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String tenantId = rs.getString("tenant_id");
                        String statusStr = rs.getString("status");
                        int maxAttempt = Math.max(1, rs.getInt("attempt"));
                        long createdAt = rs.getLong("created_at");
                        long rawFinished = rs.getLong("finished_at");
                        Long finishedAt = rs.wasNull() ? null : rawFinished;
                        return new ExecutionMeta(
                                tenantId == null || tenantId.isBlank() ? TenantScope.DEFAULT_ID : tenantId,
                                JobExecutionStatus.valueOf(statusStr),
                                maxAttempt,
                                createdAt,
                                finishedAt
                        );
                    }
                }
            }
            // 兼容独立无执行记录测试场景：兜底从热表首行推导 tenantId 与日期（status 保持 null 供 tail 识别为 NOT_FOUND）
            try (PreparedStatement ps = conn.prepareStatement(QUERY_HOT_FALLBACK_META_SQL)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String tenantId = rs.getString("tenant_id");
                        long minLoggedAt = rs.getLong("min_logged_at");
                        if (!rs.wasNull()) {
                            return new ExecutionMeta(
                                    tenantId == null || tenantId.isBlank() ? TenantScope.DEFAULT_ID : tenantId,
                                    null,
                                    1,
                                    minLoggedAt,
                                    null
                            );
                        }
                    }
                }
            }
            return null;
        } catch (SQLException ex) {
            throw new AtengJobException("查询执行日志归档元数据失败: " + executionId, ex);
        } finally {
            ctx.connectionProvider().releaseConnection(conn);
        }
    }

    private List<AttemptProgress> queryAttemptProgress(HotStorageContext ctx, String executionId) {
        List<AttemptProgress> list = new ArrayList<>();
        Connection conn = null;
        try {
            conn = ctx.connectionProvider().getConnection();
            try (PreparedStatement ps = conn.prepareStatement(QUERY_EXECUTION_ATTEMPT_PROGRESS_SQL)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new AttemptProgress(
                                rs.getInt("attempt"),
                                rs.getLong("row_cnt"),
                                rs.getLong("min_seq"),
                                rs.getLong("max_seq"),
                                rs.getLong("sys_cnt")
                        ));
                    }
                }
            }
            return list;
        } catch (SQLException ex) {
            throw new AtengJobException("查询热表尝试进度失败: " + executionId, ex);
        } finally {
            ctx.connectionProvider().releaseConnection(conn);
        }
    }

    private boolean hasExistingTruncationNotice(HotStorageContext ctx, String executionId) {
        Connection conn = null;
        try {
            conn = ctx.connectionProvider().getConnection();
            try (PreparedStatement ps = conn.prepareStatement(COUNT_TRUNCATION_NOTICES_SQL)) {
                ps.setString(1, executionId);
                ps.setString(2, TRUNCATION_LIKE_PATTERN);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() && rs.getLong("trunc_cnt") > 0L;
                }
            }
        } catch (SQLException ex) {
            throw new AtengJobException("检查截断提示状态失败: " + executionId, ex);
        } finally {
            ctx.connectionProvider().releaseConnection(conn);
        }
    }

    private List<Integer> queryHotAttempts(HotStorageContext ctx, String executionId) {
        List<Integer> attempts = new ArrayList<>();
        Connection conn = null;
        try {
            conn = ctx.connectionProvider().getConnection();
            try (PreparedStatement ps = conn.prepareStatement(QUERY_HOT_ATTEMPTS_SQL)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        attempts.add(rs.getInt(1));
                    }
                }
            }
            return attempts;
        } catch (SQLException ex) {
            throw new AtengJobException("查询热表尝试序号失败: " + executionId, ex);
        } finally {
            ctx.connectionProvider().releaseConnection(conn);
        }
    }

    private HotRangeStats queryHotRangeStats(HotStorageContext ctx, String executionId, int attempt) {
        Connection conn = null;
        try {
            conn = ctx.connectionProvider().getConnection();
            try (PreparedStatement ps = conn.prepareStatement(COUNT_HOT_ATTEMPT_ROWS_SQL)) {
                ps.setString(1, executionId);
                ps.setInt(2, attempt);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return new HotRangeStats(rs.getLong("cnt"), rs.getLong("min_seq"), rs.getLong("max_seq"));
                    }
                }
            }
            return new HotRangeStats(0L, 0L, 0L);
        } catch (SQLException ex) {
            throw new AtengJobException("统计热表分段行数失败: " + executionId, ex);
        } finally {
            ctx.connectionProvider().releaseConnection(conn);
        }
    }

    private List<ExecutionLogEntry> loadAllHotAttemptLogs(HotStorageContext ctx, String executionId, int attempt) {
        return loadHotAttemptLogsUpToSeq(ctx, executionId, attempt, Long.MAX_VALUE);
    }

    private List<ExecutionLogEntry> loadHotAttemptLogsUpToSeq(HotStorageContext ctx,
                                                              String executionId,
                                                              int attempt,
                                                              long maxSeqInclusive) {
        List<ExecutionLogEntry> all = new ArrayList<>();
        long afterSeq = 0L;
        while (true) {
            List<ExecutionLogEntry> page = ctx.hotLogStore().query(executionId, attempt, afterSeq, HOT_EXPORT_PAGE_SIZE);
            if (page.isEmpty()) {
                break;
            }
            for (ExecutionLogEntry row : page) {
                if (row.seq() > maxSeqInclusive) {
                    return all;
                }
                all.add(row);
                afterSeq = row.seq();
            }
            if (page.size() < HOT_EXPORT_PAGE_SIZE) {
                break;
            }
        }
        return all;
    }

    private List<ExecutionLogEntry> queryHotAfterCursor(HotStorageContext ctx,
                                                        String executionId,
                                                        int afterAttempt,
                                                        long afterSeq,
                                                        int limit) {
        List<ExecutionLogEntry> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = ctx.connectionProvider().getConnection();
            try (PreparedStatement ps = conn.prepareStatement(ctx.queryHotAfterCursorSql())) {
                ps.setString(1, executionId);
                ps.setInt(2, afterAttempt);
                ps.setInt(3, afterAttempt);
                ps.setLong(4, afterSeq);
                ps.setInt(5, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(new ExecutionLogEntry(
                                rs.getString("execution_id"),
                                rs.getInt("attempt"),
                                rs.getLong("seq"),
                                rs.getString("tenant_id"),
                                LogLevel.valueOf(rs.getString("level")),
                                rs.getLong("logged_at"),
                                rs.getString("message")
                        ));
                    }
                }
            }
            return result;
        } catch (SQLException ex) {
            throw new AtengJobException("尾随查询热表日志失败: " + executionId, ex);
        } finally {
            ctx.connectionProvider().releaseConnection(conn);
        }
    }

    /**
     * 按本次实际已导出上传 S3 的精确主键 {@code (execution_id, attempt, seq)} 分批删除热表行，
     * 绝不误删归档期间并发到达的乱序行或超出导出集合的新行。
     */
    private int deleteHotLogsExactSeqs(HotStorageContext ctx,
                                       String executionId,
                                       int attempt,
                                       List<ExecutionLogEntry> exportedRows) {
        if (exportedRows.isEmpty()) {
            return 0;
        }
        Connection conn = null;
        try {
            conn = ctx.connectionProvider().getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int totalDeleted = 0;
                try (PreparedStatement ps = conn.prepareStatement(DELETE_HOT_LOG_EXACT_PK_SQL)) {
                    int batchCount = 0;
                    for (ExecutionLogEntry row : exportedRows) {
                        ps.setString(1, executionId);
                        ps.setInt(2, attempt);
                        ps.setLong(3, row.seq());
                        ps.addBatch();
                        if (++batchCount >= EXACT_DELETE_BATCH_SIZE) {
                            totalDeleted += sumBatchCounts(ps.executeBatch());
                            batchCount = 0;
                        }
                    }
                    if (batchCount > 0) {
                        totalDeleted += sumBatchCounts(ps.executeBatch());
                    }
                }
                conn.commit();
                return totalDeleted;
            } catch (SQLException ex) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                throw new AtengJobException("归档后清理 JDBC 热表日志失败: " + executionId, ex);
            } finally {
                try {
                    if (conn.getAutoCommit() != prevAutoCommit) {
                        conn.setAutoCommit(prevAutoCommit);
                    }
                } catch (SQLException ignored) {
                }
            }
        } catch (SQLException ex) {
            throw new AtengJobException("获取数据库连接失败", ex);
        } finally {
            ctx.connectionProvider().releaseConnection(conn);
        }
    }

    private static int sumBatchCounts(int[] counts) {
        int total = 0;
        for (int c : counts) {
            if (c > 0) {
                total += c;
            } else if (c == java.sql.Statement.SUCCESS_NO_INFO) {
                total += 1;
            }
        }
        return total;
    }

    private List<String> queryPendingTerminalExecutionIds(HotStorageContext ctx, long cutoffMs, int limit) {
        List<String> ids = new ArrayList<>();
        Connection conn = null;
        try {
            conn = ctx.connectionProvider().getConnection();
            try (PreparedStatement ps = conn.prepareStatement(ctx.selectPendingTerminalSql())) {
                ps.setLong(1, cutoffMs);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getString(1));
                    }
                }
            }
            return ids;
        } catch (SQLException ex) {
            throw new AtengJobException("扫描待兜底补归终态执行失败", ex);
        } finally {
            ctx.connectionProvider().releaseConnection(conn);
        }
    }

    private boolean existsRow(HotStorageContext ctx, String limitedSql, Long optionalFirstLongParam) {
        Connection conn = null;
        try {
            conn = ctx.connectionProvider().getConnection();
            try (PreparedStatement ps = conn.prepareStatement(limitedSql)) {
                int idx = 1;
                if (optionalFirstLongParam != null) {
                    ps.setLong(idx++, optionalFirstLongParam);
                }
                ps.setInt(idx, 1);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (SQLException ex) {
            throw new AtengJobException("探测未归档终态热表日志失败", ex);
        } finally {
            ctx.connectionProvider().releaseConnection(conn);
        }
    }

    // =========================================================================
    // 6. S3 流式冷对象读取辅助
    // =========================================================================

    /**
     * 返回 {@link Optional#empty()} 表示对象在 S3 上不存在（404）；
     * 返回 {@link Optional#of(Object)} 表示对象存在，内部列表为按游标过滤后的结果（可能为空列表）。
     */
    private Optional<List<ExecutionLogEntry>> readRangeFromS3Object(String objectKey,
                                                                    String executionId,
                                                                    int attempt,
                                                                    long afterSeq,
                                                                    int limit) {
        Optional<InputStream> streamOpt = s3Client.getObjectStream(objectKey);
        if (streamOpt.isEmpty()) {
            return Optional.empty();
        }
        try (InputStream raw = streamOpt.get()) {
            return Optional.of(S3LogJsonlCodec.queryFromGzipStream(raw, executionId, attempt, afterSeq, limit));
        } catch (IOException ex) {
            throw new AtengJobException("流式解压 S3 冷日志失败 [key=" + objectKey + "]", ex);
        }
    }

    private List<ExecutionLogEntry> readAllFromS3Object(String objectKey) {
        Optional<InputStream> streamOpt = s3Client.getObjectStream(objectKey);
        if (streamOpt.isEmpty()) {
            return List.of();
        }
        try (InputStream raw = streamOpt.get()) {
            return S3LogJsonlCodec.readAllFromGzipStream(raw);
        } catch (IOException ex) {
            throw new AtengJobException("流式解压 S3 冷日志失败 [key=" + objectKey + "]", ex);
        }
    }

    private List<String> listSegmentKeysQuietly(String segmentPrefix) {
        List<String> keys = s3Client.listObjectKeys(segmentPrefix);
        if (keys.size() > 1) {
            List<String> sorted = new ArrayList<>(keys);
            Collections.sort(sorted);
            return sorted;
        }
        return keys;
    }

    private static boolean segmentEndsAtOrBefore(String segmentKey, long afterSeq) {
        if (afterSeq <= 0L) {
            return false;
        }
        int partIdx = segmentKey.lastIndexOf(".part-");
        int extIdx = segmentKey.lastIndexOf(".jsonl.gz");
        if (partIdx < 0 || extIdx <= partIdx + 6) {
            return false;
        }
        String range = segmentKey.substring(partIdx + 6, extIdx);
        int dash = range.indexOf('-');
        if (dash <= 0 || dash >= range.length() - 1) {
            return false;
        }
        try {
            long endSeq = Long.parseLong(range.substring(dash + 1));
            return endSeq <= afterSeq;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static List<ExecutionLogEntry> mergeAndLimit(List<ExecutionLogEntry> first,
                                                         List<ExecutionLogEntry> second,
                                                         long afterSeq,
                                                         int limit) {
        TreeMap<Long, ExecutionLogEntry> merged = new TreeMap<>();
        for (ExecutionLogEntry entry : first) {
            if (entry.seq() > afterSeq) {
                merged.putIfAbsent(entry.seq(), entry);
            }
        }
        for (ExecutionLogEntry entry : second) {
            if (entry.seq() > afterSeq) {
                merged.putIfAbsent(entry.seq(), entry);
            }
        }
        return takeFirstLimit(merged, limit);
    }

    private static List<ExecutionLogEntry> takeFirstLimit(TreeMap<Long, ExecutionLogEntry> map, int limit) {
        if (map.isEmpty()) {
            return List.of();
        }
        List<ExecutionLogEntry> result = new ArrayList<>(Math.min(limit, map.size()));
        for (ExecutionLogEntry entry : map.values()) {
            result.add(entry);
            if (result.size() >= limit) {
                break;
            }
        }
        return List.copyOf(result);
    }

    private static boolean hasContiguousPrefix(TreeMap<Long, ExecutionLogEntry> map, long expectedStart, int count) {
        if (map.size() < count) {
            return false;
        }
        long expected = expectedStart;
        int matched = 0;
        for (Long seq : map.keySet()) {
            if (seq != expected) {
                return false;
            }
            if (++matched >= count) {
                return true;
            }
            expected++;
        }
        return false;
    }

    private static int stripeIndex(String executionId) {
        return Math.floorMod(executionId.hashCode(), ARCHIVE_LOCK_STRIPES);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        List<S3TailSubscription> snapshot = new ArrayList<>(activeTails);
        for (S3TailSubscription sub : snapshot) {
            sub.close();
        }
        activeTails.clear();
        archiveExecutor.shutdownNow();
        try {
            archiveExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        s3Client.close();
    }

    // =========================================================================
    // 7. 内部冷热无缝衔接尾随订阅器（热表实时 SSE + 跨 attempt/分段补洞 + 冷归档回落）
    // =========================================================================

    private final class S3TailSubscription implements AutoCloseable {

        private final String executionId;
        private final LogTailListener listener;
        private final AtomicBoolean subClosed = new AtomicBoolean(false);
        private final AtomicBoolean completedNotified = new AtomicBoolean(false);
        private final ReentrantLock waitLock = new ReentrantLock();
        private final Condition stopCondition = waitLock.newCondition();

        private int cursorAttempt;
        private long cursorSeq;
        private volatile Thread tailThread;

        private S3TailSubscription(String executionId, int initialAttempt, long initialSeq, LogTailListener listener) {
            this.executionId = executionId;
            this.cursorAttempt = initialAttempt;
            this.cursorSeq = initialSeq;
            this.listener = listener;
        }

        private void start() {
            if (subClosed.get()) {
                activeTails.remove(this);
                return;
            }
            Thread thread = new Thread(this::runLoop, "ateng-job-s3-tail-" + executionId);
            thread.setDaemon(true);
            this.tailThread = thread;
            thread.start();
        }

        private void runLoop() {
            long pollIntervalMs = config.tailPollInterval().toMillis();
            int consecutiveNotFound = 0;
            try {
                HotStorageContext ctx = requireHotContext();
                while (!subClosed.get()) {
                    ExecutionMeta meta = loadExecutionMeta(ctx, executionId);
                    boolean executionMissing = (meta == null || meta.status() == null);
                    boolean receivedHot = drainHotLogs(ctx, meta);
                    if (subClosed.get()) {
                        return;
                    }
                    if (!executionMissing && meta.isTerminal()) {
                        if (receivedHot) {
                            continue;
                        }
                        // 终态热表已排空（或已被异步归档清空）时，经冷热融合 query() 兜底排空全部 attempt
                        drainArchivedRemaining(meta);
                        if (!subClosed.get()) {
                            notifyCompleteOnce();
                        }
                        return;
                    }
                    if (executionMissing) {
                        if (receivedHot) {
                            consecutiveNotFound = 0;
                            continue;
                        }
                        consecutiveNotFound++;
                        if (consecutiveNotFound >= TAIL_NOT_FOUND_GRACE_POLLS) {
                            notifyCompleteOnce();
                            return;
                        }
                    } else {
                        consecutiveNotFound = 0;
                    }
                    awaitPollDelay(pollIntervalMs);
                }
            } catch (Throwable ex) {
                if (!subClosed.get()) {
                    log.warn("S3 执行日志尾随订阅异常退出: executionId={}", executionId, ex);
                    try {
                        listener.onError(ex);
                    } catch (Throwable callbackErr) {
                        log.warn("S3 日志尾随 onError 回调异常: executionId={}", executionId, callbackErr);
                    }
                }
            } finally {
                activeTails.remove(this);
            }
        }

        /**
         * 逐 {@code attempt} 切片排空热表并严密补齐跨 {@code attempt} 与同 {@code attempt} 内的 S3 冷归档/分段空洞。
         */
        private boolean drainHotLogs(HotStorageContext ctx, ExecutionMeta meta) {
            boolean receivedAny = false;
            int batchSize = config.tailBatchSize();
            while (!subClosed.get()) {
                List<ExecutionLogEntry> batch = queryHotAfterCursor(ctx, executionId, cursorAttempt, cursorSeq, batchSize);
                if (batch.isEmpty()) {
                    return receivedAny;
                }

                // 按 attempt 连续分组处理，保证跨 attempt 切换（含同批跃迁）时先从 S3 排净先前 attempt 及新 attempt 前缀空洞
                int idx = 0;
                while (idx < batch.size() && !subClosed.get()) {
                    int targetAttempt = batch.get(idx).attempt();
                    int endIdx = idx;
                    while (endIdx < batch.size() && batch.get(endIdx).attempt() == targetAttempt) {
                        endIdx++;
                    }
                    List<ExecutionLogEntry> attemptSlice = batch.subList(idx, endIdx);

                    // 1. 跨 attempt 跃迁：先从 S3/热表排空 [cursorAttempt .. targetAttempt - 1] 的全部剩余日志
                    if (meta != null && targetAttempt > cursorAttempt) {
                        for (int skipped = cursorAttempt; skipped < targetAttempt && !subClosed.get(); skipped++) {
                            long startAfter = (skipped == cursorAttempt) ? cursorSeq : 0L;
                            if (drainSingleAttemptViaQuery(skipped, startAfter, Long.MAX_VALUE)) {
                                receivedAny = true;
                            }
                        }
                        cursorAttempt = targetAttempt;
                        cursorSeq = 0L;
                    }

                    // 2. 当前 attempt 内前缀空洞检测（运行期分段归档清走前置 seq）：先经 S3 补洞再交付热行
                    long firstHotSeq = attemptSlice.get(0).seq();
                    if (meta != null && targetAttempt == cursorAttempt && firstHotSeq > cursorSeq + 1L) {
                        if (drainSingleAttemptViaQuery(targetAttempt, cursorSeq, firstHotSeq - 1L)) {
                            receivedAny = true;
                        }
                        if (subClosed.get()) {
                            return receivedAny;
                        }
                    }

                    // 3. 过滤已交付条目后串行交付当前 attempt 热表切片
                    List<ExecutionLogEntry> toEmit = new ArrayList<>(attemptSlice.size());
                    for (ExecutionLogEntry entry : attemptSlice) {
                        if (entry.attempt() > cursorAttempt
                                || (entry.attempt() == cursorAttempt && entry.seq() > cursorSeq)) {
                            toEmit.add(entry);
                        }
                    }
                    if (!toEmit.isEmpty()) {
                        receivedAny = true;
                        ExecutionLogEntry last = toEmit.get(toEmit.size() - 1);
                        cursorAttempt = last.attempt();
                        cursorSeq = last.seq();
                        listener.onLogs(List.copyOf(toEmit));
                    }
                    idx = endIdx;
                }

                if (batch.size() < batchSize) {
                    return receivedAny;
                }
            }
            return receivedAny;
        }

        private void drainArchivedRemaining(ExecutionMeta meta) {
            int maxAttempt = Math.max(cursorAttempt, meta.maxAttempt());
            for (int attempt = cursorAttempt; attempt <= maxAttempt && !subClosed.get(); attempt++) {
                long afterSeq = (attempt == cursorAttempt) ? cursorSeq : 0L;
                drainSingleAttemptViaQuery(attempt, afterSeq, Long.MAX_VALUE);
            }
        }

        private boolean drainSingleAttemptViaQuery(int attempt, long initialAfterSeq, long maxSeqInclusive) {
            boolean emittedAny = false;
            long afterSeq = initialAfterSeq;
            int batchSize = config.tailBatchSize();
            while (!subClosed.get() && afterSeq < maxSeqInclusive) {
                List<ExecutionLogEntry> page = query(executionId, attempt, afterSeq, batchSize);
                if (page.isEmpty()) {
                    break;
                }
                List<ExecutionLogEntry> slice = new ArrayList<>(page.size());
                for (ExecutionLogEntry entry : page) {
                    if (entry.seq() > maxSeqInclusive) {
                        break;
                    }
                    if (entry.attempt() > cursorAttempt
                            || (entry.attempt() == cursorAttempt && entry.seq() > cursorSeq)) {
                        slice.add(entry);
                    }
                }
                if (!slice.isEmpty()) {
                    emittedAny = true;
                    ExecutionLogEntry last = slice.get(slice.size() - 1);
                    cursorAttempt = last.attempt();
                    cursorSeq = last.seq();
                    afterSeq = last.seq();
                    listener.onLogs(List.copyOf(slice));
                } else {
                    long pageLastSeq = page.get(page.size() - 1).seq();
                    if (pageLastSeq <= afterSeq || pageLastSeq >= maxSeqInclusive) {
                        break;
                    }
                    afterSeq = pageLastSeq;
                }
                if (page.size() < batchSize) {
                    break;
                }
            }
            return emittedAny;
        }

        private void notifyCompleteOnce() {
            if (completedNotified.compareAndSet(false, true)) {
                listener.onComplete();
            }
        }

        private void awaitPollDelay(long timeoutMs) {
            if (timeoutMs <= 0L) {
                return;
            }
            long deadlineNano = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            waitLock.lock();
            try {
                while (!subClosed.get()) {
                    long remainingNano = deadlineNano - System.nanoTime();
                    if (remainingNano <= 0L) {
                        return;
                    }
                    stopCondition.awaitNanos(remainingNano);
                }
            } catch (InterruptedException ex) {
                if (subClosed.get()) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                waitLock.unlock();
            }
        }

        @Override
        public void close() {
            if (!subClosed.compareAndSet(false, true)) {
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
                    thread.join(1_000L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            activeTails.remove(this);
        }
    }

    /**
     * 懒委托集群 {@link Clock}：缓存首次解析到的非空 {@link Clock} 实例，避免高频重复查询容器。
     */
    private static final class LazyDelegateClock extends Clock {
        private final Supplier<Clock> delegateSupplier;
        private volatile Clock cached;

        private LazyDelegateClock(Supplier<Clock> delegateSupplier) {
            this.delegateSupplier = delegateSupplier;
        }

        private Clock resolve() {
            Clock local = this.cached;
            if (local != null) {
                return local;
            }
            Clock found = delegateSupplier.get();
            if (found != null) {
                this.cached = found;
                return found;
            }
            return Clock.systemUTC();
        }

        @Override
        public ZoneId getZone() {
            return resolve().getZone();
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return resolve().withZone(zone == null ? ZoneOffset.UTC : zone);
        }

        @Override
        public Instant instant() {
            return resolve().instant();
        }
    }
}
