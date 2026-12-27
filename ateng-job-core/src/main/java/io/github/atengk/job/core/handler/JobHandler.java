package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerGroup;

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

    default String workerGroup() {
        return WorkerGroup.DEFAULT_NAME;
    }

    default TriggerType triggerType() {
        return TriggerType.MANUAL;
    }

    default String triggerConfig() {
        return "{}";
    }

    default OverlappingPolicy overlappingPolicy() {
        return OverlappingPolicy.QUEUE;
    }

    default MisfirePolicy misfirePolicy() {
        return MisfirePolicy.IGNORE;
    }

    /**
     * 漏跑判定阈值（单位：毫秒）。当 {@code now - nextFireAt > misfireThresholdMs} 时按
     * {@link #misfirePolicy()} 处置；默认 {@code 60_000L}，负数表示关闭漏跑判定。
     *
     * @return 漏跑判定阈值（毫秒）
     */
    default long misfireThresholdMs() {
        return 60_000L;
    }

    default int maxConcurrency() {
        return 0;
    }

    /**
     * {@link OverlappingPolicy#QUEUE} 策略下允许的最大待执行排队数；{@code 0} 表示不限。
     *
     * @return 最大排队数
     */
    default int maxQueueSize() {
        return 0;
    }

    /**
     * 触发 {@code ALERT_TRIGGERED} 告警所需的连续失败次数阈值，默认 {@code 1}。
     *
     * @return 连续失败告警阈值
     */
    default int alertFailureThreshold() {
        return 1;
    }

    /**
     * 告警冷却窗口时长（单位：毫秒），默认 {@code 300_000L}（5 分钟）。
     *
     * @return 冷却窗口毫秒数
     */
    default long alertCooldownMs() {
        return 300_000L;
    }

    default int maxRetries() {
        return 0;
    }

    /**
     * 业务异常重试指数退避基准时长（毫秒），默认 {@code 5_000L}。
     *
     * @return 基准退避毫秒数
     */
    default long retryBackoffMs() {
        return 5_000L;
    }

    default int failoverMaxRetries() {
        return 1;
    }

    default long timeoutMs() {
        return 0L;
    }
}
