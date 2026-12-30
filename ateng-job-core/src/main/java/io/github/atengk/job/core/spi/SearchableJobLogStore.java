package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.model.LogSearchHit;
import io.github.atengk.job.core.model.LogSearchQuery;
import io.github.atengk.job.core.model.PageResult;

/**
 * 接缝三可选能力扩展：支持跨 {@code JobExecution} 全局全文检索的 {@link JobLogStore} 子接口。
 *
 * <p>由具备原生全文/列存检索能力的外部日志插件（如 {@code ateng-job-plugin-log-es} 与
 * {@code ateng-job-plugin-log-clickhouse}）实现；控制面通过检测运行时是否装配本接口向
 * {@code /bootstrap} 下发 {@code capabilities.logSearch} 能力标志，实现前端检索入口动态显隐。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public interface SearchableJobLogStore extends JobLogStore {

    /**
     * 按租户、关键词、定义键、工作组数据域、日志级别与时间范围执行跨执行全文日志分页检索。
     *
     * <p>实现方必须严格执行 {@link LogSearchQuery#tenantId()} 与 {@link LogSearchQuery#allowedWorkerGroups()}
     * 过滤，防止跨租户或跨工作组日志越权泄露。</p>
     *
     * @param query 检索查询条件（不能为空）
     * @return 标准分页命中结果
     */
    PageResult<LogSearchHit> search(LogSearchQuery query);
}
