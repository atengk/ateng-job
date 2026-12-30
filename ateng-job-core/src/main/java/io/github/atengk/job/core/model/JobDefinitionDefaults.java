package io.github.atengk.job.core.model;

/**
 * {@code JobDefinition} 全链路统一缺省策略与数值基线。
 *
 * <p>纯 Java {@code JobHandler}、{@code @AtengJob} 注解、编程式 {@code JobClient} 与控制面新建定义
 * 共用本常量定义，避免不同入口产生重叠策略或重试退避基准不一致。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class JobDefinitionDefaults {

    /** 缺省并发重叠裁决策略：跳过重叠触发以防周期任务静默积压。 */
    public static final OverlappingPolicy DEFAULT_OVERLAPPING_POLICY = OverlappingPolicy.SKIP;

    /** 缺省漏跑补偿策略。 */
    public static final MisfirePolicy DEFAULT_MISFIRE_POLICY = MisfirePolicy.IGNORE;

    /** 缺省漏跑判定阈值（毫秒）。 */
    public static final long DEFAULT_MISFIRE_THRESHOLD_MS = 60_000L;

    /** 缺省定义级最大并发数（0 表示不限）。 */
    public static final int DEFAULT_MAX_CONCURRENCY = 0;

    /** 缺省排队队列上限（0 表示不限）。 */
    public static final int DEFAULT_MAX_QUEUE_SIZE = 0;

    /** 缺省业务异常自动重试次数上限。 */
    public static final int DEFAULT_MAX_RETRIES = 0;

    /** 缺省业务异常重试指数退避基准间隔（毫秒）。 */
    public static final long DEFAULT_RETRY_BACKOFF_MS = 5_000L;

    /** 缺省宕机租约回收自愈重试上限。 */
    public static final int DEFAULT_FAILOVER_MAX_RETRIES = 1;

    /** 缺省单次执行硬超时阈值（毫秒，0 表示不限）。 */
    public static final long DEFAULT_TIMEOUT_MS = 0L;

    /** 缺省触发连续失败告警的次数阈值。 */
    public static final int DEFAULT_ALERT_FAILURE_THRESHOLD = 1;

    /** 缺省告警冷却窗口时长（毫秒）。 */
    public static final long DEFAULT_ALERT_COOLDOWN_MS = 300_000L;

    /** 缺省动态切片单父作业集群最大并行分片数（0 表示不限）。 */
    public static final int DEFAULT_SHARD_MAX_CONCURRENCY = 0;

    /** 缺省动态切片分片失败快速止损开关（默认关闭，允许其余分片自然跑完）。 */
    public static final boolean DEFAULT_SHARD_FAIL_FAST = false;

    /** 缺省动态切片部分失败后仍触发 Reduce 开关（默认关闭，仅全部分片成功时汇总）。 */
    public static final boolean DEFAULT_SHARD_REDUCE_ON_PARTIAL_FAILURE = false;

    private JobDefinitionDefaults() {
    }
}
