package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.model.ExecutionLogEntry;

import java.util.List;

/**
 * 接缝三：云原生结构化执行日志存储契约（严格脱离执行器本地磁盘）。
 *
 * <p>M1 默认实现为纯 JDBC 裁剪日志表；M2/M3 可按需插拔 Loki、S3/MinIO 或 Elasticsearch 插件。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobLogStore {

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
}
