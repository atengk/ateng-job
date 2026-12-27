package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;

import java.util.List;

/**
 * 接缝三：云原生结构化执行日志存储契约（严格脱离执行器本地磁盘）。
 *
 * <p>M1 默认实现为纯 JDBC 裁剪日志表（内置单次执行 50,000 行软上限裁剪护栏）；
 * M2/M3 可按需插拔 Loki、S3/MinIO 或 Elasticsearch 插件。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobLogStore {

    /**
     * 单次 {@code JobExecution} 默认允许持久化的业务日志行数软上限（不含最终追加的 1 条 {@code SYSTEM} 截断提示）。
     */
    int DEFAULT_MAX_LINES_PER_EXECUTION = 50_000;

    /**
     * 日志超限截断提示消息的稳定前缀（不含 SQL {@code LIKE} 通配符，便于跨数据库精准识别去重）。
     */
    String TRUNCATION_NOTICE_PREFIX = "[ateng-job] LOG-TRUNCATED:";

    /**
     * 构造标准的 {@link LogLevel#SYSTEM} 级日志截断提示文本。
     *
     * @param maxLines 单次执行日志软上限
     * @return 截断提示正文
     */
    static String formatTruncationNotice(int maxLines) {
        return TRUNCATION_NOTICE_PREFIX + " 单次执行日志已超过 " + maxLines + " 行软上限，后续日志已被自动截断";
    }

    /**
     * 判断给定日志条目是否为引擎或存储层生成的软上限截断提示。
     *
     * @param entry 日志条目
     * @return 属于截断提示返回 {@code true}
     */
    static boolean isTruncationNotice(ExecutionLogEntry entry) {
        return entry != null
                && entry.level() == LogLevel.SYSTEM
                && entry.message() != null
                && entry.message().startsWith(TRUNCATION_NOTICE_PREFIX);
    }

    /**
     * 批量追加结构化执行日志。
     *
     * @param entries 待持久化日志列表
     */
    void appendBatch(List<ExecutionLogEntry> entries);

    /**
     * 按 {@code (executionId, attempt, seq)} 游标增量查询日志。
     *
     * @param executionId 执行实例 ID
     * @param attempt     1-based 尝试序号
     * @param afterSeq    游标序号（仅返回 {@code seq > afterSeq} 的条目）
     * @param limit       单页返回条数上限
     * @return 按 {@code seq} 升序排列的日志条目列表
     */
    List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit);

    /**
     * 按 {@code (lastAttempt, lastSeq)} 游标发起实时日志尾随订阅（支撑 SSE 实时日志流与断线续传）。
     *
     * <p>持续按 {@code (attempt ASC, seq ASC)} 增量拉取新日志回调 {@link LogTailListener#onLogs(List)}，
     * 并在目标 {@code JobExecution} 进入终态且剩余日志全部刷完排空后回调 {@link LogTailListener#onComplete()} 并正常退出。
     * 调用返回的 {@link AutoCloseable#close()} 可随时取消订阅。</p>
     *
     * @param executionId 执行实例 ID
     * @param lastAttempt 断点尝试序号（0 或 1 表示从首次尝试起）
     * @param lastSeq     断点行序号（0 表示从该尝试第 1 条起，与 SSE {@code Last-Event-ID} 对齐）
     * @param listener    尾随事件回调监听器
     * @return 用于主动取消尾随订阅的句柄
     */
    default AutoCloseable tail(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
        throw new UnsupportedOperationException("当前 JobLogStore 实现未提供实时尾随订阅能力");
    }
}
