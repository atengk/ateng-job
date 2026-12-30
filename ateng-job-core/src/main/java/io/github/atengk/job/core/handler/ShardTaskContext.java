package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.LogLevel;

import java.util.Objects;

/**
 * {@code DynamicSharding} 单个 {@code SHARD_TASK} 分片执行上下文。
 *
 * <p>封装当前分片的 0-based 序号、总片数、所属父汇总执行 ID、反序列化后的强类型分片载荷以及
 * 底层 {@link JobContext}（供记录结构化日志与轮询协作式取消信号）。</p>
 *
 * @param <S> 分片载荷类型
 * @author Ateng
 * @since 2026-12-30
 */
public final class ShardTaskContext<S> {

    private final JobContext jobContext;
    private final String parentExecutionId;
    private final String rootExecutionId;
    private final int shardIndex;
    private final int shardTotal;
    private final S shard;
    private final String rawShardJson;

    public ShardTaskContext(JobContext jobContext,
                            String parentExecutionId,
                            String rootExecutionId,
                            int shardIndex,
                            int shardTotal,
                            S shard,
                            String rawShardJson) {
        this.jobContext = Objects.requireNonNull(jobContext, "jobContext 不能为空");
        this.parentExecutionId = Objects.requireNonNull(parentExecutionId, "parentExecutionId 不能为空");
        this.rootExecutionId = rootExecutionId != null ? rootExecutionId : parentExecutionId;
        if (shardIndex < 0) {
            throw new IllegalArgumentException("shardIndex 不能为负数");
        }
        if (shardTotal < 0) {
            throw new IllegalArgumentException("shardTotal 不能为负数");
        }
        this.shardIndex = shardIndex;
        this.shardTotal = shardTotal;
        this.shard = shard;
        this.rawShardJson = rawShardJson;
    }

    public JobContext jobContext() {
        return jobContext;
    }

    public String executionId() {
        return jobContext.executionId();
    }

    public String parentExecutionId() {
        return parentExecutionId;
    }

    public String rootExecutionId() {
        return rootExecutionId;
    }

    public String tenantId() {
        return jobContext.tenantId();
    }

    public String definitionKey() {
        return jobContext.definitionKey();
    }

    public String workerGroup() {
        return jobContext.workerGroup();
    }

    public int attempt() {
        return jobContext.attempt();
    }

    public int shardIndex() {
        return shardIndex;
    }

    public int shardTotal() {
        return shardTotal;
    }

    /**
     * 返回反序列化后的当前分片强类型载荷，可能为 {@code null}。
     */
    public S shard() {
        return shard;
    }

    /**
     * 返回原始分片入参 JSON 文本，可能为 {@code null}。
     */
    public String rawShardJson() {
        return rawShardJson;
    }

    public boolean isCancelled() {
        return jobContext.isCancelled();
    }

    public JobLogger log() {
        return jobContext.log();
    }

    public void log(LogLevel level, String message) {
        jobContext.log(level, message);
    }
}
