package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.exception.NonRetryableJobException;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinitionDefaults;
import io.github.atengk.job.core.model.JobResult;

import java.lang.reflect.Type;
import java.util.List;

/**
 * {@code DynamicSharding} 动态切片一等编程契约（固定两级深度三阶段 Pull 状态机：
 * {@code SHARD_MAP} → N × {@code SHARD_TASK} → 可选 {@code SHARD_REDUCE}）。
 *
 * <p>继承自 {@link JobHandler}，天然融入代码自动发现（{@code JobHandlerRegistry} / Spring Bean 扫描）、
 * DB-Wins 建档与入参 DTO JSON Schema 推导；所有阶段均由目标 {@code WorkerGroup} 集群节点通过统一
 * {@code ExecutionTransport} 拉取执行，严禁 Worker 内嵌数据库或 Worker 间直连 RPC。</p>
 *
 * <p>如需启用 {@code SHARD_REDUCE} 汇总阶段，请同时覆写 {@link #reduceEnabled()} 返回 {@code true}
 * 与 {@link #reduce(ShardReduceContext)}；启用后即使 0 分片空作业也会以空结果集调用一次 {@code reduce}。</p>
 *
 * @param <P> 顶层触发入参 DTO 类型（用于 {@code map()}，无参可使用 {@link Void} 或继承 {@link SimpleShardingJobHandler}）
 * @param <S> 单片载荷 DTO 类型（{@code map()} 产出并经 JSON 持久化后由 {@code process()} 消费）
 * @author Ateng
 * @since 2026-12-30
 */
public interface ShardingJobHandler<P, S> extends JobHandler<P> {

    /**
     * 声明单个分片载荷反序列化目标类型。
     *
     * @return 分片载荷类型（如业务 DTO record、{@link String} 或 {@link java.util.Map}）
     */
    Class<S> shardType();

    /**
     * 声明保留泛型参数的完整分片载荷类型（默认退化为 {@link #shardType()}）。
     */
    default Type shardGenericType() {
        return shardType();
    }

    /**
     * 阶段一（{@code SHARD_MAP}）：按实时业务数据量动态拆分为有序分片载荷列表。
     *
     * <p>返回 {@code null} 或空列表属于合法 0 分片空作业（若启用 Reduce 则空输入执行一次 {@link #reduce}，
     * 否则父汇总直接进入 {@code SUCCEEDED}）；超过最大分片数或单分片载荷上限时引擎将直接以
     * {@code SHARD_LIMIT_EXCEEDED} 失败且不落库任何半成品分片。</p>
     *
     * @param context {@code SHARD_MAP} 执行上下文
     * @param params  反序列化后的作业入参，可为空
     * @return 有序分片载荷列表，空或 {@code null} 表示 0 分片
     * @throws Exception 拆片过程中的业务或系统异常
     */
    List<S> map(JobContext context, P params) throws Exception;

    /**
     * 阶段二（{@code SHARD_TASK}）：由集群任意工作节点并发认领并处理单个分片。
     *
     * <p>需要向 {@code SHARD_REDUCE} 传递汇总数据时，通过 {@link JobResult#okWithOutput(String)} 或
     * {@link JobResult#ok(String, String)} 返回受控大小（默认 64 KiB）的合法 JSON 摘要。</p>
     *
     * @param context 单片执行上下文（含 {@code shardIndex}、{@code shardTotal} 与当前分片载荷 {@code shard()}）
     * @return 单片执行结果（返回 {@code null} 等同 {@link JobResult#ok()}）
     * @throws Exception 单片处理过程中的业务或系统异常
     */
    JobResult process(ShardTaskContext<S> context) throws Exception;

    /**
     * 声明是否启用阶段三（{@code SHARD_REDUCE}）汇总收口，默认 {@code false}。
     *
     * @return 启用汇总阶段时返回 {@code true}
     */
    default boolean reduceEnabled() {
        return false;
    }

    /**
     * 阶段三（{@code SHARD_REDUCE}）：通过游标分页流式消费全部分片的 {@code output_json} 并产出最终汇总结果。
     *
     * <p>仅当 {@link #reduceEnabled()} 返回 {@code true} 时由引擎自动派发；默认仅在 100% 分片成功时触发，
     * 若定义开启 {@code shardReduceOnPartialFailure=true} 则允许在部分分片失败后执行容错汇总。</p>
     *
     * @param context 流式汇总上下文（提供 {@code summary()}、{@code forEachPage()} 与 {@code collectAll()}）
     * @return 汇总结果（成功时其 {@code output} 同步回写至父汇总实例 {@code output_json}）
     * @throws Exception 汇总过程中的业务或系统异常
     */
    default JobResult reduce(ShardReduceContext context) throws Exception {
        return JobResult.ok("reduced " + context.summary().toSummaryString());
    }

    /**
     * 首次自动建档时默认声明为 {@link ExecutionMode#SHARDING}。
     */
    @Override
    default ExecutionMode executionMode() {
        return ExecutionMode.SHARDING;
    }

    /**
     * 首次自动建档时的单父作业集群最大并行分片数（{@code 0} 表示不限）。
     */
    @Override
    default int shardMaxConcurrency() {
        return JobDefinitionDefaults.DEFAULT_SHARD_MAX_CONCURRENCY;
    }

    /**
     * 首次自动建档时是否开启分片失败快速止损（任一分片终态失败即级联取消其余活跃分片），默认 {@code false}。
     */
    @Override
    default boolean shardFailFast() {
        return JobDefinitionDefaults.DEFAULT_SHARD_FAIL_FAST;
    }

    /**
     * 首次自动建档时是否允许部分分片失败后仍触发 {@code SHARD_REDUCE} 容错汇总，默认 {@code false}。
     */
    @Override
    default boolean shardReduceOnPartialFailure() {
        return JobDefinitionDefaults.DEFAULT_SHARD_REDUCE_ON_PARTIAL_FAILURE;
    }

    /**
     * 防误调用护栏：{@code ShardingJobHandler} 必须以 {@link ExecutionMode#SHARDING} 三阶段调度，
     * 禁止降级为普通 {@code CLUSTER} 模式直接调用 {@code execute()}。
     */
    @Override
    default JobResult execute(JobContext context, P params) throws Exception {
        throw new NonRetryableJobException(
                "SHARDING_MODE_REQUIRED",
                "处理器 [" + name() + "] 为动态切片 ShardingJobHandler，请将 JobDefinition.executionMode 配置为 SHARDING"
        );
    }
}
