package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.JobExecution;

import java.util.Optional;

/**
 * {@code JobExecution} 热冷双表入队与查询存储接口。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobExecutionStore {

    /**
     * 同事务写入活跃热表与全量冷表（先热后冷）。
     *
     * @param execution 初始 {@code PENDING} 态执行实例
     * @return 实际入队的执行实例 ID
     */
    String enqueue(JobExecution execution);

    /**
     * 从冷表按 ID 查询执行实例全景快照。
     *
     * @param executionId 执行实例 ID
     * @return 命中时返回实例快照
     */
    Optional<JobExecution> findById(String executionId);

    /**
     * 判断执行实例是否仍驻留在活跃热表（{@code ateng_job_execution_active}）。
     *
     * @param executionId 执行实例 ID
     * @return 热表存在对应行返回 {@code true}
     */
    boolean isActive(String executionId);
}
