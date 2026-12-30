package io.github.atengk.job.core.model;

/**
 * {@code DynamicSharding} 动态切片计算统一缺省阈值、分页步长与规范错误码常量。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class ShardingDefaults {

    /** 单次 {@code SHARD_MAP} 允许产出的默认最大分片数（超限触发 {@link #ERROR_CODE_SHARD_LIMIT_EXCEEDED}）。 */
    public static final int DEFAULT_MAX_SHARDS = 10_000;

    /** 单个分片 JSON 载荷默认最大 UTF-8 字节数（16 KiB）。 */
    public static final int DEFAULT_MAX_SHARD_PAYLOAD_BYTES = 16 * 1024;

    /** {@code SHARD_MAP} 幂等分批提交默认单批片数。 */
    public static final int DEFAULT_DISPATCH_BATCH_SIZE = 500;

    /** {@code SHARD_REDUCE} 游标分页流式读取默认每页条数。 */
    public static final int DEFAULT_REDUCE_PAGE_SIZE = 200;

    /** {@code SHARD_REDUCE} 游标分页单页允许的最大条数护栏。 */
    public static final int MAX_REDUCE_PAGE_SIZE = 1_000;

    /** {@code ShardReduceContext#collectAll()} 默认最大收集条数护栏，防万片大作业内存溢出。 */
    public static final int DEFAULT_REDUCE_COLLECT_MAX_ITEMS = 10_000;

    /** 超过最大分片数或单分片载荷字节上限时结算 {@code SHARD_MAP} 使用的不可重试错误码。 */
    public static final String ERROR_CODE_SHARD_LIMIT_EXCEEDED = "SHARD_LIMIT_EXCEEDED";

    /** {@code SHARD_MAP} 阶段执行失败且无更具体错误码时父汇总采用的默认错误码。 */
    public static final String ERROR_CODE_SHARD_MAP_FAILED = "SHARD_MAP_FAILED";

    /** 部分或全部 {@code SHARD_TASK} 分片失败导致父汇总失败的规范错误码。 */
    public static final String ERROR_CODE_SHARD_TASK_FAILED = "SHARD_TASK_FAILED";

    /** {@code SHARD_REDUCE} 阶段失败导致父汇总失败的默认错误码。 */
    public static final String ERROR_CODE_SHARD_REDUCE_FAILED = "SHARD_REDUCE_FAILED";

    /** 因 {@code shardFailFast=true} 级联取消其余待执行分片时写入子分片的错误码。 */
    public static final String ERROR_CODE_SHARD_FAIL_FAST = "SHARD_FAIL_FAST";

    /** 绑定至 {@code ExecutionMode.SHARDING} 的处理器未实现 {@code ShardingJobHandler} 时的不可重试错误码。 */
    public static final String ERROR_CODE_INVALID_SHARDING_HANDLER = "INVALID_SHARDING_HANDLER";

    private ShardingDefaults() {
    }
}
