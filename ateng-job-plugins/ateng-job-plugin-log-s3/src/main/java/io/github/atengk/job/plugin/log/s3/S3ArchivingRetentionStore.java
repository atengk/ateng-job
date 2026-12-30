package io.github.atengk.job.plugin.log.s3;

import io.github.atengk.job.core.model.WorkflowRunCleanupBatch;
import io.github.atengk.job.core.store.RetentionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 嵌入调度节点周期 Retention 巡检节拍的多副本宕机兜底补归 {@link RetentionStore} 装饰器。
 *
 * <p>在每轮清理超期终态执行与过期热表日志之前，先循环分批执行 {@link S3JobLogStore#archivePendingTerminalExecutions()}
 * 直至待补归终态队列排空（设单轮批次数上限防止阻塞调度线程）；零新增归档状态表、节点中途崩溃零漏归。
 * 若本轮存在任意 S3 补归失败、积压尚未排空、或仍有处于宽限期未完成归档的终态热表日志，则保护性暂缓物理删表，
 * 杜绝未归档日志或关联执行元数据被提前误删。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class S3ArchivingRetentionStore implements RetentionStore {

    private static final Logger log = LoggerFactory.getLogger(S3ArchivingRetentionStore.class);
    private static final int MAX_SWEEP_BATCHES_PER_RETENTION = 20;

    private final S3JobLogStore logStore;
    private final Supplier<RetentionStore> delegateSupplier;
    private final ReentrantLock initLock = new ReentrantLock();
    private volatile RetentionStore resolvedDelegate;

    public S3ArchivingRetentionStore(S3JobLogStore logStore, RetentionStore delegate) {
        this(logStore, () -> Objects.requireNonNull(delegate, "delegate 不能为空"));
    }

    public S3ArchivingRetentionStore(S3JobLogStore logStore, Supplier<RetentionStore> delegateSupplier) {
        this.logStore = Objects.requireNonNull(logStore, "logStore 不能为空");
        this.delegateSupplier = Objects.requireNonNull(delegateSupplier, "delegateSupplier 不能为空");
    }

    private RetentionStore delegate() {
        RetentionStore existing = this.resolvedDelegate;
        if (existing != null) {
            return existing;
        }
        initLock.lock();
        try {
            if (this.resolvedDelegate != null) {
                return this.resolvedDelegate;
            }
            RetentionStore created = Objects.requireNonNull(delegateSupplier.get(), "底层 RetentionStore 不能为空");
            this.resolvedDelegate = created;
            return created;
        } finally {
            initLock.unlock();
        }
    }

    @Override
    public int deleteExpiredTerminalExecutions(long finishedBeforeMs, int batchSize) {
        // 1. 删除超期冷表执行元数据前必须先将待补归队列排空，且严禁删除仍存在未归档热表日志的终态执行
        if (!drainPendingArchivesAndVerifySafe(finishedBeforeMs, false)) {
            return 0;
        }
        return delegate().deleteExpiredTerminalExecutions(finishedBeforeMs, batchSize);
    }

    @Override
    public int deleteExpiredLogs(long loggedBeforeMs, int batchSize) {
        // 2. 删除过期热表日志前必须先排空待补归队列，且存在任意尚处宽限期未归档的终态热表日志时绝不提前误删
        if (!drainPendingArchivesAndVerifySafe(Long.MAX_VALUE, true)) {
            return 0;
        }
        return delegate().deleteExpiredLogs(loggedBeforeMs, batchSize);
    }

    @Override
    public int deleteExpiredOfflineWorkerNodes(long lastHeartbeatBeforeMs, int batchSize) {
        return delegate().deleteExpiredOfflineWorkerNodes(lastHeartbeatBeforeMs, batchSize);
    }

    @Override
    public int deleteExcessDefinitionRevisions(int maxRevisionsPerDefinition, int batchSize) {
        return delegate().deleteExcessDefinitionRevisions(maxRevisionsPerDefinition, batchSize);
    }

    @Override
    public WorkflowRunCleanupBatch deleteExpiredTerminalWorkflowRuns(long finishedBeforeMs, int batchSize) {
        return delegate().deleteExpiredTerminalWorkflowRuns(finishedBeforeMs, batchSize);
    }

    @Override
    public int deleteExcessWorkflowRevisions(int maxRevisionsPerWorkflow, int batchSize) {
        return delegate().deleteExcessWorkflowRevisions(maxRevisionsPerWorkflow, batchSize);
    }

    /**
     * 循环分批执行兜底补归直至排空或触及单轮批次上限，返回 {@code true} 仅当确认可安全放行物理删除。
     */
    private boolean drainPendingArchivesAndVerifySafe(long finishedCutoffMs, boolean checkAllTerminalResidual) {
        try {
            for (int batch = 0; batch < MAX_SWEEP_BATCHES_PER_RETENTION; batch++) {
                S3JobLogStore.ArchiveSweepResult sweep = logStore.archivePendingTerminalExecutions();
                if (sweep.failedExecutions() > 0) {
                    log.warn("本轮 S3 兜底补归存在 {} 条失败，暂缓执行关联物理清理以保护待归档日志",
                            sweep.failedExecutions());
                    return false;
                }
                if (!sweep.hasMorePending()) {
                    break;
                }
                if (batch + 1 == MAX_SWEEP_BATCHES_PER_RETENTION) {
                    log.warn("本轮 S3 兜底补归达到单轮最大批次数上限 {} 且仍有积压，暂缓执行物理清理待下轮继续补归",
                            MAX_SWEEP_BATCHES_PER_RETENTION);
                    return false;
                }
            }
            // 二次安全防线：检查是否仍有处于宽限期或待归档的终态执行关联残余热行，防止提前物理删除
            boolean residualExists = checkAllTerminalResidual
                    ? logStore.hasAnyUnarchivedTerminalLogs()
                    : logStore.hasUnarchivedTerminalLogsFinishedBefore(finishedCutoffMs);
            if (residualExists) {
                log.debug("检测到仍有处于归档宽限期或待归档的终态热表日志，暂缓本轮物理删表");
                return false;
            }
            return true;
        } catch (Exception ex) {
            log.warn("周期 Retention 触发 S3 兜底补归异常，已保护性跳过本轮关联清理待下轮重试: {}", ex.getMessage());
            return false;
        }
    }
}
