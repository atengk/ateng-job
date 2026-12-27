package io.github.atengk.job.core.client;

import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecution;

import java.util.List;
import java.util.Optional;

/**
 * 面向业务代码与测试接缝 1 的 {@code ateng-job} 客户端门面接口。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobClient {

    /**
     * 提交一次任务执行并返回生成的 {@code executionId}。
     *
     * @param request 入队请求
     * @return 新建执行实例的 UUIDv7 ID
     */
    String enqueue(EnqueueRequest request);

    /**
     * 按执行实例 ID 查询不可变冷表状态与结果快照。
     *
     * @param executionId 执行实例 ID
     * @return 命中时返回执行快照
     */
    Optional<JobExecution> findExecution(String executionId);

    /**
     * 判断指定执行实例是否仍处于活跃热表（尚未终态清理）。
     *
     * @param executionId 执行实例 ID
     * @return 仍驻留热表时返回 {@code true}
     */
    boolean isExecutionActive(String executionId);

    /**
     * 按游标查询某次尝试的结构化执行日志。
     *
     * @param executionId 执行实例 ID
     * @param attempt     1-based 尝试序号
     * @param afterSeq    游标序号（仅返回 {@code seq > afterSeq} 的记录）
     * @param limit       返回上限
     * @return 日志列表
     */
    List<ExecutionLogEntry> queryLogs(String executionId, int attempt, long afterSeq, int limit);
}
