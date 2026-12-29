package io.github.atengk.job.plugin.log.loki;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.WebSocket;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 接缝三官方 Grafana Loki 3.0+ 纯 JDK 17 零 SDK {@link JobLogStore} 实现。
 *
 * <p>核心工程架构与不变量：
 * <ol>
 *   <li><strong>严格低基数标签 + Structured Metadata</strong>：Stream Labels 仅保留
 *       {@code service}/{@code tenant_id}/{@code worker_group}，高基数 {@code execution_id}/{@code attempt}/
 *       {@code seq}/{@code level} 一律写入 Loki 3.0+ Structured Metadata，杜绝索引爆炸；</li>
 *   <li><strong>50,000 行软上限、跨批次单调时间戳与失败零污染</strong>：通过条带化 {@link ReentrantLock} 与有界 LRU 状态表，
 *       保证单次执行超限时追加唯一一条 {@link LogLevel#SYSTEM} 截断提示、同流纳秒时间戳跨批次严格单调递增，
 *       且仅在 Push 2xx 后提交本地水位确保重试零丢行；</li>
 *   <li><strong>多窗口精准游标分页</strong>：{@link #query(String, int, long, int)} 经 {@code /loki/api/v1/query_range}
 *       动态翻页推进（防同纳秒跨页漏行与微乱序跳号），按 {@code (attempt, seq)} 严格去重升序返回；</li>
 *   <li><strong>WebSocket 优先 + 补洞防漏 + 自动降级短轮询 + 终态排空</strong>：{@link #tail(String, int, long, LogTailListener)}
 *       先历史补齐，再优先走纯 JDK {@link WebSocket} 订阅 {@code /loki/api/v1/tail} 并在建连后补齐空窗；
 *       当遇到反向代理拒绝 WS、握手超时/失败、运行期断连或限流时自动降级短轮询 {@code query_range}，
 *       探测终态后持续排空尾批日志并回调唯一一次 {@code onComplete()}；</li>
 *   <li><strong>虚拟线程一等兼容</strong>：全链路零 {@code synchronized}，取消订阅即刻释放 WebSocket 与后台守护线程。</li>
 * </ol>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class LokiJobLogStore implements JobLogStore, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LokiJobLogStore.class);

    // =========================================================================
    // 常量与状态枚举
    // =========================================================================

    private static final int EXECUTION_LOCK_STRIPES = 64;
    private static final int MAX_TRACKED_EXECUTIONS = 50_000;
    private static final int MAX_CACHED_METADATA = 20_000;
    private static final int MAX_STREAM_WATERMARKS = 10_000;
    private static final int MIN_QUERY_PAGES = 64;
    private static final int HARD_MAX_QUERY_PAGES = 2_048;
    private static final int MAX_ABOVE_WATER_SIZE = 4_096;
    private static final int MAX_WS_FRAME_CHARS = 16 * 1024 * 1024;
    private static final int MAX_WS_FRAME_RETAIN_CAPACITY = 64 * 1024;
    private static final int MAX_WS_PENDING_ENTRIES = 10_000;
    private static final int TAIL_NOT_FOUND_GRACE_POLLS = 3;
    private static final int MAX_TAIL_CONSECUTIVE_QUERY_ERRORS = 5;
    private static final int MAX_TERMINAL_DRAIN_ROUNDS = 5;
    private static final long QUERY_BOUNDARY_PADDING_MS = 60_000L;
    private static final long WS_OVERLAP_LOOKBACK_NS = 5_000_000_000L;
    /** Loki /loki/api/v1/tail 默认限制最大 1 小时历史回溯，钳位至 58 分钟确保长任务不触发 400。 */
    private static final long WS_MAX_LOOKBACK_MS = 3_500_000L;

    /**
     * 实时尾随订阅当前运行传输模式（用于观测与降级验证）。
     */
    public enum TailMode {
        /** 正在初始化或历史补齐阶段。 */
        INITIALIZING,
        /** 已通过纯 JDK {@link WebSocket} 实时订阅 {@code /loki/api/v1/tail}。 */
        WEBSOCKET,
        /** WebSocket 未启用、握手受阻或运行期断开，已无缝降级为短轮询 {@code /loki/api/v1/query_range}。 */
        POLLING_FALLBACK,
        /** 订阅已终态收口或主动关闭。 */
        CLOSED
    }

    private enum ExecutionPresence {
        ACTIVE,
        TERMINAL,
        NOT_FOUND,
        UNTRACKED
    }

    private record LogCursor(int attempt, long seq) implements Comparable<LogCursor> {
        @Override
        public int compareTo(LogCursor other) {
            int cmp = Integer.compare(this.attempt, other.attempt);
            return cmp != 0 ? cmp : Long.compare(this.seq, other.seq);
        }
    }

    private record CachedRouteMetadata(String tenantId, String workerGroup, long createdAtMs) {
    }

    // =========================================================================
    // 核心字段
    // =========================================================================

    private final LokiLogStoreConfig config;
    private final LokiExecutionMetadataProvider metadataProvider;
    private final boolean metadataProbeEnabled;
    private final Clock clock;
    private final LokiHttpClient httpClient;

    private final ReentrantLock[] executionLocks;
    private final ReentrantLock stateMapLock = new ReentrantLock();
    private final LinkedHashMap<String, ExecutionAppendState> appendStates;
    private final ReentrantLock metadataCacheLock = new ReentrantLock();
    private final LinkedHashMap<String, CachedRouteMetadata> metadataCache;
    private final ConcurrentHashMap<String, AtomicLong> streamLastTsNs = new ConcurrentHashMap<>();

    private final Set<LokiTailSubscription> activeTails = ConcurrentHashMap.newKeySet();
    private final AtomicLong websocketFallbackCount = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    // =========================================================================
    // 构造器
    // =========================================================================

    /**
     * 构造纯独立模式 {@link LokiJobLogStore}（无外部执行元数据探测，{@code worker_group} 走默认值）。
     */
    public LokiJobLogStore(LokiLogStoreConfig config) {
        this(config, null, Clock.systemUTC());
    }

    /**
     * 构造带执行元数据与终态探测能力的 {@link LokiJobLogStore}（推荐在嵌入式及服务端模式使用）。
     */
    public LokiJobLogStore(LokiLogStoreConfig config, LokiExecutionMetadataProvider metadataProvider) {
        this(config, metadataProvider, Clock.systemUTC());
    }

    /**
     * 完整构造器（支持自定义 {@link Clock} 便于集群时钟同步与确定性测试）。
     */
    public LokiJobLogStore(LokiLogStoreConfig config,
                           LokiExecutionMetadataProvider metadataProvider,
                           Clock clock) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.metadataProbeEnabled = metadataProvider != null;
        this.metadataProvider = metadataProvider != null ? metadataProvider : LokiExecutionMetadataProvider.none();
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.httpClient = new LokiHttpClient(config);

        this.executionLocks = new ReentrantLock[EXECUTION_LOCK_STRIPES];
        for (int i = 0; i < EXECUTION_LOCK_STRIPES; i++) {
            this.executionLocks[i] = new ReentrantLock();
        }
        this.appendStates = createBoundedLruMap(MAX_TRACKED_EXECUTIONS);
        this.metadataCache = createBoundedLruMap(MAX_CACHED_METADATA);
    }

    public LokiLogStoreConfig config() {
        return config;
    }

    /** 当前活跃中的 {@code tail()} 订阅数量（用于观测与防泄漏验证）。 */
    public int activeTailCount() {
        return activeTails.size();
    }

    /** 累计因 WebSocket 握手拒绝、代理不支持、超时或断连而触发短轮询降级的次数。 */
    public long websocketFallbackCount() {
        return websocketFallbackCount.get();
    }

    // =========================================================================
    // 1. appendBatch：软上限护栏 + 跨批次单调水位 + 失败零污染推送
    // =========================================================================

    @Override
    public void appendBatch(List<ExecutionLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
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

        // 先在条带锁外解析执行路由元数据，避免 DB 查询延长持锁临界区
        Map<String, String> resolvedWorkerGroups = new HashMap<>(grouped.size());
        for (String executionId : grouped.keySet()) {
            resolvedWorkerGroups.put(executionId, resolveWorkerGroup(executionId));
        }

        // 按固定升序条带序号加锁防止 AB-BA 死锁，保证单执行流时间戳有序与软上限精准唯一
        List<Integer> lockStripes = grouped.keySet().stream()
                .map(LokiJobLogStore::stripeIndex)
                .distinct()
                .sorted()
                .toList();
        for (int stripe : lockStripes) {
            executionLocks[stripe].lock();
        }
        try {
            List<LokiJsonCodec.PushItem> accepted = new ArrayList<>(entries.size());
            List<PendingStateCommit> pendingCommits = new ArrayList<>(grouped.size());

            for (Map.Entry<String, List<ExecutionLogEntry>> group : grouped.entrySet()) {
                String executionId = group.getKey();
                ExecutionAppendState currentState = getOrCreateAppendState(executionId);
                ExecutionAppendState stagedState = currentState.copy();
                String workerGroup = resolvedWorkerGroups.getOrDefault(executionId, config.defaultWorkerGroup());

                filterAndGuardForExecution(executionId, workerGroup, group.getValue(), stagedState, accepted);
                pendingCommits.add(new PendingStateCommit(executionId, stagedState));
            }

            if (accepted.isEmpty()) {
                return;
            }

            Map<String, Long> watermarks = snapshotStreamWatermarks(accepted);
            LokiJsonCodec.EncodedPushPayload encoded = LokiJsonCodec.encodePushPayloadWithWatermarks(
                    config.serviceLabel(), config.defaultWorkerGroup(), accepted, watermarks);
            // 仅在 Loki Push 成功返回 2xx 后提交本地状态与流纳秒水位，确保网络失败重试零丢行
            httpClient.push(encoded.json());

            for (PendingStateCommit commit : pendingCommits) {
                commitAppendState(commit.executionId(), commit.stagedState());
            }
            commitStreamWatermarks(encoded.streamMaxTsNs());
        } finally {
            for (int i = lockStripes.size() - 1; i >= 0; i--) {
                executionLocks[lockStripes.get(i)].unlock();
            }
        }
    }

    private Map<String, Long> snapshotStreamWatermarks(List<LokiJsonCodec.PushItem> items) {
        Map<String, Long> snapshot = new HashMap<>();
        for (LokiJsonCodec.PushItem item : items) {
            String tenant = LokiLogStoreConfig.sanitizeRuntimeLabelValue(item.entry().tenantId(), TenantScope.DEFAULT_ID);
            String workerGroup = LokiLogStoreConfig.sanitizeRuntimeLabelValue(item.workerGroup(), config.defaultWorkerGroup());
            String key = LokiJsonCodec.streamKeyId(tenant, workerGroup);
            AtomicLong holder = streamLastTsNs.get(key);
            if (holder != null) {
                snapshot.put(key, holder.get());
            }
        }
        return snapshot;
    }

    private void commitStreamWatermarks(Map<String, Long> newWatermarks) {
        if (newWatermarks == null || newWatermarks.isEmpty()) {
            return;
        }
        if (streamLastTsNs.size() > MAX_STREAM_WATERMARKS) {
            streamLastTsNs.clear();
        }
        for (Map.Entry<String, Long> entry : newWatermarks.entrySet()) {
            streamLastTsNs.computeIfAbsent(entry.getKey(), ignored -> new AtomicLong(0L))
                    .accumulateAndGet(entry.getValue(), Math::max);
        }
    }

    private void filterAndGuardForExecution(String executionId,
                                            String workerGroup,
                                            List<ExecutionLogEntry> incoming,
                                            ExecutionAppendState state,
                                            List<LokiJsonCodec.PushItem> acceptedOut) {
        if (state.truncated) {
            return;
        }
        int maxLines = config.maxLinesPerExecution();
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
                acceptedOut.add(new LokiJsonCodec.PushItem(notice, workerGroup));
                state.recordAccepted(notice.attempt(), notice.seq());
                state.truncated = true;
                return;
            }

            if (state.isDuplicate(entry.attempt(), entry.seq())) {
                continue;
            }

            if (state.businessLines < maxLines) {
                acceptedOut.add(new LokiJsonCodec.PushItem(entry, workerGroup));
                state.recordAccepted(entry.attempt(), entry.seq());
                state.businessLines++;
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
                acceptedOut.add(new LokiJsonCodec.PushItem(notice, workerGroup));
                state.recordAccepted(notice.attempt(), notice.seq());
                state.truncated = true;
                return;
            }
        }
    }

    // =========================================================================
    // 2. query：低基数 + Structured Metadata 精准多窗口游标分页查询
    // =========================================================================

    @Override
    public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
        if (executionId == null || executionId.isBlank() || attempt <= 0 || limit <= 0) {
            return List.of();
        }
        Optional<LokiExecutionMetadataProvider.ExecutionMetadata> liveMeta = resolveLiveMetadata(executionId);
        String tenantFilter = sanitizeOptionalFilter(
                liveMeta.map(LokiExecutionMetadataProvider.ExecutionMetadata::tenantId).orElse(null));
        String workerGroupFilter = sanitizeOptionalFilter(
                liveMeta.map(LokiExecutionMetadataProvider.ExecutionMetadata::workerGroup).orElse(null));

        long[] rangeNs = computeQueryRangeNs(liveMeta.orElse(null));
        TreeMap<Long, ExecutionLogEntry> collected = querySingleAttemptRange(
                executionId, attempt, afterSeq, limit, tenantFilter, workerGroupFilter, rangeNs[0], rangeNs[1]);

        // 若写入瞬间元数据不可用曾回落到默认 worker_group，带特定 worker_group 查空时去掉该标签兜底复查一次
        if (collected.isEmpty()
                && workerGroupFilter != null
                && !workerGroupFilter.equals(config.defaultWorkerGroup())) {
            collected = querySingleAttemptRange(
                    executionId, attempt, afterSeq, limit, tenantFilter, null, rangeNs[0], rangeNs[1]);
        }

        if (collected.isEmpty()) {
            return List.of();
        }
        List<ExecutionLogEntry> pageResult = new ArrayList<>(Math.min(limit, collected.size()));
        for (ExecutionLogEntry entry : collected.values()) {
            pageResult.add(entry);
            if (pageResult.size() >= limit) {
                break;
            }
        }
        return List.copyOf(pageResult);
    }

    private TreeMap<Long, ExecutionLogEntry> querySingleAttemptRange(String executionId,
                                                                     int attempt,
                                                                     long afterSeq,
                                                                     int limit,
                                                                     String tenantFilter,
                                                                     String workerGroupFilter,
                                                                     long startNs,
                                                                     long endNs) {
        String logQl = LokiJsonCodec.buildLogQl(
                config.serviceLabel(), tenantFilter, workerGroupFilter, executionId, attempt);
        int batchLimit = config.maxQueryLimit();
        int maxPages = computeMaxQueryPages(batchLimit);
        long cursorStartNs = startNs;

        TreeMap<Long, ExecutionLogEntry> collected = new TreeMap<>();
        for (int page = 0; page < maxPages && cursorStartNs <= endNs; page++) {
            String respJson = httpClient.queryRange(logQl, cursorStartNs, endNs, batchLimit);
            LokiJsonCodec.ParsedLokiBatch parsed = LokiJsonCodec.parseQueryRangeResponse(respJson, executionId);
            for (ExecutionLogEntry entry : parsed.entries()) {
                if (executionId.equals(entry.executionId())
                        && entry.attempt() == attempt
                        && entry.seq() > afterSeq) {
                    collected.putIfAbsent(entry.seq(), entry);
                }
            }
            // 仅当本时间窗已读尽，或已收集到从 afterSeq + 1 起连续满 limit 条（无乱序空洞）时才提前结束
            if (parsed.rawEntryCount() < batchLimit
                    || hasContiguousPrefix(collected, afterSeq + 1L, limit)) {
                break;
            }
            // 同纳秒页尾防护：若最大时间戳已前进则下页从 maxTsNs 重叠续扫（TreeMap 去重）；全页同纳秒时才 +1ns 破循环
            long nextStartNs = parsed.maxTsNs() > cursorStartNs ? parsed.maxTsNs() : cursorStartNs + 1L;
            if (nextStartNs <= cursorStartNs) {
                break;
            }
            cursorStartNs = nextStartNs;
        }
        return collected;
    }

    private static boolean hasContiguousPrefix(TreeMap<Long, ExecutionLogEntry> collected, long expectedStartSeq, int count) {
        if (collected.size() < count) {
            return false;
        }
        long expected = expectedStartSeq;
        int matched = 0;
        for (Long seq : collected.keySet()) {
            if (seq != expected) {
                return false;
            }
            matched++;
            if (matched >= count) {
                return true;
            }
            expected++;
        }
        return false;
    }

    private int computeMaxQueryPages(int batchLimit) {
        int safeBatch = Math.max(1, batchLimit);
        long estimated = ((long) config.maxLinesPerExecution() / safeBatch) * 2L + 16L;
        return (int) Math.min(HARD_MAX_QUERY_PAGES, Math.max(MIN_QUERY_PAGES, estimated));
    }

    // =========================================================================
    // 3. tail：纯 JDK WebSocket 优先 + 补洞防漏 + 自动降级短轮询 + 终态排空
    // =========================================================================

    @Override
    public AutoCloseable tail(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId 不能为空");
        }
        Objects.requireNonNull(listener, "listener 不能为空");
        if (closed.get()) {
            throw new IllegalStateException("LokiJobLogStore 已关闭");
        }

        int initialAttempt = Math.max(1, lastAttempt);
        long initialSeq = lastAttempt <= 0 ? 0L : Math.max(0L, lastSeq);
        LokiTailSubscription subscription = new LokiTailSubscription(executionId, initialAttempt, initialSeq, listener);
        activeTails.add(subscription);
        // 二次检查避免与 close() 并发产生孤儿订阅线程
        if (closed.get()) {
            activeTails.remove(subscription);
            throw new IllegalStateException("LokiJobLogStore 已关闭");
        }
        subscription.start();
        return subscription;
    }

    private QueryAfterCursorResult queryAllAfterCursor(String executionId,
                                                       int afterAttempt,
                                                       long afterSeq,
                                                       LokiExecutionMetadataProvider.ExecutionMetadata meta,
                                                       long hintStartNs) {
        String tenantFilter = sanitizeOptionalFilter(meta != null ? meta.tenantId() : null);
        String workerGroupFilter = sanitizeOptionalFilter(meta != null ? meta.workerGroup() : null);
        long[] defaultRange = computeQueryRangeNs(meta);
        long startNs = hintStartNs > 0L ? Math.max(defaultRange[0], hintStartNs) : defaultRange[0];
        long endNs = defaultRange[1];

        QueryAfterCursorResult primary = scanAfterCursor(
                executionId, afterAttempt, afterSeq, tenantFilter, workerGroupFilter, startNs, endNs);
        if (primary.entries().isEmpty()
                && primary.maxTsNs() == 0L
                && workerGroupFilter != null
                && !workerGroupFilter.equals(config.defaultWorkerGroup())) {
            return scanAfterCursor(executionId, afterAttempt, afterSeq, tenantFilter, null, startNs, endNs);
        }
        return primary;
    }

    private QueryAfterCursorResult scanAfterCursor(String executionId,
                                                   int afterAttempt,
                                                   long afterSeq,
                                                   String tenantFilter,
                                                   String workerGroupFilter,
                                                   long startNs,
                                                   long endNs) {
        String logQl = LokiJsonCodec.buildLogQl(
                config.serviceLabel(), tenantFilter, workerGroupFilter, executionId, 0);
        int batchLimit = config.maxQueryLimit();
        int maxPages = computeMaxQueryPages(batchLimit);
        long cursorStartNs = startNs;

        TreeMap<LogCursor, ExecutionLogEntry> ordered = new TreeMap<>();
        long maxTsNs = 0L;
        for (int page = 0; page < maxPages && cursorStartNs <= endNs; page++) {
            String respJson = httpClient.queryRange(logQl, cursorStartNs, endNs, batchLimit);
            LokiJsonCodec.ParsedLokiBatch parsed = LokiJsonCodec.parseQueryRangeResponse(respJson, executionId);
            if (parsed.maxTsNs() > maxTsNs) {
                maxTsNs = parsed.maxTsNs();
            }
            for (ExecutionLogEntry entry : parsed.entries()) {
                if (executionId.equals(entry.executionId())
                        && isAfterCursor(entry.attempt(), entry.seq(), afterAttempt, afterSeq)) {
                    ordered.putIfAbsent(new LogCursor(entry.attempt(), entry.seq()), entry);
                }
            }
            if (parsed.rawEntryCount() < batchLimit) {
                break;
            }
            long nextStartNs = parsed.maxTsNs() > cursorStartNs ? parsed.maxTsNs() : cursorStartNs + 1L;
            if (nextStartNs <= cursorStartNs) {
                break;
            }
            cursorStartNs = nextStartNs;
        }
        return new QueryAfterCursorResult(List.copyOf(ordered.values()), maxTsNs);
    }

    private record QueryAfterCursorResult(List<ExecutionLogEntry> entries, long maxTsNs) {
    }

    private long[] computeQueryRangeNs(LokiExecutionMetadataProvider.ExecutionMetadata meta) {
        long nowMs = clock.millis();
        long startMs = (meta != null && meta.createdAtMs() > 0L)
                ? Math.max(0L, meta.createdAtMs() - QUERY_BOUNDARY_PADDING_MS)
                : Math.max(0L, nowMs - config.queryLookback().toMillis());
        long endMs = (meta != null && meta.terminal() && meta.finishedAtMs() != null)
                ? Math.max(startMs + 1_000L, Math.min(nowMs + QUERY_BOUNDARY_PADDING_MS, meta.finishedAtMs() + QUERY_BOUNDARY_PADDING_MS))
                : nowMs + QUERY_BOUNDARY_PADDING_MS;
        if (endMs <= startMs) {
            endMs = startMs + 1_000L;
        }
        return new long[]{startMs * 1_000_000L, endMs * 1_000_000L};
    }

    private ExecutionPresence probeExecutionPresence(String executionId,
                                                     Optional<LokiExecutionMetadataProvider.ExecutionMetadata> meta) {
        if (!metadataProbeEnabled || !metadataProvider.isAvailable()) {
            return ExecutionPresence.UNTRACKED;
        }
        if (meta.isEmpty()) {
            return ExecutionPresence.NOT_FOUND;
        }
        return meta.get().terminal() ? ExecutionPresence.TERMINAL : ExecutionPresence.ACTIVE;
    }

    private Optional<LokiExecutionMetadataProvider.ExecutionMetadata> resolveLiveMetadata(String executionId) {
        if (!metadataProbeEnabled || !metadataProvider.isAvailable()) {
            return Optional.empty();
        }
        Optional<LokiExecutionMetadataProvider.ExecutionMetadata> found = metadataProvider.find(executionId);
        found.ifPresent(meta -> cacheRouteMetadata(executionId, meta));
        return found;
    }

    private String resolveWorkerGroup(String executionId) {
        if (!metadataProbeEnabled || !metadataProvider.isAvailable()) {
            return config.defaultWorkerGroup();
        }
        CachedRouteMetadata cached = getCachedRouteMetadata(executionId);
        if (cached != null && cached.workerGroup() != null && !cached.workerGroup().isBlank()) {
            return cached.workerGroup();
        }
        Optional<LokiExecutionMetadataProvider.ExecutionMetadata> found = metadataProvider.find(executionId);
        if (found.isPresent()) {
            cacheRouteMetadata(executionId, found.get());
            return LokiLogStoreConfig.sanitizeRuntimeLabelValue(
                    found.get().workerGroup(), config.defaultWorkerGroup());
        }
        return config.defaultWorkerGroup();
    }

    private static String sanitizeOptionalFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String sanitized = LokiLogStoreConfig.sanitizeRuntimeLabelValue(raw, "");
        return sanitized.isEmpty() ? null : sanitized;
    }

    private CachedRouteMetadata getCachedRouteMetadata(String executionId) {
        metadataCacheLock.lock();
        try {
            return metadataCache.get(executionId);
        } finally {
            metadataCacheLock.unlock();
        }
    }

    private void cacheRouteMetadata(String executionId, LokiExecutionMetadataProvider.ExecutionMetadata meta) {
        String cleanTenant = sanitizeOptionalFilter(meta.tenantId());
        String cleanWorkerGroup = LokiLogStoreConfig.sanitizeRuntimeLabelValue(
                meta.workerGroup(), config.defaultWorkerGroup());
        metadataCacheLock.lock();
        try {
            metadataCache.put(executionId, new CachedRouteMetadata(
                    cleanTenant, cleanWorkerGroup, meta.createdAtMs()));
        } finally {
            metadataCacheLock.unlock();
        }
    }

    private ExecutionAppendState getOrCreateAppendState(String executionId) {
        stateMapLock.lock();
        try {
            return appendStates.computeIfAbsent(executionId, ignored -> new ExecutionAppendState());
        } finally {
            stateMapLock.unlock();
        }
    }

    private void commitAppendState(String executionId, ExecutionAppendState committed) {
        stateMapLock.lock();
        try {
            appendStates.put(executionId, committed);
        } finally {
            stateMapLock.unlock();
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

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // 优先终止所有活跃尾随订阅与 WebSocket 连接，再关闭底层 HTTP 客户端与线程池
        List<LokiTailSubscription> snapshot = new ArrayList<>(activeTails);
        for (LokiTailSubscription sub : snapshot) {
            sub.close();
        }
        activeTails.clear();
        httpClient.close();
    }

    // =========================================================================
    // 内部状态类：O(1) 滑动高水位幂等去重与 50,000 行截断护栏
    // =========================================================================

    private record PendingStateCommit(String executionId, ExecutionAppendState stagedState) {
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

    /**
     * 针对单个 {@code attempt} 的轻量有界去重窗口：顺序递增时仅维护连续高水位（O(1) 内存），
     * 乱序或跳号时以有界稀疏集合记录空洞之后的序号并自动收缩，防跳号导致无界增长。
     */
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
    // 内部实时尾随订阅协调器（WebSocket 优先 + 补洞防漏 + 降级短轮询 + 终态排空）
    // =========================================================================

    final class LokiTailSubscription implements AutoCloseable {

        private final String executionId;
        private final LogTailListener listener;
        private final AtomicBoolean subClosed = new AtomicBoolean(false);
        private final AtomicBoolean completedNotified = new AtomicBoolean(false);
        private final ReentrantLock waitLock = new ReentrantLock();
        private final Condition wakeupCondition = waitLock.newCondition();
        private final ConcurrentLinkedQueue<ExecutionLogEntry> wsIncomingQueue = new ConcurrentLinkedQueue<>();
        private final AtomicInteger wsPendingEntries = new AtomicInteger(0);
        private final AtomicReference<WebSocket> activeWebSocket = new AtomicReference<>();
        private final AtomicReference<TailWebSocketListener> activeWsListener = new AtomicReference<>();
        private final AtomicLong lastSeenTsNs = new AtomicLong(0L);

        private volatile TailMode mode = TailMode.INITIALIZING;
        private volatile boolean wsBroken = false;
        private volatile String wsBrokenReason;
        private volatile Thread coordinatorThread;

        private int cursorAttempt;
        private long cursorSeq;

        private LokiTailSubscription(String executionId, int initialAttempt, long initialSeq, LogTailListener listener) {
            this.executionId = executionId;
            this.cursorAttempt = initialAttempt;
            this.cursorSeq = initialSeq;
            this.listener = listener;
        }

        TailMode mode() {
            return mode;
        }

        private void start() {
            Thread thread = new Thread(this::runLoop, "ateng-job-loki-tail-" + executionId);
            thread.setDaemon(true);
            this.coordinatorThread = thread;
            thread.start();
        }

        private void runLoop() {
            long pollIntervalMs = config.tailPollInterval().toMillis();
            int consecutiveNotFound = 0;
            int consecutiveQueryErrors = 0;

            try {
                // 1. 首次历史补齐与初始终态探测（支撑断线续传 Last-Event-ID 与已完结任务快速收口）
                Optional<LokiExecutionMetadataProvider.ExecutionMetadata> meta = resolveLiveMetadata(executionId);
                ExecutionPresence presence = probeExecutionPresence(executionId, meta);
                boolean drained = drainViaQueryRange(meta.orElse(null), 0L);
                if (subClosed.get()) {
                    return;
                }
                if (presence == ExecutionPresence.TERMINAL) {
                    finishAfterTerminalDrain(meta.orElse(null), true);
                    return;
                }
                if (presence == ExecutionPresence.NOT_FOUND && !drained) {
                    consecutiveNotFound = 1;
                }

                // 2. 尝试建立纯 JDK WebSocket 实时订阅；握手受阻或超时时自动无缝降级短轮询
                if (config.websocketTailEnabled()) {
                    openWebSocketOrFallback(meta.orElse(null));
                } else {
                    mode = TailMode.POLLING_FALLBACK;
                }

                long nextStatusProbeNano = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pollIntervalMs);

                // 3. 主尾随循环：WebSocket 事件即时唤醒 + 周期终态探测 / 降级短轮询
                while (!subClosed.get()) {
                    if (mode == TailMode.WEBSOCKET) {
                        if (drainWsIncomingQueue(meta.orElse(null))) {
                            consecutiveNotFound = 0;
                        }
                        if (wsBroken) {
                            fallbackFromBrokenWebSocket(meta.orElse(null));
                            continue;
                        }
                        long nowNano = System.nanoTime();
                        if (nowNano - nextStatusProbeNano >= 0L) {
                            meta = resolveLiveMetadata(executionId);
                            presence = probeExecutionPresence(executionId, meta);
                            nextStatusProbeNano = nowNano + TimeUnit.MILLISECONDS.toNanos(pollIntervalMs);
                            if (presence == ExecutionPresence.TERMINAL) {
                                closeActiveWebSocket();
                                finishAfterTerminalDrain(meta.orElse(null), false);
                                return;
                            }
                            if (presence == ExecutionPresence.NOT_FOUND) {
                                consecutiveNotFound++;
                                if (consecutiveNotFound >= TAIL_NOT_FOUND_GRACE_POLLS) {
                                    drainWsIncomingQueue(meta.orElse(null));
                                    closeActiveWebSocket();
                                    notifyCompleteOnce();
                                    return;
                                }
                            } else {
                                consecutiveNotFound = 0;
                            }
                        }
                        long waitMs = Math.max(10L, TimeUnit.NANOSECONDS.toMillis(nextStatusProbeNano - System.nanoTime()));
                        awaitWsWakeupOrTimeout(waitMs);
                    } else {
                        // POLLING_FALLBACK 模式：复用同一 (cursorAttempt, cursorSeq) 游标短轮询 query_range
                        meta = resolveLiveMetadata(executionId);
                        presence = probeExecutionPresence(executionId, meta);
                        long hintStartNs = computeOverlapHintStartNs();
                        boolean gotAny;
                        try {
                            gotAny = drainViaQueryRange(meta.orElse(null), hintStartNs);
                            consecutiveQueryErrors = 0;
                        } catch (AtengJobException transientErr) {
                            if (subClosed.get()) {
                                return;
                            }
                            consecutiveQueryErrors++;
                            if (consecutiveQueryErrors >= MAX_TAIL_CONSECUTIVE_QUERY_ERRORS) {
                                throw transientErr;
                            }
                            long retryWaitMs = Math.min(pollIntervalMs * consecutiveQueryErrors, 5_000L);
                            log.warn("Loki 降级轮询遭遇瞬态查询失败 ({}/{})，{}ms 后重试 [executionId={}]: {}",
                                    consecutiveQueryErrors, MAX_TAIL_CONSECUTIVE_QUERY_ERRORS,
                                    retryWaitMs, executionId, extractRootMessage(transientErr));
                            awaitPollOrDrainDelay(retryWaitMs);
                            continue;
                        }
                        if (subClosed.get()) {
                            return;
                        }
                        if (presence == ExecutionPresence.TERMINAL) {
                            finishAfterTerminalDrain(meta.orElse(null), false);
                            return;
                        }
                        if (presence == ExecutionPresence.NOT_FOUND) {
                            if (gotAny) {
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
                        awaitPollOrDrainDelay(pollIntervalMs);
                    }
                }
            } catch (Throwable ex) {
                if (!subClosed.get()) {
                    log.warn("Loki 执行日志尾随订阅异常退出: executionId={}", executionId, ex);
                    try {
                        listener.onError(ex);
                    } catch (Throwable callbackErr) {
                        log.warn("Loki 日志尾随 onError 回调异常: executionId={}", executionId, callbackErr);
                    }
                }
            } finally {
                closeActiveWebSocket();
                mode = TailMode.CLOSED;
                activeTails.remove(this);
            }
        }

        private void openWebSocketOrFallback(LokiExecutionMetadataProvider.ExecutionMetadata meta) {
            String tenantFilter = sanitizeOptionalFilter(meta != null ? meta.tenantId() : null);
            String workerGroupFilter = sanitizeOptionalFilter(meta != null ? meta.workerGroup() : null);
            String logQl = LokiJsonCodec.buildLogQl(
                    config.serviceLabel(), tenantFilter, workerGroupFilter, executionId, 0);

            long nowMs = clock.millis();
            long minAllowedStartNs = Math.max(0L, (nowMs - WS_MAX_LOOKBACK_MS) * 1_000_000L);
            long seenTs = lastSeenTsNs.get();
            long candidateStartNs = seenTs > WS_OVERLAP_LOOKBACK_NS
                    ? seenTs - WS_OVERLAP_LOOKBACK_NS
                    : Math.max(0L, (nowMs - 5_000L) * 1_000_000L);
            long wsStartNs = Math.max(minAllowedStartNs, candidateStartNs);
            int wsLimit = Math.min(config.maxQueryLimit(), Math.max(config.tailBatchSize() * 2, 500));

            TailWebSocketListener wsListener = new TailWebSocketListener();
            CompletableFuture<WebSocket> wsFuture = null;
            try {
                wsBroken = false;
                wsBrokenReason = null;
                wsFuture = httpClient.openTailWebSocket(logQl, wsStartNs, wsLimit, wsListener);
                // 兜底：若握手超时或提前取消后迟到完成，立即中止迟到的僵尸 WebSocket
                wsFuture.whenComplete((lateWs, err) -> {
                    if (lateWs != null && (wsListener.isDetached() || subClosed.get())) {
                        abortWebSocketQuietly(lateWs);
                    }
                });

                WebSocket ws = wsFuture.get(config.connectTimeout().toMillis() + 1_000L, TimeUnit.MILLISECONDS);
                if (subClosed.get()) {
                    wsListener.detach();
                    abortWebSocketQuietly(ws);
                    return;
                }
                activeWsListener.set(wsListener);
                activeWebSocket.set(ws);
                mode = TailMode.WEBSOCKET;

                // 握手完成后立即经 query_range 补齐初次 Backfill 至建连空窗期日志，杜绝高频漏行
                if (!subClosed.get()) {
                    try {
                        drainViaQueryRange(meta, computeOverlapHintStartNs());
                    } catch (AtengJobException gapErr) {
                        log.debug("Loki WebSocket 建连后空窗补齐跳过 [executionId={}]: {}",
                                executionId, extractRootMessage(gapErr));
                    }
                }
            } catch (InterruptedException ex) {
                wsListener.detach();
                if (wsFuture != null) {
                    wsFuture.cancel(true);
                }
                Thread.currentThread().interrupt();
            } catch (Throwable ex) {
                wsListener.detach();
                if (wsFuture != null) {
                    wsFuture.cancel(true);
                }
                websocketFallbackCount.incrementAndGet();
                this.mode = TailMode.POLLING_FALLBACK;
                log.warn("Loki WebSocket /loki/api/v1/tail 握手失败，已自动无缝降级为短轮询 query_range [executionId={}, endpoint={}]: {}",
                        executionId, config.sanitizedEndpoint(), extractRootMessage(ex));
            }
        }

        private void fallbackFromBrokenWebSocket(LokiExecutionMetadataProvider.ExecutionMetadata meta) {
            // 先排空断连前已入队的尾帧再切换模式，避免残留条目滞留
            drainWsIncomingQueue(meta);
            closeActiveWebSocket();
            String reason = wsBrokenReason;
            // 重置断连标志，避免降级到 POLLING_FALLBACK 后被旧标志干扰
            wsBroken = false;
            wsBrokenReason = null;
            websocketFallbackCount.incrementAndGet();
            this.mode = TailMode.POLLING_FALLBACK;
            log.warn("Loki WebSocket 尾随连接中断，已自动降级为短轮询 query_range 续跑 [executionId={}]: {}",
                    executionId, reason == null ? "connection closed" : reason);
        }

        /**
         * 探测到执行进入终态后，完整排空 WebSocket 缓冲与 Loki 尾批日志再回调唯一一次 {@code onComplete()}。
         */
        private void finishAfterTerminalDrain(LokiExecutionMetadataProvider.ExecutionMetadata meta,
                                              boolean alreadyDrainedAtStart) {
            drainWsIncomingQueue(meta);
            long drainDelayMs = config.terminalDrainDelay().toMillis();

            // 历史早已终态且刚完成首次全量补齐时直接收口，避免无意义的多次全量重扫
            if (alreadyDrainedAtStart
                    && meta != null
                    && meta.finishedAtMs() != null
                    && (clock.millis() - meta.finishedAtMs()) > drainDelayMs + 1_000L) {
                if (!subClosed.get()) {
                    notifyCompleteOnce();
                }
                return;
            }

            if (!alreadyDrainedAtStart && !subClosed.get()) {
                drainViaQueryRange(meta, computeOverlapHintStartNs());
            }

            if (!subClosed.get() && drainDelayMs > 0L) {
                awaitPollOrDrainDelay(drainDelayMs);
            }

            // 终态后持续增量排空直至连续出现空批（上限 MAX_TERMINAL_DRAIN_ROUNDS 轮），确保零漏尾批
            for (int round = 0; round < MAX_TERMINAL_DRAIN_ROUNDS && !subClosed.get(); round++) {
                boolean more = drainViaQueryRange(meta, computeOverlapHintStartNs());
                if (!more) {
                    break;
                }
                if (drainDelayMs > 0L && round + 1 < MAX_TERMINAL_DRAIN_ROUNDS) {
                    awaitPollOrDrainDelay(Math.min(drainDelayMs, 100L));
                }
            }
            if (!subClosed.get()) {
                notifyCompleteOnce();
            }
        }

        private long computeOverlapHintStartNs() {
            long seenTs = lastSeenTsNs.get();
            return seenTs > WS_OVERLAP_LOOKBACK_NS ? seenTs - WS_OVERLAP_LOOKBACK_NS : 0L;
        }

        private boolean drainViaQueryRange(LokiExecutionMetadataProvider.ExecutionMetadata meta, long hintStartNs) {
            QueryAfterCursorResult fetched = queryAllAfterCursor(executionId, cursorAttempt, cursorSeq, meta, hintStartNs);
            if (fetched.maxTsNs() > 0L) {
                lastSeenTsNs.accumulateAndGet(fetched.maxTsNs(), Math::max);
            }
            if (fetched.entries().isEmpty()) {
                return false;
            }
            emitOrderedEntries(fetched.entries());
            return true;
        }

        private boolean drainWsIncomingQueue(LokiExecutionMetadataProvider.ExecutionMetadata meta) {
            if (wsIncomingQueue.isEmpty()) {
                return false;
            }
            List<ExecutionLogEntry> raw = new ArrayList<>();
            ExecutionLogEntry item;
            while ((item = wsIncomingQueue.poll()) != null) {
                wsPendingEntries.decrementAndGet();
                raw.add(item);
            }
            if (raw.isEmpty()) {
                return false;
            }
            // 若同 attempt 出现 seq 跳号缺口，先经 query_range 补洞再推进游标，防止高频推送或 WS limit 截断丢行
            if (hasSameAttemptGap(raw)) {
                try {
                    drainViaQueryRange(meta, computeOverlapHintStartNs());
                } catch (AtengJobException gapErr) {
                    log.debug("Loki WebSocket 跳号补洞查询跳过 [executionId={}]: {}",
                            executionId, extractRootMessage(gapErr));
                }
            }
            return emitOrderedEntries(raw);
        }

        private boolean hasSameAttemptGap(List<ExecutionLogEntry> raw) {
            long minSameAttemptSeq = Long.MAX_VALUE;
            for (ExecutionLogEntry entry : raw) {
                if (executionId.equals(entry.executionId())
                        && entry.attempt() == cursorAttempt
                        && entry.seq() > cursorSeq
                        && entry.seq() < minSameAttemptSeq) {
                    minSameAttemptSeq = entry.seq();
                }
            }
            return minSameAttemptSeq != Long.MAX_VALUE && minSameAttemptSeq > cursorSeq + 1L;
        }

        /**
         * 对增量批次严格按 {@code (attempt ASC, seq ASC)} 去重排序，推进游标并按 {@code tailBatchSize} 分批串行回调。
         */
        private boolean emitOrderedEntries(List<ExecutionLogEntry> raw) {
            TreeMap<LogCursor, ExecutionLogEntry> dedup = new TreeMap<>();
            for (ExecutionLogEntry entry : raw) {
                if (executionId.equals(entry.executionId())
                        && isAfterCursor(entry.attempt(), entry.seq(), cursorAttempt, cursorSeq)) {
                    dedup.putIfAbsent(new LogCursor(entry.attempt(), entry.seq()), entry);
                }
            }
            if (dedup.isEmpty()) {
                return false;
            }
            List<ExecutionLogEntry> sorted = new ArrayList<>(dedup.values());
            int batchSize = config.tailBatchSize();
            for (int start = 0; start < sorted.size() && !subClosed.get(); start += batchSize) {
                int end = Math.min(sorted.size(), start + batchSize);
                List<ExecutionLogEntry> chunk = List.copyOf(sorted.subList(start, end));
                ExecutionLogEntry last = chunk.get(chunk.size() - 1);
                cursorAttempt = last.attempt();
                cursorSeq = last.seq();
                listener.onLogs(chunk);
            }
            return true;
        }

        private void notifyCompleteOnce() {
            if (completedNotified.compareAndSet(false, true)) {
                listener.onComplete();
            }
        }

        private void signalCoordinator() {
            waitLock.lock();
            try {
                wakeupCondition.signalAll();
            } finally {
                waitLock.unlock();
            }
        }

        private void awaitWsWakeupOrTimeout(long timeoutMs) {
            waitLock.lock();
            try {
                if (!subClosed.get() && wsIncomingQueue.isEmpty() && !wsBroken) {
                    wakeupCondition.await(timeoutMs, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException ex) {
                if (subClosed.get()) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                waitLock.unlock();
            }
        }

        /**
         * 基于截止时间的足额等待：仅在 {@code subClosed} 为真或等待期满后返回，
         * 免疫自身关闭 WebSocket 触发的异步信号或虚假唤醒，确保 {@code terminalDrainDelay} 与轮询节流不失效。
         */
        private void awaitPollOrDrainDelay(long timeoutMs) {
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
                    wakeupCondition.awaitNanos(remainingNano);
                }
            } catch (InterruptedException ex) {
                if (subClosed.get()) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                waitLock.unlock();
            }
        }

        private void closeActiveWebSocket() {
            // 先分离监听器静默意图内关闭事件，再原子摘除并释放 WebSocket 连接
            TailWebSocketListener oldListener = activeWsListener.getAndSet(null);
            if (oldListener != null) {
                oldListener.detach();
            }
            WebSocket ws = activeWebSocket.getAndSet(null);
            abortWebSocketQuietly(ws);
        }

        private static void abortWebSocketQuietly(WebSocket ws) {
            if (ws == null) {
                return;
            }
            try {
                if (!ws.isOutputClosed()) {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "closed");
                }
            } catch (Exception ignored) {
                // 发送关闭帧失败时直接 abort 释放底层 socket
            }
            try {
                ws.abort();
            } catch (Exception ignored) {
                // 忽略中止异常
            }
        }

        @Override
        public void close() {
            if (!subClosed.compareAndSet(false, true)) {
                return;
            }
            closeActiveWebSocket();
            signalCoordinator();
            Thread thread = this.coordinatorThread;
            if (thread != null && thread != Thread.currentThread()) {
                thread.interrupt();
                try {
                    thread.join(1_000L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            activeTails.remove(this);
            mode = TailMode.CLOSED;
        }

        /**
         * 纯 JDK {@link WebSocket.Listener}：支持分离防僵尸、多帧文本重组、有界队列背压与零阻塞事件投递。
         */
        private final class TailWebSocketListener implements WebSocket.Listener {

            private final AtomicBoolean detached = new AtomicBoolean(false);
            private StringBuilder frameBuffer = new StringBuilder(1024);
            private boolean frameOverflowed = false;

            void detach() {
                detached.set(true);
            }

            boolean isDetached() {
                return detached.get();
            }

            private boolean inactive() {
                return detached.get() || subClosed.get();
            }

            @Override
            public void onOpen(WebSocket webSocket) {
                if (inactive()) {
                    abortWebSocketQuietly(webSocket);
                    return;
                }
                webSocket.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                if (inactive()) {
                    abortWebSocketQuietly(webSocket);
                    return null;
                }
                if (!frameOverflowed) {
                    if (frameBuffer.length() + data.length() > MAX_WS_FRAME_CHARS) {
                        frameOverflowed = true;
                        frameBuffer = new StringBuilder(1024);
                        wsBrokenReason = "WebSocket 单帧超过安全上限 " + MAX_WS_FRAME_CHARS + " 字符";
                        detach();
                        wsBroken = true;
                        abortWebSocketQuietly(webSocket);
                        signalCoordinator();
                        return null;
                    }
                    frameBuffer.append(data);
                }
                if (last) {
                    String payload = frameBuffer.toString();
                    if (frameBuffer.capacity() > MAX_WS_FRAME_RETAIN_CAPACITY) {
                        frameBuffer = new StringBuilder(1024);
                    } else {
                        frameBuffer.setLength(0);
                    }
                    frameOverflowed = false;
                    try {
                        LokiJsonCodec.ParsedLokiBatch parsed = LokiJsonCodec.parseTailMessage(payload, executionId);
                        if (parsed.maxTsNs() > 0L) {
                            lastSeenTsNs.accumulateAndGet(parsed.maxTsNs(), Math::max);
                        }
                        if (!parsed.entries().isEmpty()) {
                            int pending = wsPendingEntries.addAndGet(parsed.entries().size());
                            if (pending > MAX_WS_PENDING_ENTRIES) {
                                wsPendingEntries.addAndGet(-parsed.entries().size());
                                wsBrokenReason = "WebSocket 待消费队列达到安全上限 " + MAX_WS_PENDING_ENTRIES + "，降级短轮询保护内存";
                                detach();
                                wsBroken = true;
                                abortWebSocketQuietly(webSocket);
                                signalCoordinator();
                                return null;
                            }
                            wsIncomingQueue.addAll(parsed.entries());
                            signalCoordinator();
                        }
                    } catch (Throwable parseErr) {
                        log.debug("忽略无法解析的 Loki WebSocket 帧 [executionId={}]: {}", executionId, parseErr.getMessage());
                    }
                }
                webSocket.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                if (!inactive()) {
                    wsBrokenReason = "WebSocket closed: code=" + statusCode + ", reason=" + reason;
                    wsBroken = true;
                    signalCoordinator();
                }
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                if (!inactive()) {
                    wsBrokenReason = extractRootMessage(error);
                    wsBroken = true;
                    signalCoordinator();
                }
            }
        }
    }

    private static String extractRootMessage(Throwable ex) {
        if (ex == null) {
            return "unknown";
        }
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = root.getMessage();
        return (msg == null || msg.isBlank()) ? root.getClass().getSimpleName() : msg;
    }
}
