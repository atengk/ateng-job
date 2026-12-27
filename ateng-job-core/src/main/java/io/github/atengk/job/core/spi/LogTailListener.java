package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.model.ExecutionLogEntry;

import java.util.List;

/**
 * {@link JobLogStore#tail(String, int, long, LogTailListener)} 实时日志尾随订阅回调接口。
 *
 * <p>同一订阅内的所有回调均按严格串行顺序触发：增量批次严格按 {@code (attempt ASC, seq ASC)} 投递；
 * 目标 {@code JobExecution} 进入终态且剩余日志排空后触发 {@link #onComplete()}。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@FunctionalInterface
public interface LogTailListener {

    /**
     * 收到新一批结构化日志条目（列表非空且按 {@code (attempt ASC, seq ASC)} 升序排列）。
     *
     * @param entries 新到达的日志条目列表
     */
    void onLogs(List<ExecutionLogEntry> entries);

    /**
     * 目标执行已进入终态且所有已落盘日志全部排空后回调（仅调用一次）。
     */
    default void onComplete() {
    }

    /**
     * 尾随订阅过程中发生不可恢复异常时回调。
     *
     * @param error 异常原因
     */
    default void onError(Throwable error) {
    }
}
