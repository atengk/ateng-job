package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinitionDefaults;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;

import java.lang.reflect.Type;

/**
 * 可执行任务逻辑单元 {@code JobHandler}，代码本身作为唯一真源。
 *
 * <p>框架无关纯 Java 契约：实现类可直接向 {@link JobHandlerRegistry} 或 {@code JobEngine} 注册，
 * 并在首次发现时自动按缺省元数据建档为 {@code JobDefinition}（入库后遵守 DB-Wins）。</p>
 *
 * @param <P> 强类型任务入参类型；无参任务可使用 {@link Void} 或继承 {@link SimpleJobHandler}
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobHandler<P> {

    /**
     * 任务处理器全局唯一名称，用作 {@code handler_name} 及缺省 {@code definition_key}。
     *
     * @return 非空处理器名称
     */
    String name();

    /**
     * 声明入参反序列化目标类型。
     *
     * @return 入参类型；无参时返回 {@code Void.class}
     */
    Class<P> parameterType();

    /**
     * 声明保留泛型参数的完整入参类型（用于泛型 DTO 的 Schema 推导与反序列化）。
     *
     * @return 泛型类型；默认退化为 {@link #parameterType()}
     */
    default Type parameterGenericType() {
        return parameterType();
    }

    /**
     * 首次自动建档时写入 {@code JobDefinition.default_params} 的默认 JSON 入参快照，可为空。
     *
     * @return 默认参数 JSON 或 {@code null}
     */
    default String defaultParams() {
        return null;
    }

    /**
     * 首次自动建档时的初始启停状态（入库后严格遵循 DB-Wins，重启不覆盖）。
     *
     * @return 默认 {@code true}
     */
    default boolean enabled() {
        return true;
    }

    /**
     * 启动期是否自动按本处理器名称建档为同名 {@code JobDefinition}。
     *
     * <p>普通业务处理器默认返回 {@code true}（Code-First 自动建档）；内置通用模板处理器
     * （如 {@code ateng.http}）可覆写为 {@code false}，避免启动期向数据库写入无意义的空白同名定义，
     * 同时仍保留在注册表与 {@code GET /handlers} 参数 Schema 列表中供用户按需创建多个具名任务定义。</p>
     *
     * @return 默认 {@code true}
     */
    default boolean autoRegisterDefinition() {
        return true;
    }

    /**
     * 执行单次任务逻辑。
     *
     * @param context 本次执行上下文（含取消标志与结构化日志入口）
     * @param params  反序列化后的强类型入参，无参或快照为空时为 {@code null}
     * @return 执行结果摘要或结构化失败原因；返回 {@code null} 等同 {@link JobResult#ok()}
     * @throws Exception 执行过程中的业务或系统异常
     */
    JobResult execute(JobContext context, P params) throws Exception;

    default String displayName() {
        return name();
    }

    default String description() {
        return null;
    }

    default String tenantId() {
        return TenantScope.DEFAULT_ID;
    }

    /**
     * 声明该处理器归属的 {@code WorkerGroup}；默认返回空字符串（或 {@code null}/空白）表示自动继承所在
     * {@code JobEngineConfig.workerGroup()}，与 {@code @AtengJob(workerGroup = "")} 保持一致。
     *
     * @return 显式工作组名称，或 {@code null}/空白字符串表示继承引擎工作组
     */
    default String workerGroup() {
        return "";
    }

    default TriggerType triggerType() {
        return TriggerType.MANUAL;
    }

    default String triggerConfig() {
        return "{}";
    }

    default OverlappingPolicy overlappingPolicy() {
        return JobDefinitionDefaults.DEFAULT_OVERLAPPING_POLICY;
    }

    default MisfirePolicy misfirePolicy() {
        return JobDefinitionDefaults.DEFAULT_MISFIRE_POLICY;
    }

    /**
     * 漏跑判定阈值（单位：毫秒）。当 {@code now - nextFireAt > misfireThresholdMs} 时按
     * {@link #misfirePolicy()} 处置；默认 {@code 60_000L}，负数表示关闭漏跑判定。
     *
     * @return 漏跑判定阈值（毫秒）
     */
    default long misfireThresholdMs() {
        return JobDefinitionDefaults.DEFAULT_MISFIRE_THRESHOLD_MS;
    }

    default int maxConcurrency() {
        return JobDefinitionDefaults.DEFAULT_MAX_CONCURRENCY;
    }

    /**
     * {@link OverlappingPolicy#QUEUE} 策略下允许的最大待执行排队数；{@code 0} 表示不限。
     *
     * @return 最大排队数
     */
    default int maxQueueSize() {
        return JobDefinitionDefaults.DEFAULT_MAX_QUEUE_SIZE;
    }

    /**
     * 触发 {@code ALERT_TRIGGERED} 告警所需的连续失败次数阈值，默认 {@code 1}。
     *
     * @return 连续失败告警阈值
     */
    default int alertFailureThreshold() {
        return JobDefinitionDefaults.DEFAULT_ALERT_FAILURE_THRESHOLD;
    }

    /**
     * 告警冷却窗口时长（单位：毫秒），默认 {@code 300_000L}（5 分钟）。
     *
     * @return 冷却窗口毫秒数
     */
    default long alertCooldownMs() {
        return JobDefinitionDefaults.DEFAULT_ALERT_COOLDOWN_MS;
    }

    default int maxRetries() {
        return JobDefinitionDefaults.DEFAULT_MAX_RETRIES;
    }

    /**
     * 业务异常重试指数退避基准时长（毫秒），默认 {@code 5_000L}。
     *
     * @return 基准退避毫秒数
     */
    default long retryBackoffMs() {
        return JobDefinitionDefaults.DEFAULT_RETRY_BACKOFF_MS;
    }

    default int failoverMaxRetries() {
        return JobDefinitionDefaults.DEFAULT_FAILOVER_MAX_RETRIES;
    }

    default long timeoutMs() {
        return JobDefinitionDefaults.DEFAULT_TIMEOUT_MS;
    }

    /**
     * 声明首次自动建档时的执行分发模式，默认 {@link ExecutionMode#CLUSTER}。
     *
     * @return 执行分发模式（{@code CLUSTER}、{@code BROADCAST} 或 {@code SHARDING}）
     */
    default ExecutionMode executionMode() {
        return ExecutionMode.CLUSTER;
    }

    /**
     * 声明首次自动建档时的动态切片单父作业集群最大并行分片数（{@code 0} 表示不限）。
     *
     * @return 单父作业最大并行分片数
     */
    default int shardMaxConcurrency() {
        return JobDefinitionDefaults.DEFAULT_SHARD_MAX_CONCURRENCY;
    }

    /**
     * 声明首次自动建档时的动态切片快速止损开关（任一分片终态失败即级联取消其余活跃分片），默认 {@code false}。
     *
     * @return 是否启用快速止损
     */
    default boolean shardFailFast() {
        return JobDefinitionDefaults.DEFAULT_SHARD_FAIL_FAST;
    }

    /**
     * 声明首次自动建档时的动态切片部分失败容错汇总开关（允许在部分分片失败后仍执行 {@code SHARD_REDUCE}），默认 {@code false}。
     *
     * @return 是否允许部分失败后执行汇总
     */
    default boolean shardReduceOnPartialFailure() {
        return JobDefinitionDefaults.DEFAULT_SHARD_REDUCE_ON_PARTIAL_FAILURE;
    }
}
