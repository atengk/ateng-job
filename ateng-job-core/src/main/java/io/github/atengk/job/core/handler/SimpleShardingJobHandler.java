package io.github.atengk.job.core.handler;

import java.util.List;

/**
 * 无顶层入参 DTO 的动态切片便捷抽象基类（类似 {@link SimpleJobHandler}，自动将入参类型绑定为 {@link Void}）。
 *
 * @param <S> 单片载荷类型
 * @author Ateng
 * @since 2026-12-30
 */
public abstract class SimpleShardingJobHandler<S> implements ShardingJobHandler<Void, S> {

    @Override
    public final Class<Void> parameterType() {
        return Void.class;
    }

    @Override
    public final List<S> map(JobContext context, Void params) throws Exception {
        return map(context);
    }

    /**
     * 无顶层入参的动态拆片入口。
     *
     * @param context {@code SHARD_MAP} 执行上下文
     * @return 有序分片载荷列表，返回空列表或 {@code null} 视为合法 0 分片空作业
     * @throws Exception 拆片异常
     */
    protected abstract List<S> map(JobContext context) throws Exception;
}
