package io.github.atengk.job.core.client;

import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.RerunJobRequest;
import io.github.atengk.job.core.model.ResumeShardingRequest;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;
import io.github.atengk.job.core.model.ShardExecutionPage;
import io.github.atengk.job.core.model.ShardExecutionQuery;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.UpdateExclusionCalendarRequest;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.spi.LogTailListener;

import java.time.ZoneId;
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
     * 提交一次任务执行并返回生成的 {@code executionId}；
     * 若命中活跃 {@code bizKey} 且采用 {@code IGNORE_EXISTING}，返回已有活跃实例 ID。
     *
     * @param request 入队请求
     * @return 新建或命中的执行实例 UUIDv7 ID
     */
    String enqueue(EnqueueRequest request);

    /**
     * 按租户域、定义键与活跃 {@code bizKey} 原子取消任务。
     *
     * @param tenantId      租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
     * @param definitionKey 定义键
     * @param bizKey        业务幂等键
     * @return 取消结果分类
     */
    CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey);

    /**
     * 在缺省租户域下按定义键与活跃 {@code bizKey} 原子取消任务。
     *
     * @param definitionKey 定义键
     * @param bizKey        业务幂等键
     * @return 取消结果分类
     */
    default CancelResult cancelByBizKey(String definitionKey, String bizKey) {
        return cancelByBizKey(TenantScope.DEFAULT_ID, definitionKey, bizKey);
    }

    /**
     * 按执行实例 ID 原子取消活跃任务。
     *
     * @param executionId 执行实例 ID
     * @return 取消结果分类
     */
    default CancelResult cancelById(String executionId) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 cancelById");
    }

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

    /**
     * 按断点游标 {@code (lastAttempt, lastSeq)} 实时尾随订阅执行日志流。
     *
     * @param executionId 执行实例 ID
     * @param lastAttempt 断点尝试序号
     * @param lastSeq     断点行序号
     * @param listener    尾随回调监听器
     * @return 用于取消订阅的句柄
     */
    default AutoCloseable tailLogs(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
        throw new UnsupportedOperationException("当前 JobClient 未启用实时日志尾随");
    }

    /**
     * 按租户域与定义键查询持久化 {@code JobDefinition}。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @return 命中时返回定义快照
     */
    Optional<JobDefinition> findDefinition(String tenantId, String definitionKey);

    /**
     * 在缺省租户域下按定义键查询持久化 {@code JobDefinition}。
     *
     * @param definitionKey 定义键
     * @return 命中时返回定义快照
     */
    default Optional<JobDefinition> findDefinition(String definitionKey) {
        return findDefinition(TenantScope.DEFAULT_ID, definitionKey);
    }

    /**
     * 动态新建受管 {@code JobDefinition}（缺省建档来源为 {@code DefinitionSource.API}）。
     *
     * @param request 新建定义请求
     * @return 已落库的定义快照
     */
    default JobDefinition createDefinition(CreateJobDefinitionRequest request) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 createDefinition");
    }

    /**
     * 基于乐观锁版本更新受管 {@code JobDefinition}；版本冲突时显式抛出异常。
     *
     * @param request 更新定义请求
     * @return 更新后的最新定义快照
     */
    default JobDefinition updateDefinition(UpdateJobDefinitionRequest request) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 updateDefinition");
    }

    /**
     * 幂等新建或更新受管 {@code JobDefinition}：不存在时建档，已存在时基于最新乐观锁版本更新受管配置。
     *
     * @param request 目标定义配置
     * @return 生效后的定义快照
     */
    default JobDefinition saveOrUpdateDefinition(CreateJobDefinitionRequest request) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 saveOrUpdateDefinition");
    }

    /**
     * 启用指定 {@code JobDefinition} 并立即重算下次触发时刻。
     *
     * @param tenantId      租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
     * @param definitionKey 定义键
     * @param updatedBy     操作人标识，可为空
     * @return 启用后的最新定义快照
     */
    default JobDefinition enableDefinition(String tenantId, String definitionKey, String updatedBy) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 enableDefinition");
    }

    /**
     * 启用指定租户下的 {@code JobDefinition}。
     */
    default JobDefinition enableDefinition(String tenantId, String definitionKey) {
        return enableDefinition(tenantId, definitionKey, null);
    }

    /**
     * 启用缺省租户域下的 {@code JobDefinition}。
     */
    default JobDefinition enableDefinition(String definitionKey) {
        return enableDefinition(TenantScope.DEFAULT_ID, definitionKey, null);
    }

    /**
     * 启用指定 {@code JobDefinition} 并立即重算下次触发时刻（可选记录变更原因）。
     */
    default JobDefinition enableDefinition(String tenantId, String definitionKey, String updatedBy, String reason) {
        return enableDefinition(tenantId, definitionKey, updatedBy);
    }

    /**
     * 停用指定 {@code JobDefinition} 并清空下次触发时刻。
     *
     * @param tenantId      租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
     * @param definitionKey 定义键
     * @param updatedBy     操作人标识，可为空
     * @return 停用后的最新定义快照
     */
    default JobDefinition disableDefinition(String tenantId, String definitionKey, String updatedBy) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 disableDefinition");
    }

    /**
     * 停用指定租户下的 {@code JobDefinition}。
     */
    default JobDefinition disableDefinition(String tenantId, String definitionKey) {
        return disableDefinition(tenantId, definitionKey, null);
    }

    /**
     * 停用缺省租户域下的 {@code JobDefinition}。
     */
    default JobDefinition disableDefinition(String definitionKey) {
        return disableDefinition(TenantScope.DEFAULT_ID, definitionKey, null);
    }

    /**
     * 停用指定 {@code JobDefinition} 并清空下次触发时刻（可选记录变更原因）。
     */
    default JobDefinition disableDefinition(String tenantId, String definitionKey, String updatedBy, String reason) {
        return disableDefinition(tenantId, definitionKey, updatedBy);
    }

    /**
     * 分页查询指定 {@code JobDefinition} 的 {@link DefinitionRevision} 变更历史（按 {@code revision_no DESC} 倒序）。
     *
     * @param tenantId      租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
     * @param definitionKey 定义键
     * @param action        可选变更动作过滤
     * @param page          1-based 页码
     * @param size          每页条数
     * @return 分页修订列表
     */
    default PageResult<DefinitionRevision> queryDefinitionRevisions(String tenantId,
                                                                    String definitionKey,
                                                                    DefinitionRevisionAction action,
                                                                    int page,
                                                                    int size) {
        return PageResult.empty(page <= 0 ? 1 : page, size <= 0 ? 20 : size);
    }

    /**
     * 在缺省租户域下分页查询指定 {@code JobDefinition} 的 {@link DefinitionRevision} 变更历史。
     */
    default PageResult<DefinitionRevision> queryDefinitionRevisions(String definitionKey, int page, int size) {
        return queryDefinitionRevisions(TenantScope.DEFAULT_ID, definitionKey, null, page, size);
    }

    /**
     * 按版本号精确查询指定 {@code JobDefinition} 的单条 {@link DefinitionRevision}。
     */
    default Optional<DefinitionRevision> findDefinitionRevision(String tenantId,
                                                                String definitionKey,
                                                                long revisionNo) {
        return Optional.empty();
    }

    /**
     * 在缺省租户域下按版本号查询单条 {@link DefinitionRevision}。
     */
    default Optional<DefinitionRevision> findDefinitionRevision(String definitionKey, long revisionNo) {
        return findDefinitionRevision(TenantScope.DEFAULT_ID, definitionKey, revisionNo);
    }

    /**
     * 列出指定 {@code JobDefinition} 的全部 {@link DefinitionRevision}（按 {@code revision_no ASC} 升序）。
     */
    default List<DefinitionRevision> listDefinitionRevisions(String tenantId, String definitionKey) {
        return List.of();
    }

    /**
     * 在缺省租户域下列出指定 {@code JobDefinition} 的全部 {@link DefinitionRevision}。
     */
    default List<DefinitionRevision> listDefinitionRevisions(String definitionKey) {
        return listDefinitionRevisions(TenantScope.DEFAULT_ID, definitionKey);
    }

    /**
     * 基于乐观锁将 {@code JobDefinition} 追加式回滚至历史版本 {@code R}，并联动重算 {@code next_fire_at}。
     *
     * @param request 回滚请求
     * @return 回滚后的最新定义与追加的 {@code ROLLBACK} 修订记录
     */
    default RollbackDefinitionResult rollbackDefinition(RollbackJobDefinitionRequest request) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 rollbackDefinition");
    }

    /**
     * 原子删除无活跃执行实例的 {@code JobDefinition}；若存在活跃执行则显式失败。
     *
     * @param tenantId      租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
     * @param definitionKey 定义键
     */
    default void deleteDefinition(String tenantId, String definitionKey) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 deleteDefinition");
    }

    /**
     * 在缺省租户域下原子删除无活跃执行实例的 {@code JobDefinition}。
     *
     * @param definitionKey 定义键
     */
    default void deleteDefinition(String definitionKey) {
        deleteDefinition(TenantScope.DEFAULT_ID, definitionKey);
    }

    /**
     * 手动触发一次 {@code JobDefinition} 并返回新落库的 {@code JobExecution} 快照。
     *
     * @param request 触发请求
     * @return 新建或命中的执行实例快照
     */
    default JobExecution triggerDefinition(TriggerJobRequest request) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 triggerDefinition");
    }

    /**
     * 在缺省租户域下立即手动触发指定 {@code JobDefinition}。
     *
     * @param definitionKey 定义键
     * @return 执行实例快照
     */
    default JobExecution triggerDefinition(String definitionKey) {
        return triggerDefinition(TriggerJobRequest.builder(definitionKey).build());
    }

    /**
     * 在缺省租户域下携带自定义入参立即手动触发指定 {@code JobDefinition}。
     *
     * @param definitionKey 定义键
     * @param params        任务入参对象，可为空
     * @return 执行实例快照
     */
    default JobExecution triggerDefinition(String definitionKey, Object params) {
        return triggerDefinition(TriggerJobRequest.builder(definitionKey).params(params).build());
    }

    /**
     * 人工重跑指定 {@code JobExecution} 并派生全新不可变执行实例（严禁修改原实例）。
     *
     * @param request 重跑请求
     * @return 新派生的执行实例快照
     */
    default JobExecution rerunExecution(RerunJobRequest request) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 rerunExecution");
    }

    /**
     * 沿用原入参快照立即重跑指定 {@code JobExecution}。
     *
     * @param executionId 原执行实例 ID
     * @return 新派生的执行实例快照
     */
    default JobExecution rerunExecution(String executionId) {
        return rerunExecution(RerunJobRequest.builder(executionId).build());
    }

    /**
     * 面向终态（{@code FAILED} / {@code CANCELLED}）动态切片父汇总实例（{@code SHARD_PARENT}）执行
     * 不可变派生式「续跑失败分片」。
     *
     * <p>严禁修改原父实例与原分片终态：创建 1 条全新 {@code SHARD_PARENT}（记录
     * {@code resumedFromExecutionId}），跳过 {@code SHARD_MAP}，继承原父实例全部已 {@code SUCCEEDED}
     * 分片的 {@code output_json} 快照，仅对原失败/取消分片派发新 {@code SHARD_TASK}，全部成功后自动触发
     * {@code SHARD_REDUCE} 收口。</p>
     *
     * @param request 失败分片续跑请求
     * @return 新派生的不可变父汇总 {@code JobExecution} 快照
     */
    default JobExecution resumeShardingExecution(ResumeShardingRequest request) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 resumeShardingExecution");
    }

    /**
     * 立即对指定终态动态切片父汇总实例执行不可变「续跑失败分片」。
     *
     * @param parentExecutionId 原终态动态切片父汇总实例 ID
     * @return 新派生的不可变父汇总 {@code JobExecution} 快照
     */
    default JobExecution resumeShardingExecution(String parentExecutionId) {
        return resumeShardingExecution(ResumeShardingRequest.builder(parentExecutionId).build());
    }

    /**
     * 分页并可选按状态筛选查询指定动态切片父汇总实例（{@code SHARD_PARENT}）的子分片清单及实时聚合进度统计。
     *
     * @param query 分片分页筛选查询条件
     * @return 实时聚合进度统计与分页分片列表
     */
    default ShardExecutionPage findShardExecutions(ShardExecutionQuery query) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 findShardExecutions");
    }

    /**
     * 在不按状态过滤的前提下分页查询指定动态切片父汇总实例的子分片清单及实时进度统计。
     *
     * @param parentExecutionId 父汇总执行实例 ID
     * @param page              1-based 页码
     * @param size              每页条数
     * @return 实时聚合进度统计与分页分片列表
     */
    default ShardExecutionPage findShardExecutions(String parentExecutionId, int page, int size) {
        return findShardExecutions(ShardExecutionQuery.of(parentExecutionId, page, size));
    }

    /**
     * 按指定 IANA 时区预演 6 位 Cron 表达式未来 {@code count} 次触发时刻。
     *
     * @param expression 6 位 Cron 表达式
     * @param zoneId     目标时区，为空时默认 {@code UTC}
     * @param count      预演次数（1..50）
     * @param fromMs     基准 UTC 毫秒时间戳，为空时取引擎当前时钟
     * @return 预演结果
     */
    default CronPreviewResult previewCron(String expression, ZoneId zoneId, int count, Long fromMs) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 previewCron");
    }

    /**
     * 基于引擎当前时钟按指定时区预演 6 位 Cron 表达式未来 {@code count} 次触发时刻。
     */
    default CronPreviewResult previewCron(String expression, ZoneId zoneId, int count) {
        return previewCron(expression, zoneId, count, null);
    }

    /**
     * 基于引擎当前时钟按默认 {@code UTC} 时区预演 6 位 Cron 表达式未来 {@code count} 次触发时刻。
     */
    default CronPreviewResult previewCron(String expression, int count) {
        return previewCron(expression, ZoneId.of("UTC"), count, null);
    }

    /**
     * 按字符串 IANA 时区 ID 预演 6 位 Cron 表达式未来 {@code count} 次触发时刻。
     *
     * @param expression 6 位 Cron 表达式
     * @param zoneId     IANA 时区字符串，为空时默认 {@code UTC}
     * @param count      预演次数（1..50）
     * @param fromMs     基准 UTC 毫秒时间戳，为空时取引擎当前时钟
     * @return 预演结果
     */
    default CronPreviewResult previewCron(String expression, String zoneId, int count, Long fromMs) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 previewCron");
    }

    /**
     * 按字符串 IANA 时区 ID 与可选排除日历预演 6 位 Cron 表达式未来 {@code count} 次触发时刻
     * （解析 {@code calendarKey} 时租户域优先于 {@code global}）。
     *
     * @param tenantId    租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
     * @param expression  6 位 Cron 表达式
     * @param zoneId      IANA 时区字符串，为空时默认 {@code UTC}
     * @param count       预演次数（1..50）
     * @param fromMs      基准 UTC 毫秒时间戳，为空时取引擎当前时钟
     * @param calendarKey 可选排除日历业务键
     * @return 预演结果
     */
    default CronPreviewResult previewCron(String tenantId,
                                          String expression,
                                          String zoneId,
                                          int count,
                                          Long fromMs,
                                          String calendarKey) {
        throw new UnsupportedOperationException("当前 JobClient 未实现带排除日历的 previewCron");
    }

    /**
     * 创建受管 {@link ExclusionCalendar} 业务排除日历；若已有定义预先绑定该键则自动重算下次触发时刻。
     */
    default ExclusionCalendar createCalendar(CreateExclusionCalendarRequest request) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 createCalendar");
    }

    /**
     * 基于乐观锁版本更新既有 {@link ExclusionCalendar}，并联动重算所有受影响启用中定义的 {@code next_fire_at}。
     */
    default ExclusionCalendar updateCalendar(UpdateExclusionCalendarRequest request) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 updateCalendar");
    }

    /**
     * 幂等创建或更新 {@link ExclusionCalendar}，并联动重算受影响启用中定义的 {@code next_fire_at}。
     */
    default ExclusionCalendar saveOrUpdateCalendar(CreateExclusionCalendarRequest request) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 saveOrUpdateCalendar");
    }

    /**
     * 原子删除未被任意 {@code JobDefinition} 引用的 {@link ExclusionCalendar}；在用时抛 {@code CALENDAR_IN_USE}。
     */
    default void deleteCalendar(String tenantId, String calendarKey) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 deleteCalendar");
    }

    /**
     * 在缺省租户域下删除未被任意 {@code JobDefinition} 引用的 {@link ExclusionCalendar}。
     */
    default void deleteCalendar(String calendarKey) {
        deleteCalendar(TenantScope.DEFAULT_ID, calendarKey);
    }

    /**
     * 精确按租户域与日历键查询 {@link ExclusionCalendar}（不回落 {@code global}）。
     */
    default Optional<ExclusionCalendar> findCalendar(String tenantId, String calendarKey) {
        return Optional.empty();
    }

    /**
     * 在缺省租户域下精确查询 {@link ExclusionCalendar}。
     */
    default Optional<ExclusionCalendar> findCalendar(String calendarKey) {
        return findCalendar(TenantScope.DEFAULT_ID, calendarKey);
    }

    /**
     * 按租户优先、{@code global} 回落解析生效的 {@link ExclusionCalendar}。
     */
    default Optional<ExclusionCalendar> resolveCalendar(String tenantId, String calendarKey) {
        return Optional.empty();
    }

    /**
     * 列出指定租户（及可选 {@code global} 公共域）下的全部 {@link ExclusionCalendar}。
     */
    default List<ExclusionCalendar> listCalendars(String tenantId, boolean includeGlobal) {
        return List.of();
    }

    /**
     * 按租户域与定义键查询执行历史列表。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @param limit         返回上限
     * @return 按 {@code created_at ASC, id ASC} 升序排列的执行实例列表
     */
    List<JobExecution> findExecutionsByDefinition(String tenantId, String definitionKey, int limit);

    /**
     * 查询广播父执行实例下的全部子执行实例（按 {@code created_at ASC, id ASC} 升序）。
     *
     * @param parentExecutionId 父执行实例 ID
     * @return 子执行列表
     */
    default List<JobExecution> findChildExecutions(String parentExecutionId) {
        return List.of();
    }

    /**
     * 按节点 ID 查询已登记 {@code WorkerNode} 快照。
     *
     * @param nodeId 节点唯一标识
     * @return 命中时返回节点存活信息
     */
    default Optional<WorkerNodeInfo> findWorkerNode(String nodeId) {
        return Optional.empty();
    }

    /**
     * 查询当前集群全部已登记 {@code WorkerNode} 快照。
     *
     * @return 节点列表
     */
    default List<WorkerNodeInfo> listWorkerNodes() {
        return List.of();
    }

    /**
     * 按租户域列出全部 {@code JobDefinition}。
     *
     * @param tenantId 租户隔离域标识
     * @return 定义列表
     */
    default List<JobDefinition> listDefinitions(String tenantId) {
        return List.of();
    }

    /**
     * 列出全库全部 {@code JobDefinition}。
     *
     * @return 定义列表
     */
    default List<JobDefinition> listAllDefinitions() {
        return List.of();
    }
}
