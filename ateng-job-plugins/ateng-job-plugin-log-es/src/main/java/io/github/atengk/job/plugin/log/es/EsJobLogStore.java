package io.github.atengk.job.plugin.log.es;

import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.LogSearchHit;
import io.github.atengk.job.core.model.LogSearchQuery;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.core.spi.SearchableJobLogStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 接缝三官方 Elasticsearch 8.x/9.x 与 OpenSearch 2.x/3.x 纯 JDK 17 零 SDK {@link SearchableJobLogStore} 实现。
 *
 * <p>核心工程架构与不变量：</p>
 * <ol>
 *   <li><strong>零数据库双写 + 有界异步 {@code _bulk} 批刷</strong>：{@link #appendBatch(List)} 仅执行 50,000 行裁剪
 *       去重校验并入队有界内存缓冲，由独立后台刷写线程按批大小或刷盘周期经 {@code POST /_bulk}（NDJSON + 可选 GZIP）
 *       异步提交；队列满时非阻塞背压丢弃并上报降级指标，绝不拖垮任务执行线程；</li>
 *   <li><strong>部分条目级重试 + 终态排空防丢尾行</strong>：遇网络抖动、429 或 5xx 仅针对失败条目执行有限次指数退避重试，
 *       配合 {@link #asTerminationEventSink()} 与 {@link #flush(Duration)} 在任务终态及停机阶段快速排空缓冲；</li>
 *   <li><strong>{@code search_after} 精准游标分页与原生短轮询 {@code tail}</strong>：{@link #query(String, int, long, int)}
 *       与 {@link #tail(String, int, long, LogTailListener)} 均按 {@code (attempt ASC, seq ASC)} 游标推进，
 *       探测执行终态后完成本地待刷缓冲与索引可见性多轮排空，并回调唯一一次 {@code onComplete()}；</li>
 *   <li><strong>安全隔离的跨执行全文检索</strong>：{@link #search(LogSearchQuery)} 严格执行 {@code tenantId} 与
 *       {@code allowedWorkerGroups} 白名单过滤及分页窗口护栏，杜绝跨租户/跨工作组越权泄露；</li>
 *   <li><strong>虚拟线程一等兼容</strong>：全链路零 {@code synchronized}，全部锁与等待均使用 {@link ReentrantLock}
 *       与 {@link Condition}。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-31
 */
public final class EsJobLogStore implements SearchableJobLogStore, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(EsJobLogStore.class);

    // =========================================================================
    // 常量与内部结构
    // =========================================================================

    private static final int EXECUTION_LOCK_STRIPES = 64;
    private static final int MAX_TRACKED_EXECUTIONS = 50_000;
    private static final int MAX_CACHED_METADATA = 20_000;
    private static final int MAX_ABOVE_WATER_SIZE = 4_096;
    private static final int HARD_MAX_QUERY_PAGES = 1_024;
    private static final int TAIL_NOT_FOUND_GRACE_POLLS = 3;
    private static final int MAX_TAIL_CONSECUTIVE_ERRORS = 5;
    private static final int MAX_TERMINAL_DRAIN_ROUNDS = 5;
    private static final long TEMPLATE_RETRY_INTERVAL_MS = 30_000L;
    private static final long ERROR_LOG_INTERVAL_MS = 30_000L;
    private static final long MAX_SYNC_QUERY_FLUSH_WAIT_MS = 2_000L;
    private static final int MAX_DOC_ID_BYTES = 256;

    private static final Set<ExecutionEventType> TERMINAL_EVENT_TYPES = Set.of(
            ExecutionEventType.EXECUTION_SUCCEEDED,
            ExecutionEventType.EXECUTION_FAILED,
            ExecutionEventType.EXECUTION_CANCELLED,
            ExecutionEventType.EXECUTION_DISCARDED
    );

    private enum ExecutionPresence {
        ACTIVE,
        TERMINAL,
        NOT_FOUND,
        UNTRACKED
    }

    private record CachedMetadata(String tenantId, String definitionKey, String workerGroup, boolean terminal) {
    }

    private record QueuedBulkItem(long generation, EsJsonCodec.BulkDocument document) {
    }

    // =========================================================================
    // 核心字段
    // =========================================================================

    private final EsLogStoreConfig config;
    private final EsExecutionMetadataProvider metadataProvider;
    private final boolean metadataProbeEnabled;
    private final EsLogStoreMetrics metrics;
    private final Clock clock;
    private final EsHttpClient httpClient;

    private final ReentrantLock[] executionLocks;
    private final ReentrantLock stateMapLock = new ReentrantLock();
    private final LinkedHashMap<String, ExecutionAppendState> appendStates;
    private final ReentrantLock metadataCacheLock = new ReentrantLock();
    private final LinkedHashMap<String, CachedMetadata> metadataCache;

    private final ReentrantLock queueLock = new ReentrantLock();
    private final Condition queueWakeup = queueLock.newCondition();
    private final Condition flushProgress = queueLock.newCondition();
    private final ArrayDeque<QueuedBulkItem> pendingQueue;
    private final LinkedHashMap<String, Long> latestGenByExecution;
    private long nextGeneration = 0L;
    private long flushedGeneration = 0L;
    private boolean urgentFlushRequested = false;

    private final AtomicBoolean templateInitialized = new AtomicBoolean(false);
    private final AtomicLong lastTemplateAttemptMs = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastErrorLogMs = new AtomicLong(Long.MIN_VALUE);

    private final AtomicLong enqueuedDocs = new AtomicLong(0L);
    private final AtomicLong flushedDocs = new AtomicLong(0L);
    private final AtomicLong bulkRequests = new AtomicLong(0L);
    private final AtomicLong retryCount = new AtomicLong(0L);
    private final AtomicLong failedDocs = new AtomicLong(0L);
    private final AtomicLong droppedDocs = new AtomicLong(0L);
    private final AtomicLong truncatedExecutions = new AtomicLong(0L);

    private final Set<EsTailSubscription> activeTails = ConcurrentHashMap.newKeySet();
    private final AtomicInteger tailThreadSeq = new AtomicInteger(1);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean forceAborted = new AtomicBoolean(false);
    private final Thread flushThread;

    // =========================================================================
    // 构造器与统计访问器
    // =========================================================================

    public EsJobLogStore(EsLogStoreConfig config) {
        this(config, null, EsLogStoreMetrics.noop(), Clock.systemUTC());
    }

    public EsJobLogStore(EsLogStoreConfig config, EsExecutionMetadataProvider metadataProvider) {
        this(config, metadataProvider, EsLogStoreMetrics.noop(), Clock.systemUTC());
    }

    public EsJobLogStore(EsLogStoreConfig config,
                         EsExecutionMetadataProvider metadataProvider,
                         EsLogStoreMetrics metrics,
                         Clock clock) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.metadataProbeEnabled = metadataProvider != null;
        this.metadataProvider = metadataProvider != null ? metadataProvider : EsExecutionMetadataProvider.none();
        this.metrics = metrics != null ? metrics : EsLogStoreMetrics.noop();
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.httpClient = new EsHttpClient(config);

        this.executionLocks = new ReentrantLock[EXECUTION_LOCK_STRIPES];
        for (int i = 0; i < EXECUTION_LOCK_STRIPES; i++) {
            this.executionLocks[i] = new ReentrantLock();
        }
        this.appendStates = createBoundedLruMap(MAX_TRACKED_EXECUTIONS);
        this.metadataCache = createBoundedLruMap(MAX_CACHED_METADATA);
        this.pendingQueue = new ArrayDeque<>(Math.min(config.queueCapacity(), 1024));
        this.latestGenByExecution = createBoundedLruMap(MAX_CACHED_METADATA);

        this.metrics.bindQueueSizeGauge(this::pendingQueueSize);
        this.flushThread = startBackgroundThread("ateng-job-es-bulk-flusher", this::runFlushLoop);
    }

    public EsLogStoreConfig config() {
        return config;
    }

    public int activeTailCount() {
        return activeTails.size();
    }

    public int pendingQueueSize() {
        queueLock.lock();
        try {
            return pendingQueue.size();
        } finally {
            queueLock.unlock();
        }
    }

    /**
     * 获取线程安全只读运行指标快照（含入队、落盘、重试、失败、背压丢弃、截断与当前排队水位）。
     */
    public EsLogStoreMetrics.StatsSnapshot stats() {
        return new EsLogStoreMetrics.StatsSnapshot(
                enqueuedDocs.get(),
                flushedDocs.get(),
                bulkRequests.get(),
                retryCount.get(),
                failedDocs.get(),
                droppedDocs.get(),
                truncatedExecutions.get(),
                pendingQueueSize()
        );
    }

    /**
     * 返回用于接收核心引擎终态事件的轻量化 {@link ExecutionEventSink}。
     *
     * <p>收到任一执行终态事件时立即异步唤醒 {@code _bulk} 刷写线程排空尾行日志，
     * 绝不阻塞核心事件派发线程。</p>
     */
    public ExecutionEventSink asTerminationEventSink() {
        return this::onExecutionEvent;
    }

    private void onExecutionEvent(ExecutionEvent event) {
        if (event == null || closed.get() || !TERMINAL_EVENT_TYPES.contains(event.type())) {
            return;
        }
        String executionId = event.executionId();
        if (executionId != null && !executionId.isBlank()) {
            cacheMetadataFromEvent(event);
        }
        requestUrgentFlush();
    }

    /**
     * 主动唤醒刷写线程并同步等待当前已入队的全部日志完成 {@code _bulk} 落盘。
     *
     * @param timeout 最长等待时长
     * @return 超时前全部刷写完成返回 {@code true}，否则返回 {@code false}
     */
    public boolean flush(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout 不能为空");
        long targetGen;
        queueLock.lock();
        try {
            targetGen = nextGeneration;
            if (flushedGeneration >= targetGen) {
                return true;
            }
            urgentFlushRequested = true;
            queueWakeup.signalAll();
            return awaitFlushedGenerationLocked(targetGen, timeout.toNanos());
        } finally {
            queueLock.unlock();
        }
    }

    // =========================================================================
    // 1. appendBatch：50,000 行软上限裁剪 + 有界非阻塞入队
    // =========================================================================

    @Override
    public void appendBatch(List<ExecutionLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        if (closed.get()) {
            recordDropped(entries.size());
            return;
        }

        Map<String, List<ExecutionLogEntry>> grouped = new LinkedHashMap<>();
        for (ExecutionLogEntry entry : entries) {
            if (entry == null || entry.executionId() == null || entry.executionId().isBlank()) {
                continue;
            }
            grouped.computeIfAbsent(entry.executionId(), ignored -> new ArrayList<>()).add(entry);
        }
        if (grouped.isEmpty()) {
            return;
        }

        // 在条带锁外解析执行元数据（tenantId/definitionKey/workerGroup），避免外部存储查询延长持锁时间
        Map<String, CachedMetadata> resolvedMeta = new HashMap<>(grouped.size());
        for (String executionId : grouped.keySet()) {
            resolvedMeta.put(executionId, resolveRouteMetadata(executionId));
        }

        // 按固定升序条带号加锁防 AB-BA 死锁，保证同一执行日志去重与 50,000 行截断精准唯一
        List<Integer> lockStripes = grouped.keySet().stream()
                .map(EsJobLogStore::stripeIndex)
                .distinct()
                .sorted()
                .toList();
        for (int stripe : lockStripes) {
            executionLocks[stripe].lock();
        }
        try {
            List<PreparedAppendItem> prepared = new ArrayList<>(entries.size());
            for (Map.Entry<String, List<ExecutionLogEntry>> group : grouped.entrySet()) {
                String executionId = group.getKey();
                ExecutionAppendState current = getOrCreateAppendState(executionId);
                ExecutionAppendState staged = current.copy();
                CachedMetadata meta = resolvedMeta.get(executionId);
                prepareForExecution(executionId, meta, group.getValue(), staged, prepared);
            }
            if (prepared.isEmpty()) {
                return;
            }

            enqueuePreparedItems(prepared);
        } finally {
            for (int i = lockStripes.size() - 1; i >= 0; i--) {
                executionLocks[lockStripes.get(i)].unlock();
            }
        }
    }

    private void prepareForExecution(String executionId,
                                     CachedMetadata meta,
                                     List<ExecutionLogEntry> incoming,
                                     ExecutionAppendState state,
                                     List<PreparedAppendItem> preparedOut) {
        if (state.truncated) {
            return;
        }
        int maxLines = config.maxLinesPerExecution();
        String definitionKey = meta != null ? meta.definitionKey() : null;
        String workerGroup = (meta != null && meta.workerGroup() != null && !meta.workerGroup().isBlank())
                ? meta.workerGroup()
                : config.defaultWorkerGroup();

        for (ExecutionLogEntry entry : incoming) {
            if (JobLogStore.isTruncationNotice(entry)) {
                long safeSeq = state.allocateSafeNoticeSeq(entry.attempt(), entry.seq());
                ExecutionLogEntry notice = new ExecutionLogEntry(
                        executionId,
                        entry.attempt(),
                        safeSeq,
                        entry.tenantId(),
                        LogLevel.SYSTEM,
                        entry.loggedAt(),
                        entry.message()
                );
                state.recordAccepted(notice.attempt(), notice.seq());
                state.truncated = true;
                preparedOut.add(new PreparedAppendItem(
                        buildBulkDocument(notice, definitionKey, workerGroup), true, false));
                return;
            }

            if (state.isDuplicate(entry.attempt(), entry.seq())) {
                continue;
            }

            if (state.businessLines < maxLines) {
                state.recordAccepted(entry.attempt(), entry.seq());
                state.businessLines++;
                preparedOut.add(new PreparedAppendItem(
                        buildBulkDocument(entry, definitionKey, workerGroup), false, true));
            } else {
                long safeSeq = state.allocateSafeNoticeSeq(entry.attempt(), 0L);
                ExecutionLogEntry notice = new ExecutionLogEntry(
                        executionId,
                        entry.attempt(),
                        safeSeq,
                        entry.tenantId(),
                        LogLevel.SYSTEM,
                        entry.loggedAt(),
                        JobLogStore.formatTruncationNotice(maxLines)
                );
                state.recordAccepted(notice.attempt(), notice.seq());
                state.truncated = true;
                preparedOut.add(new PreparedAppendItem(
                        buildBulkDocument(notice, definitionKey, workerGroup), true, false));
                return;
            }
        }
    }

    private void enqueuePreparedItems(List<PreparedAppendItem> prepared) {
        int acceptedCount = 0;
        int droppedCount = 0;
        int truncatedCount = 0;
        List<PreparedAppendItem> committedItems = new ArrayList<>(prepared.size());
        Set<String> droppedExecutions = null;

        queueLock.lock();
        try {
            if (closed.get()) {
                droppedCount = prepared.size();
            } else {
                int capacity = config.queueCapacity();
                int effectiveBatchSize = Math.min(config.bulkBatchSize(), capacity);
                boolean wasEmpty = pendingQueue.isEmpty();
                for (PreparedAppendItem item : prepared) {
                    String execId = item.document().entry().executionId();
                    // 同批前置业务行已因队满丢弃时，不放行同执行由存储层派生的截断提示，避免未达软上限却误标 truncated
                    if (item.truncationNotice()
                            && droppedExecutions != null
                            && droppedExecutions.contains(execId)) {
                        droppedCount++;
                        continue;
                    }
                    if (pendingQueue.size() < capacity) {
                        long gen = ++nextGeneration;
                        pendingQueue.addLast(new QueuedBulkItem(gen, item.document()));
                        latestGenByExecution.put(execId, gen);
                        committedItems.add(item);
                        acceptedCount++;
                        if (item.truncationNotice()) {
                            truncatedCount++;
                        }
                    } else {
                        droppedCount++;
                        if (item.businessLine()) {
                            if (droppedExecutions == null) {
                                droppedExecutions = new HashSet<>(4);
                            }
                            droppedExecutions.add(execId);
                        }
                    }
                }
                if (wasEmpty
                        || pendingQueue.size() >= effectiveBatchSize
                        || truncatedCount > 0
                        || droppedCount > 0) {
                    queueWakeup.signal();
                }
            }
        } finally {
            queueLock.unlock();
        }

        // 仅对实际成功入队的日志提交本地水位与去重状态，队列满被丢弃的条目不误污染软上限计数
        if (!committedItems.isEmpty()) {
            commitAcceptedItemsToState(committedItems);
            enqueuedDocs.addAndGet(acceptedCount);
            metrics.onEnqueued(acceptedCount);
        }
        if (truncatedCount > 0) {
            truncatedExecutions.addAndGet(truncatedCount);
            for (int i = 0; i < truncatedCount; i++) {
                metrics.onTruncated();
            }
        }
        if (droppedCount > 0) {
            recordDropped(droppedCount);
            logThrottledError("ES/OpenSearch 异步日志队列已满（capacity=" + config.queueCapacity()
                    + "），本次背压降级丢弃 " + droppedCount + " 条日志", null);
        }
    }

    private void commitAcceptedItemsToState(List<PreparedAppendItem> items) {
        stateMapLock.lock();
        try {
            for (PreparedAppendItem item : items) {
                ExecutionLogEntry entry = item.document().entry();
                ExecutionAppendState state = appendStates.computeIfAbsent(
                        entry.executionId(), ignored -> new ExecutionAppendState());
                state.recordAccepted(entry.attempt(), entry.seq());
                if (item.businessLine()) {
                    state.businessLines++;
                }
                if (item.truncationNotice()) {
                    state.truncated = true;
                }
            }
        } finally {
            stateMapLock.unlock();
        }
    }

    private EsJsonCodec.BulkDocument buildBulkDocument(ExecutionLogEntry entry,
                                                       String definitionKey,
                                                       String workerGroup) {
        String indexName = config.resolveWriteIndex(entry.loggedAt());
        String docId = buildIdempotentDocId(entry.executionId(), entry.attempt(), entry.seq());
        return new EsJsonCodec.BulkDocument(indexName, docId, entry, definitionKey, workerGroup);
    }

    static String buildIdempotentDocId(String executionId, int attempt, long seq) {
        String raw = executionId + ":" + attempt + ":" + seq;
        byte[] utf8 = raw.getBytes(StandardCharsets.UTF_8);
        if (utf8.length <= MAX_DOC_ID_BYTES) {
            return raw;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(utf8);
            return HexFormat.of().formatHex(digest) + ":" + attempt + ":" + seq;
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 缺失 SHA-256 算法", ex);
        }
    }

    // =========================================================================
    // 2. 后台 _bulk 批刷线程（退避重试、部分失败剔除与优雅排空）
    // =========================================================================

    private void runFlushLoop() {
        long intervalNanos = config.bulkFlushInterval().toNanos();
        int effectiveBatchSize = Math.min(config.bulkBatchSize(), config.queueCapacity());
        while (true) {
            List<QueuedBulkItem> batch;
            boolean urgent;
            int abortedDocs = 0;

            queueLock.lock();
            try {
                while (pendingQueue.isEmpty() && !closed.get()) {
                    try {
                        queueWakeup.await();
                    } catch (InterruptedException ex) {
                        // 非停机阶段忽略意外中断并保持清除态，杜绝 Condition.await 立即重抛形成 100% CPU 自旋
                        if (closed.get()) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                if (pendingQueue.isEmpty() && closed.get()) {
                    return;
                }
                if (isShutdownAborted()) {
                    abortedDocs = drainRemainingQueueAsAbortedLocked();
                    batch = List.of();
                    urgent = false;
                } else {
                    // 未满批、未收到紧急刷盘且未停机时，等待最多一个 bulkFlushInterval 聚合微批
                    if (pendingQueue.size() < effectiveBatchSize && !urgentFlushRequested && !closed.get()) {
                        long remainingNanos = intervalNanos;
                        while (remainingNanos > 0L
                                && pendingQueue.size() < effectiveBatchSize
                                && !urgentFlushRequested
                                && !closed.get()) {
                            try {
                                remainingNanos = queueWakeup.awaitNanos(remainingNanos);
                            } catch (InterruptedException ex) {
                                if (closed.get()) {
                                    Thread.currentThread().interrupt();
                                }
                                break;
                            }
                        }
                    }

                    if (isShutdownAborted()) {
                        abortedDocs = drainRemainingQueueAsAbortedLocked();
                        batch = List.of();
                        urgent = false;
                    } else {
                        int takeCount = Math.min(effectiveBatchSize, pendingQueue.size());
                        if (takeCount == 0) {
                            urgentFlushRequested = false;
                            continue;
                        }
                        batch = new ArrayList<>(takeCount);
                        for (int i = 0; i < takeCount; i++) {
                            batch.add(pendingQueue.pollFirst());
                        }
                        urgent = urgentFlushRequested || closed.get();
                        if (pendingQueue.isEmpty()) {
                            urgentFlushRequested = false;
                        }
                    }
                }
            } finally {
                queueLock.unlock();
            }

            if (abortedDocs > 0) {
                failedDocs.addAndGet(abortedDocs);
                metrics.onBulkFailure(abortedDocs);
                return;
            }
            if (batch.isEmpty()) {
                return;
            }

            long batchMaxGen = batch.get(batch.size() - 1).generation();
            try {
                flushBatchWithRetry(batch, urgent);
            } catch (RuntimeException ex) {
                // 绝不因意外运行时异常导致后台刷写线程死亡
                int lost = batch.size();
                failedDocs.addAndGet(lost);
                metrics.onBulkFailure(lost);
                logThrottledError("ES/OpenSearch 后台批刷发生未预期异常，本次降级放弃 " + lost + " 条日志", ex);
            } finally {
                markFlushedGeneration(batchMaxGen);
            }

            if (isShutdownAborted()) {
                int remainingAborted;
                queueLock.lock();
                try {
                    remainingAborted = drainRemainingQueueAsAbortedLocked();
                } finally {
                    queueLock.unlock();
                }
                if (remainingAborted > 0) {
                    failedDocs.addAndGet(remainingAborted);
                    metrics.onBulkFailure(remainingAborted);
                }
                return;
            }
        }
    }

    private boolean isShutdownAborted() {
        return forceAborted.get() || (closed.get() && Thread.currentThread().isInterrupted());
    }

    private int drainRemainingQueueAsAbortedLocked() {
        int aborted = pendingQueue.size();
        pendingQueue.clear();
        urgentFlushRequested = false;
        if (nextGeneration > flushedGeneration) {
            flushedGeneration = nextGeneration;
        }
        flushProgress.signalAll();
        return aborted;
    }

    private void flushBatchWithRetry(List<QueuedBulkItem> batch, boolean urgent) {
        ensureTemplateInitializedIfNeeded();

        List<EsJsonCodec.BulkDocument> remaining = new ArrayList<>(batch.size());
        for (QueuedBulkItem item : batch) {
            remaining.add(item.document());
        }

        boolean refreshWaitFor = config.refreshOnFlush() || urgent;
        int maxAttempts = config.maxBulkRetries() + 1;
        long backoffMs = Math.max(1L, config.retryInitialBackoff().toMillis());

        for (int attempt = 1; attempt <= maxAttempts && !remaining.isEmpty(); attempt++) {
            String ndjson = EsJsonCodec.encodeBulkNdjson(remaining);
            long startNs = System.nanoTime();
            try {
                bulkRequests.incrementAndGet();
                EsHttpClient.HttpCallResult callResult = httpClient.postBulk(ndjson, refreshWaitFor);
                long latencyNs = System.nanoTime() - startNs;

                if (callResult.is2xx()) {
                    EsJsonCodec.BulkResponseResult parsed = EsJsonCodec.parseBulkResponse(
                            callResult.body(), remaining.size());
                    if (!parsed.hasErrors()) {
                        flushedDocs.addAndGet(remaining.size());
                        metrics.onBulkSuccess(remaining.size(), latencyNs);
                        return;
                    }

                    int permanentCount = parsed.permanentFailedIndices().size();
                    int retryableCount = parsed.retryableIndices().size();
                    int succeededCount = Math.max(0, remaining.size() - permanentCount - retryableCount);
                    if (succeededCount > 0) {
                        flushedDocs.addAndGet(succeededCount);
                        metrics.onBulkSuccess(succeededCount, latencyNs);
                    }
                    if (permanentCount > 0) {
                        failedDocs.addAndGet(permanentCount);
                        metrics.onBulkFailure(permanentCount);
                        logThrottledError("ES/OpenSearch _bulk 存在 " + permanentCount
                                + " 条不可重试写入失败 [" + parsed.errorPreview() + "]", null);
                    }
                    if (retryableCount == 0) {
                        return;
                    }

                    List<EsJsonCodec.BulkDocument> nextRemaining = new ArrayList<>(retryableCount);
                    for (int idx : parsed.retryableIndices()) {
                        if (idx >= 0 && idx < remaining.size()) {
                            nextRemaining.add(remaining.get(idx));
                        }
                    }
                    remaining = nextRemaining;
                    if (attempt >= maxAttempts) {
                        failedDocs.addAndGet(remaining.size());
                        metrics.onBulkFailure(remaining.size());
                        logThrottledError("ES/OpenSearch _bulk 部分条目重试 " + attempt
                                + " 次后仍失败，降级放弃 " + remaining.size() + " 条 [" + parsed.errorPreview() + "]", null);
                        return;
                    }
                    retryCount.incrementAndGet();
                    metrics.onBulkRetry();
                } else {
                    if (!callResult.isRetryableStatus() || attempt >= maxAttempts) {
                        failedDocs.addAndGet(remaining.size());
                        metrics.onBulkFailure(remaining.size());
                        logThrottledError("ES/OpenSearch _bulk 写入失败 [endpoint=" + callResult.sanitizedEndpoint()
                                + ", status=" + callResult.statusCode() + ", docs=" + remaining.size()
                                + "]: " + callResult.body(), null);
                        return;
                    }
                    retryCount.incrementAndGet();
                    metrics.onBulkRetry();
                    log.warn("ES/OpenSearch _bulk 遭遇可重试响应 [endpoint={}, status={}, attempt={}/{}]，{}ms 后重试",
                            callResult.sanitizedEndpoint(), callResult.statusCode(), attempt, maxAttempts, backoffMs);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                failedDocs.addAndGet(remaining.size());
                metrics.onBulkFailure(remaining.size());
                return;
            } catch (IOException ex) {
                if (isShutdownAborted() || attempt >= maxAttempts) {
                    failedDocs.addAndGet(remaining.size());
                    metrics.onBulkFailure(remaining.size());
                    if (!isShutdownAborted()) {
                        logThrottledError("ES/OpenSearch _bulk 网络异常重试耗尽 [endpoints="
                                + config.sanitizedEndpointsSummary() + ", docs=" + remaining.size() + "]", ex);
                    }
                    return;
                }
                retryCount.incrementAndGet();
                metrics.onBulkRetry();
                log.warn("ES/OpenSearch _bulk 网络抖动 [endpoints={}, attempt={}/{}]，{}ms 后重试: {}",
                        config.sanitizedEndpointsSummary(), attempt, maxAttempts, backoffMs, ex.getMessage());
            }

            if (isShutdownAborted() || !sleepBackoff(backoffMs)) {
                failedDocs.addAndGet(remaining.size());
                metrics.onBulkFailure(remaining.size());
                return;
            }
            backoffMs = Math.min(backoffMs * 2L, 5_000L);
        }
    }

    private void ensureTemplateInitializedIfNeeded() {
        if (!config.autoCreateTemplate() || templateInitialized.get()) {
            return;
        }
        long now = clock.millis();
        long lastAttempt = lastTemplateAttemptMs.get();
        if (lastAttempt != Long.MIN_VALUE && now - lastAttempt < TEMPLATE_RETRY_INTERVAL_MS) {
            return;
        }
        if (!lastTemplateAttemptMs.compareAndSet(lastAttempt, now)) {
            return;
        }
        String templateJson = EsJsonCodec.buildIndexTemplateJson(config);
        if (httpClient.putIndexTemplate(config.templateName(), templateJson)) {
            templateInitialized.set(true);
        }
    }

    private void requestUrgentFlush() {
        queueLock.lock();
        try {
            urgentFlushRequested = true;
            queueWakeup.signalAll();
        } finally {
            queueLock.unlock();
        }
    }

    private void flushExecutionPendingQuietly(String executionId) {
        long targetGen;
        queueLock.lock();
        try {
            Long recorded = latestGenByExecution.get(executionId);
            if (recorded == null || flushedGeneration >= recorded) {
                return;
            }
            targetGen = recorded;
            urgentFlushRequested = true;
            queueWakeup.signalAll();
            long waitNanos = TimeUnit.MILLISECONDS.toNanos(
                    Math.min(MAX_SYNC_QUERY_FLUSH_WAIT_MS, config.requestTimeout().toMillis()));
            awaitFlushedGenerationLocked(targetGen, waitNanos);
        } finally {
            queueLock.unlock();
        }
    }

    private void flushAllPendingQuietly() {
        queueLock.lock();
        try {
            long targetGen = nextGeneration;
            if (flushedGeneration >= targetGen) {
                return;
            }
            urgentFlushRequested = true;
            queueWakeup.signalAll();
            long waitNanos = TimeUnit.MILLISECONDS.toNanos(
                    Math.min(MAX_SYNC_QUERY_FLUSH_WAIT_MS, config.requestTimeout().toMillis()));
            awaitFlushedGenerationLocked(targetGen, waitNanos);
        } finally {
            queueLock.unlock();
        }
    }

    private void markFlushedGeneration(long generation) {
        queueLock.lock();
        try {
            if (generation > flushedGeneration) {
                flushedGeneration = generation;
            }
            flushProgress.signalAll();
        } finally {
            queueLock.unlock();
        }
    }

    private boolean awaitFlushedGenerationLocked(long targetGen, long timeoutNanos) {
        long remaining = timeoutNanos;
        while (flushedGeneration < targetGen && remaining > 0L) {
            try {
                remaining = flushProgress.awaitNanos(remaining);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return flushedGeneration >= targetGen;
            }
        }
        return flushedGeneration >= targetGen;
    }

    // =========================================================================
    // 3. query：基于 _search + search_after 的 (attempt, seq) 精准游标分页
    // =========================================================================

    @Override
    public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
        if (executionId == null || executionId.isBlank() || attempt <= 0 || limit <= 0) {
            return List.of();
        }
        // 若该执行仍有本地未刷出的日志，先短超时排空保证单机/终态读取零丢尾行
        flushExecutionPendingQuietly(executionId);

        int batchCap = config.maxQueryBatchSize();
        long safeAfterSeq = Math.max(0L, afterSeq);
        Object[] searchAfter = null;
        TreeMap<Long, ExecutionLogEntry> ordered = new TreeMap<>();

        for (int page = 0; page < HARD_MAX_QUERY_PAGES && ordered.size() < limit; page++) {
            int remaining = limit - ordered.size();
            int fetchSize = Math.min(remaining, batchCap);
            String dsl = EsJsonCodec.buildExecutionQueryJson(
                    executionId, attempt, safeAfterSeq, fetchSize, searchAfter);
            String resp = httpClient.search(config.queryIndexPattern(), dsl);
            EsJsonCodec.ExecutionLogSearchPage parsed = EsJsonCodec.parseExecutionLogsResponse(resp);
            if (parsed.entries().isEmpty()) {
                break;
            }
            for (ExecutionLogEntry entry : parsed.entries()) {
                if (executionId.equals(entry.executionId())
                        && entry.attempt() == attempt
                        && entry.seq() > safeAfterSeq) {
                    ordered.putIfAbsent(entry.seq(), entry);
                }
            }
            if (parsed.entries().size() < fetchSize || parsed.lastSortValues() == null) {
                break;
            }
            searchAfter = parsed.lastSortValues();
        }

        if (ordered.isEmpty()) {
            return List.of();
        }
        List<ExecutionLogEntry> result = new ArrayList<>(Math.min(limit, ordered.size()));
        for (ExecutionLogEntry entry : ordered.values()) {
            result.add(entry);
            if (result.size() >= limit) {
                break;
            }
        }
        return List.copyOf(result);
    }

    // =========================================================================
    // 4. tail：原生短轮询 search_after + 终态排空防丢尾行
    // =========================================================================

    @Override
    public AutoCloseable tail(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId 不能为空");
        }
        Objects.requireNonNull(listener, "listener 不能为空");
        if (closed.get()) {
            throw new IllegalStateException("EsJobLogStore 已关闭");
        }

        int initialAttempt = Math.max(1, lastAttempt);
        long initialSeq = lastAttempt <= 0 ? 0L : Math.max(0L, lastSeq);
        EsTailSubscription subscription = new EsTailSubscription(executionId, initialAttempt, initialSeq, listener);
        activeTails.add(subscription);
        if (closed.get()) {
            activeTails.remove(subscription);
            throw new IllegalStateException("EsJobLogStore 已关闭");
        }
        subscription.start();
        return subscription;
    }

    private List<ExecutionLogEntry> fetchAfterCursor(String executionId, int afterAttempt, long afterSeq, int maxCount) {
        int fetchSize = Math.min(maxCount, config.maxQueryBatchSize());
        String dsl = EsJsonCodec.buildTailQueryJson(executionId, afterAttempt, afterSeq, fetchSize);
        String resp = httpClient.search(config.queryIndexPattern(), dsl);
        EsJsonCodec.ExecutionLogSearchPage parsed = EsJsonCodec.parseExecutionLogsResponse(resp);
        if (parsed.entries().isEmpty()) {
            return List.of();
        }
        List<ExecutionLogEntry> filtered = new ArrayList<>(parsed.entries().size());
        for (ExecutionLogEntry entry : parsed.entries()) {
            if (executionId.equals(entry.executionId())
                    && isAfterCursor(entry.attempt(), entry.seq(), afterAttempt, afterSeq)) {
                filtered.add(entry);
            }
        }
        return filtered;
    }

    // =========================================================================
    // 5. search：跨 JobExecution 全文关键词检索与租户/工作组强隔离
    // =========================================================================

    @Override
    public PageResult<LogSearchHit> search(LogSearchQuery query) {
        Objects.requireNonNull(query, "query 不能为空");

        // 1. 强收口 allowedWorkerGroups 与显式 workerGroup 交集，空交集立即短路返回空页零越权
        Set<String> effectiveGroups = resolveEffectiveWorkerGroups(query);
        if (effectiveGroups != null && effectiveGroups.isEmpty()) {
            return new PageResult<>(query.page(), query.size(), 0L, List.of());
        }

        // 2. 校验分页窗口深度防深分页触发 ES/OpenSearch max_result_window 报错
        long endOffset = (long) (query.page() - 1) * query.size() + query.size();
        if (endOffset > config.maxSearchWindow()) {
            throw new IllegalArgumentException("跨执行日志分页窗口超出上限: offset=" + endOffset
                    + ", maxSearchWindow=" + config.maxSearchWindow());
        }

        // 3. 若本地仍有未刷文档先短超时排空，提升单机即时可见性
        flushAllPendingQuietly();

        String dsl = EsJsonCodec.buildCrossExecutionSearchJson(query, effectiveGroups);
        String resp = httpClient.search(config.queryIndexPattern(), dsl);
        return EsJsonCodec.parseCrossExecutionSearchResponse(resp, query.page(), query.size());
    }

    /**
     * 解析跨执行检索的有效工作组白名单：
     * <ul>
     *   <li>{@code null} 表示调用方不受工作组限制（仅按 {@code query.workerGroup()} 可选筛选）；</li>
     *   <li>空集合表示无任何授权组或显式请求的 {@code workerGroup} 不在授权集合内，须短路返空；</li>
     *   <li>非空集合表示必须强制附加 {@code term/terms} 过滤的工作组集合。</li>
     * </ul>
     */
    static Set<String> resolveEffectiveWorkerGroups(LogSearchQuery query) {
        Set<String> allowed = query.allowedWorkerGroups();
        if (allowed == null) {
            return null;
        }
        if (allowed.isEmpty()) {
            return Set.of();
        }
        String requested = query.workerGroup();
        if (requested != null) {
            return allowed.contains(requested) ? Set.of(requested) : Set.of();
        }
        return new LinkedHashSet<>(allowed);
    }

    // =========================================================================
    // 6. 元数据解析、终态探测与生命周期关闭
    // =========================================================================

    private ExecutionPresence probeExecutionPresence(String executionId) {
        if (!metadataProbeEnabled || !metadataProvider.isAvailable()) {
            return ExecutionPresence.UNTRACKED;
        }
        Optional<EsExecutionMetadataProvider.ExecutionMetadata> live = metadataProvider.find(executionId);
        if (live.isEmpty()) {
            return ExecutionPresence.NOT_FOUND;
        }
        EsExecutionMetadataProvider.ExecutionMetadata meta = live.get();
        cacheMetadata(executionId, new CachedMetadata(
                meta.tenantId(), meta.definitionKey(), meta.workerGroup(), meta.terminal()));
        return meta.terminal() ? ExecutionPresence.TERMINAL : ExecutionPresence.ACTIVE;
    }

    private CachedMetadata resolveRouteMetadata(String executionId) {
        CachedMetadata cached = getCachedMetadata(executionId);
        if (cached != null) {
            return cached;
        }
        if (!metadataProbeEnabled || !metadataProvider.isAvailable()) {
            return new CachedMetadata(null, null, config.defaultWorkerGroup(), false);
        }
        Optional<EsExecutionMetadataProvider.ExecutionMetadata> live = metadataProvider.find(executionId);
        if (live.isPresent()) {
            EsExecutionMetadataProvider.ExecutionMetadata meta = live.get();
            String wg = (meta.workerGroup() == null || meta.workerGroup().isBlank())
                    ? config.defaultWorkerGroup()
                    : meta.workerGroup();
            CachedMetadata snapshot = new CachedMetadata(
                    meta.tenantId(), meta.definitionKey(), wg, meta.terminal());
            cacheMetadata(executionId, snapshot);
            return snapshot;
        }
        return new CachedMetadata(null, null, config.defaultWorkerGroup(), false);
    }

    private CachedMetadata getCachedMetadata(String executionId) {
        metadataCacheLock.lock();
        try {
            return metadataCache.get(executionId);
        } finally {
            metadataCacheLock.unlock();
        }
    }

    private void cacheMetadata(String executionId, CachedMetadata meta) {
        metadataCacheLock.lock();
        try {
            metadataCache.put(executionId, meta);
        } finally {
            metadataCacheLock.unlock();
        }
    }

    private void cacheMetadataFromEvent(ExecutionEvent event) {
        String wg = (event.workerGroup() == null || event.workerGroup().isBlank())
                ? config.defaultWorkerGroup()
                : event.workerGroup();
        cacheMetadata(event.executionId(), new CachedMetadata(
                event.tenantId(), event.definitionKey(), wg, true));
    }

    private ExecutionAppendState getOrCreateAppendState(String executionId) {
        stateMapLock.lock();
        try {
            return appendStates.computeIfAbsent(executionId, ignored -> new ExecutionAppendState());
        } finally {
            stateMapLock.unlock();
        }
    }

    private void recordDropped(int count) {
        droppedDocs.addAndGet(count);
        metrics.onQueueDropped(count);
    }

    private void logThrottledError(String message, Throwable cause) {
        long now = clock.millis();
        long prev = lastErrorLogMs.get();
        if ((prev == Long.MIN_VALUE || now - prev >= ERROR_LOG_INTERVAL_MS)
                && lastErrorLogMs.compareAndSet(prev, now)) {
            if (cause != null) {
                log.error("{}: {}", message, cause.getMessage(), cause);
            } else {
                log.error("{}", message);
            }
        }
    }

    private static boolean isAfterCursor(int attempt, long seq, int cursorAttempt, long cursorSeq) {
        return attempt > cursorAttempt || (attempt == cursorAttempt && seq > cursorSeq);
    }

    private static int stripeIndex(String executionId) {
        return Math.floorMod(executionId.hashCode(), EXECUTION_LOCK_STRIPES);
    }

    private static <K, V> LinkedHashMap<K, V> createBoundedLruMap(int maxCapacity) {
        return new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > maxCapacity;
            }
        };
    }

    private static boolean sleepBackoff(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private Thread startBackgroundThread(String name, Runnable task) {
        if (config.virtualThreads()) {
            Thread vt = tryStartVirtualThread(name, task);
            if (vt != null) {
                return vt;
            }
        }
        Thread t = new Thread(task, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static Thread tryStartVirtualThread(String name, Runnable task) {
        try {
            Method ofVirtual = Thread.class.getMethod("ofVirtual");
            Object builder = ofVirtual.invoke(null);
            // 必须经由公开接口 Thread.Builder.OfVirtual 反射调用，避免 JDK 21/25 对包私有实现类的访问拦截
            Class<?> builderInterface = ofVirtual.getReturnType();
            Method nameMethod = builderInterface.getMethod("name", String.class);
            builder = nameMethod.invoke(builder, name);
            Method startMethod = builderInterface.getMethod("start", Runnable.class);
            return (Thread) startMethod.invoke(builder, task);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // 1. 先在关闭超时内尽力排空剩余待刷日志，防止停机丢失尾行
        queueLock.lock();
        try {
            urgentFlushRequested = true;
            queueWakeup.signalAll();
        } finally {
            queueLock.unlock();
        }
        try {
            flushThread.join(config.shutdownFlushTimeout().toMillis());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        if (flushThread.isAlive()) {
            forceAborted.set(true);
            flushThread.interrupt();
        }

        // 2. 关闭所有活跃 tail 订阅，再释放底层 JDK HttpClient 与线程池
        List<EsTailSubscription> snapshot = new ArrayList<>(activeTails);
        for (EsTailSubscription sub : snapshot) {
            sub.close();
        }
        activeTails.clear();
        httpClient.close();
    }

    // =========================================================================
    // 内部状态类：去重与 50,000 行截断窗口
    // =========================================================================

    private record PreparedAppendItem(
            EsJsonCodec.BulkDocument document,
            boolean truncationNotice,
            boolean businessLine
    ) {
    }

    private static final class ExecutionAppendState {
        private long businessLines;
        private boolean truncated;
        private final Map<Integer, AttemptSeqWindow> seqWindows;

        private ExecutionAppendState() {
            this.businessLines = 0L;
            this.truncated = false;
            this.seqWindows = new HashMap<>();
        }

        private ExecutionAppendState(long businessLines, boolean truncated, Map<Integer, AttemptSeqWindow> windows) {
            this.businessLines = businessLines;
            this.truncated = truncated;
            this.seqWindows = windows;
        }

        ExecutionAppendState copy() {
            Map<Integer, AttemptSeqWindow> cloned = new HashMap<>(seqWindows.size());
            for (Map.Entry<Integer, AttemptSeqWindow> entry : seqWindows.entrySet()) {
                cloned.put(entry.getKey(), entry.getValue().copy());
            }
            return new ExecutionAppendState(businessLines, truncated, cloned);
        }

        boolean isDuplicate(int attempt, long seq) {
            AttemptSeqWindow window = seqWindows.get(attempt);
            return window != null && window.contains(seq);
        }

        void recordAccepted(int attempt, long seq) {
            seqWindows.computeIfAbsent(attempt, ignored -> new AttemptSeqWindow()).record(seq);
        }

        long allocateSafeNoticeSeq(int attempt, long preferredSeq) {
            AttemptSeqWindow window = seqWindows.get(attempt);
            long currentMax = window == null ? 0L : window.maxSeq;
            return preferredSeq > currentMax ? preferredSeq : currentMax + 1L;
        }
    }

    private static final class AttemptSeqWindow {
        private long contiguousHighWater = 0L;
        private long maxSeq = 0L;
        private final Set<Long> aboveWater = new HashSet<>();

        AttemptSeqWindow copy() {
            AttemptSeqWindow cloned = new AttemptSeqWindow();
            cloned.contiguousHighWater = this.contiguousHighWater;
            cloned.maxSeq = this.maxSeq;
            if (!this.aboveWater.isEmpty()) {
                cloned.aboveWater.addAll(this.aboveWater);
            }
            return cloned;
        }

        boolean contains(long seq) {
            if (seq <= 0L) {
                return false;
            }
            return seq <= contiguousHighWater || aboveWater.contains(seq);
        }

        void record(long seq) {
            if (seq <= 0L) {
                return;
            }
            if (seq > maxSeq) {
                maxSeq = seq;
            }
            if (seq <= contiguousHighWater) {
                return;
            }
            if (seq == contiguousHighWater + 1L) {
                contiguousHighWater = seq;
                while (aboveWater.remove(contiguousHighWater + 1L)) {
                    contiguousHighWater++;
                }
            } else {
                aboveWater.add(seq);
                if (aboveWater.size() > MAX_ABOVE_WATER_SIZE) {
                    compactAboveWater();
                }
            }
        }

        private void compactAboveWater() {
            TreeSet<Long> sorted = new TreeSet<>(aboveWater);
            int toDrop = sorted.size() - (MAX_ABOVE_WATER_SIZE / 2);
            long promoted = contiguousHighWater;
            int dropped = 0;
            for (Long val : sorted) {
                if (dropped >= toDrop) {
                    break;
                }
                promoted = val;
                aboveWater.remove(val);
                dropped++;
            }
            contiguousHighWater = Math.max(contiguousHighWater, promoted);
            while (aboveWater.remove(contiguousHighWater + 1L)) {
                contiguousHighWater++;
            }
        }
    }

    // =========================================================================
    // 内部实时尾随订阅协调器（原生短轮询 search_after + 终态排空）
    // =========================================================================

    private final class EsTailSubscription implements AutoCloseable {

        private final String executionId;
        private final LogTailListener listener;
        private final AtomicBoolean subClosed = new AtomicBoolean(false);
        private final AtomicBoolean completedNotified = new AtomicBoolean(false);
        private final ReentrantLock waitLock = new ReentrantLock();
        private final Condition wakeupCondition = waitLock.newCondition();

        private int cursorAttempt;
        private long cursorSeq;
        private volatile Thread workerThread;

        private EsTailSubscription(String executionId,
                                   int initialAttempt,
                                   long initialSeq,
                                   LogTailListener listener) {
            this.executionId = executionId;
            this.cursorAttempt = initialAttempt;
            this.cursorSeq = initialSeq;
            this.listener = listener;
        }

        void start() {
            if (isStopped()) {
                return;
            }
            String name = "ateng-job-es-tail-" + tailThreadSeq.getAndIncrement();
            Thread started = startBackgroundThread(name, this::runLoop);
            this.workerThread = started;
            if (isStopped() && started != Thread.currentThread()) {
                started.interrupt();
            }
        }

        private void runLoop() {
            int notFoundPolls = 0;
            int consecutiveErrors = 0;
            try {
                while (!isStopped()) {
                    try {
                        int drained = drainAvailableLogs();
                        consecutiveErrors = 0;

                        ExecutionPresence presence = probeExecutionPresence(executionId);
                        if (presence == ExecutionPresence.TERMINAL) {
                            drainOnTerminal();
                            notifyCompleteOnce();
                            return;
                        }
                        if (presence == ExecutionPresence.NOT_FOUND) {
                            notFoundPolls++;
                            if (notFoundPolls >= TAIL_NOT_FOUND_GRACE_POLLS && drained == 0) {
                                notifyCompleteOnce();
                                return;
                            }
                        } else {
                            notFoundPolls = 0;
                        }
                    } catch (RuntimeException ex) {
                        if (isStopped()) {
                            return;
                        }
                        consecutiveErrors++;
                        if (consecutiveErrors >= MAX_TAIL_CONSECUTIVE_ERRORS) {
                            notifyErrorQuietly(ex);
                            return;
                        }
                    }

                    if (!awaitNextPoll(config.tailPollInterval().toMillis())) {
                        return;
                    }
                }
            } finally {
                subClosed.set(true);
                activeTails.remove(this);
            }
        }

        private void drainOnTerminal() {
            // 1. 先排空本地待刷队列并刷新目标索引，保障同进程刚入队的尾行立刻可见
            flushExecutionPendingQuietly(executionId);
            if (!config.refreshOnFlush()) {
                httpClient.refreshQuietly(config.queryIndexPattern());
            }
            drainAvailableLogs();

            // 2. 宽限等待远程节点尾批写入与分片可见，直到连续无新日志为止
            long drainDelayMs = config.terminalDrainDelay().toMillis();
            for (int round = 0; round < MAX_TERMINAL_DRAIN_ROUNDS && !isStopped(); round++) {
                if (drainDelayMs > 0L && !awaitNextPoll(drainDelayMs)) {
                    return;
                }
                flushExecutionPendingQuietly(executionId);
                if (!config.refreshOnFlush()) {
                    httpClient.refreshQuietly(config.queryIndexPattern());
                }
                int fetched = drainAvailableLogs();
                if (fetched == 0) {
                    return;
                }
            }
        }

        private int drainAvailableLogs() {
            int totalDelivered = 0;
            int effectiveBatchSize = Math.min(config.tailBatchSize(), config.maxQueryBatchSize());
            for (int page = 0; page < HARD_MAX_QUERY_PAGES && !isStopped(); page++) {
                List<ExecutionLogEntry> batch = fetchAfterCursor(
                        executionId, cursorAttempt, cursorSeq, effectiveBatchSize);
                if (batch.isEmpty() || isStopped()) {
                    break;
                }
                ExecutionLogEntry last = batch.get(batch.size() - 1);
                cursorAttempt = last.attempt();
                cursorSeq = last.seq();
                totalDelivered += batch.size();
                listener.onLogs(List.copyOf(batch));
                if (batch.size() < effectiveBatchSize) {
                    break;
                }
            }
            return totalDelivered;
        }

        private boolean awaitNextPoll(long millis) {
            if (isStopped()) {
                return false;
            }
            if (millis <= 0L) {
                return true;
            }
            waitLock.lock();
            try {
                if (isStopped()) {
                    return false;
                }
                wakeupCondition.await(millis, TimeUnit.MILLISECONDS);
                return !isStopped();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            } finally {
                waitLock.unlock();
            }
        }

        private boolean isStopped() {
            return subClosed.get() || closed.get();
        }

        private void notifyCompleteOnce() {
            if (!isStopped() && completedNotified.compareAndSet(false, true)) {
                try {
                    listener.onComplete();
                } catch (RuntimeException ex) {
                    log.debug("ES tail onComplete 回调异常已忽略: {}", ex.getMessage());
                }
            }
        }

        private void notifyErrorQuietly(Throwable error) {
            if (!isStopped() && completedNotified.compareAndSet(false, true)) {
                try {
                    listener.onError(error);
                } catch (RuntimeException ex) {
                    log.debug("ES tail onError 回调异常已忽略: {}", ex.getMessage());
                }
            }
        }

        @Override
        public void close() {
            if (!subClosed.compareAndSet(false, true)) {
                return;
            }
            activeTails.remove(this);
            waitLock.lock();
            try {
                wakeupCondition.signalAll();
            } finally {
                waitLock.unlock();
            }
            Thread t = workerThread;
            if (t != null && t != Thread.currentThread()) {
                t.interrupt();
            }
        }
    }
}
