package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.JobResult;

/**
 * 无参 {@code JobHandler} 的便捷子接口。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface SimpleJobHandler extends JobHandler<Void> {

    @Override
    default Class<Void> parameterType() {
        return Void.class;
    }

    @Override
    default JobResult execute(JobContext context, Void params) throws Exception {
        return execute(context);
    }

    /**
     * 执行无参任务逻辑。
     *
     * @param context 本次执行上下文
     * @return 执行结果，返回 {@code null} 等同 {@link JobResult#ok()}
     * @throws Exception 执行异常
     */
    JobResult execute(JobContext context) throws Exception;
}
