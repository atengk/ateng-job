package io.github.atengk.job.engine;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.spi.JobLogStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * 单次 {@code JobExecution} 尝试的线程安全结构化日志攒批缓冲区与软上限短路护栏。
 *
 * <p>核心并发与顺序契约：</p>
 * <ol>
 *   <li>严格保持锁序 {@code flushLock -> bufferLock}，绝不持 {@code bufferLock} 获取 {@code flushLock}；</li>
 *   <li>{@code bufferLock} 仅保护轻量内存追加与递增 {@code seq}，缩短业务线程临界区；</li>
 *   <li>{@code flushLock} 串行化单次尝试的落盘调用，确保批次严格按 {@code seq} 升序提交，
 *       避免实时尾随游标（{@code seq > afterSeq}）跳过晚到低序号日志；</li>
 *   <li>超过 {@code maxLines} 软上限后仅追加唯一一条 {@link LogLevel#SYSTEM} 截断提示，
 *       随后通过无锁 {@code truncatedFlag} 以 O(1) 丢弃后续写入；刷盘临时失败时将批次插回队头重试
 *       （受内存上限保护），配合存储层幂等去重保障零丢批且不触发 OOM。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-27
 */
final class ExecutionLogBuffer {

    private static final Logger log = LoggerFactory.getLogger(ExecutionLogBuffer.class);

    private final String executionId;
    private final int attempt;
    private final String tenantId;
    private final Clock clock;
    private final int batchSize;
    private final int maxLines;
    private final int maxRetainedPending;
    private final Predicate<List<ExecutionLogEntry>> flusher;

    private final ReentrantLock bufferLock = new ReentrantLock();
    private final ReentrantLock flushLock = new ReentrantLock();
    private final AtomicBoolean truncatedFlag = new AtomicBoolean(false);

    private List<ExecutionLogEntry> pending;
    private long nextSeq = 0L;
    private int acceptedBusinessLines = 0;

    ExecutionLogBuffer(String executionId,
                       int attempt,
                       String tenantId,
                       Clock clock,
                       int batchSize,
                       int maxLines,
                       Predicate<List<ExecutionLogEntry>> flusher) {
        this.executionId = Objects.requireNonNull(executionId, "executionId 不能为空");
        this.attempt = attempt;
        this.tenantId = Objects.requireNonNull(tenantId, "tenantId 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize 必须大于 0");
        }
        if (maxLines <= 0) {
            throw new IllegalArgumentException("maxLines 必须大于 0");
        }
        this.batchSize = batchSize;
        this.maxLines = maxLines;
        this.maxRetainedPending = Math.max(batchSize * 8, 2000);
        this.flusher = Objects.requireNonNull(flusher, "flusher 不能为空");
        this.pending = new ArrayList<>(Math.min(batchSize, 64));
    }

    /**
     * 追加一条业务日志；达到批阈值或触发截断提示时尝试在锁外非阻塞触发刷盘。
     *
     * @param level   日志级别（{@link LogLevel#SYSTEM} 为保留级别，业务传入时自动规范化为 {@link LogLevel#INFO}）
     * @param message 日志正文
     * @return 当本条业务日志未触达软上限且已被接纳时返回 {@code true}，超限截断或为空时返回 {@code false}
     */
    boolean append(LogLevel level, String message) {
        if (message == null || truncatedFlag.get()) {
            return false;
        }
        boolean accepted = false;
        boolean shouldFlush = false;
        bufferLock.lock();
        try {
            if (truncatedFlag.get()) {
                return false;
            }
            if (acceptedBusinessLines >= maxLines) {
                truncatedFlag.set(true);
                long seq = ++nextSeq;
                pending.add(new ExecutionLogEntry(
                        executionId,
                        attempt,
                        seq,
                        tenantId,
                        LogLevel.SYSTEM,
                        clock.millis(),
                        JobLogStore.formatTruncationNotice(maxLines)
                ));
                shouldFlush = true;
            } else {
                accepted = true;
                acceptedBusinessLines++;
                long seq = ++nextSeq;
                // 双重防线：业务侧不允许伪造 SYSTEM 保留级别
                LogLevel effective = (level == null || level == LogLevel.SYSTEM) ? LogLevel.INFO : level;
                pending.add(new ExecutionLogEntry(
                        executionId,
                        attempt,
                        seq,
                        tenantId,
                        effective,
                        clock.millis(),
                        message
                ));
                if (pending.size() >= batchSize) {
                    shouldFlush = true;
                }
            }
        } finally {
            bufferLock.unlock();
        }
        if (shouldFlush) {
            tryFlush();
        }
        return accepted;
    }

    /**
     * 尝试立即刷写缓冲区；若已有线程正在刷盘则直接返回，由持锁线程顺带排空。
     */
    void tryFlush() {
        if (!flushLock.tryLock()) {
            return;
        }
        try {
            drainAndFlushLocked();
        } finally {
            flushLock.unlock();
        }
    }

    /**
     * 阻塞等待刷盘锁并将当前缓冲区中尚未刷出的日志按严格 {@code seq} 顺序分块刷至下游传输接缝。
     */
    void flush() {
        flushLock.lock();
        try {
            drainAndFlushLocked();
        } finally {
            flushLock.unlock();
        }
    }

    private void drainAndFlushLocked() {
        while (true) {
            List<ExecutionLogEntry> batch;
            bufferLock.lock();
            try {
                if (pending.isEmpty()) {
                    return;
                }
                if (pending.size() <= batchSize) {
                    batch = pending;
                    pending = new ArrayList<>(Math.min(batchSize, 64));
                } else {
                    batch = new ArrayList<>(pending.subList(0, batchSize));
                    List<ExecutionLogEntry> remaining = new ArrayList<>(pending.size() - batchSize);
                    remaining.addAll(pending.subList(batchSize, pending.size()));
                    pending = remaining;
                }
            } finally {
                bufferLock.unlock();
            }

            if (!flusher.test(batch)) {
                requeueFailedBatch(batch);
                return;
            }
        }
    }

    private void requeueFailedBatch(List<ExecutionLogEntry> failedBatch) {
        bufferLock.lock();
        try {
            int combinedSize = failedBatch.size() + pending.size();
            if (combinedSize <= maxRetainedPending) {
                List<ExecutionLogEntry> merged = new ArrayList<>(combinedSize);
                merged.addAll(failedBatch);
                merged.addAll(pending);
                pending = merged;
                return;
            }
            // 持久下游故障保护：仅保留不超过 maxRetainedPending 的最新待刷日志并丢弃最早溢出部分
            int overflow = combinedSize - maxRetainedPending;
            List<ExecutionLogEntry> merged = new ArrayList<>(maxRetainedPending);
            if (overflow < failedBatch.size()) {
                merged.addAll(failedBatch.subList(overflow, failedBatch.size()));
                merged.addAll(pending);
            } else {
                int pendingSkip = Math.min(pending.size(), overflow - failedBatch.size());
                merged.addAll(pending.subList(pendingSkip, pending.size()));
            }
            pending = merged;
            log.warn("ateng-job 日志缓冲区回填超出上限，已丢弃最旧溢出条目防 OOM: executionId={}, attempt={}, dropped={}",
                    executionId, attempt, overflow);
        } finally {
            bufferLock.unlock();
        }
    }
}
