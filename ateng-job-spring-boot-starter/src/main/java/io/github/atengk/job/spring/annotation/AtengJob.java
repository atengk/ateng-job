package io.github.atengk.job.spring.annotation;

import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.WorkerGroup;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明一个 Spring Bean 方法为 {@code ateng-job} 的 {@code JobHandler}。
 *
 * <p>支持 4 类方法签名：{@code (JobContext)} 与 {@code (JobContext, P)}，返回类型为 {@code void} 或 {@code JobResult}。
 * 注解属性仅用于首次发现建档为 {@code JobDefinition}，入库后严格遵循 DB-Wins（重启绝不覆盖控制台修改）。</p>
 *
 * <p>调度触发属性 {@link #cron()}、{@link #fixedRateMs()} 与 {@link #fixedDelayMs()} 三者互斥，
 * 均未配置时默认为 {@code MANUAL}（手动 / {@code TransactionalEnqueue} 一次性触发）。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface AtengJob {

    /**
     * 处理器全局唯一名称（同时作为缺省 {@code definition_key}），支持 Spring 属性占位符。
     */
    String name();

    /**
     * 控制台展示名称，为空时默认等于 {@link #name()}，支持 Spring 属性占位符。
     */
    String displayName() default "";

    /**
     * 任务说明，支持 Spring 属性占位符。
     */
    String description() default "";

    /**
     * 首次建档所属 {@link TenantScope} 租户 ID，默认 {@code default}。
     */
    String tenantId() default TenantScope.DEFAULT_ID;

    /**
     * 首次建档所属 {@link WorkerGroup} 工作组名称，默认 {@code default}。
     */
    String workerGroup() default WorkerGroup.DEFAULT_NAME;

    /**
     * 6 位 Cron 表达式（支持 Spring 属性占位符），与 {@link #fixedRateMs()}、{@link #fixedDelayMs()} 互斥。
     */
    String cron() default "";

    /**
     * Cron 计算显式 IANA 时区 ID，默认 {@code UTC}。
     */
    String zoneId() default "UTC";

    /**
     * 固定频率间隔（毫秒），大于 0 时启用 {@code FIXED_RATE}。
     */
    long fixedRateMs() default -1L;

    /**
     * 固定延迟间隔（毫秒），大于 0 时启用 {@code FIXED_DELAY}。
     */
    long fixedDelayMs() default -1L;

    /**
     * 首次建档默认 JSON 入参快照，为空表示无默认参数。
     */
    String defaultParams() default "";

    /**
     * 并发重叠裁决策略，默认 {@link OverlappingPolicy#QUEUE}。
     */
    OverlappingPolicy overlappingPolicy() default OverlappingPolicy.QUEUE;

    /**
     * 漏跑补偿策略，默认 {@link MisfirePolicy#IGNORE}。
     */
    MisfirePolicy misfirePolicy() default MisfirePolicy.IGNORE;

    /**
     * 漏跑判定阈值（毫秒），默认 60,000ms。
     */
    long misfireThresholdMs() default 60_000L;

    /**
     * 定义级最大并发数（仅 {@link OverlappingPolicy#CONCURRENT} 生效），0 表示不限。
     */
    int maxConcurrency() default 0;

    /**
     * {@link OverlappingPolicy#QUEUE} 策略下最大待执行排队数，0 表示不限。
     */
    int maxQueueSize() default 0;

    /**
     * 业务异常自动重试上限，默认 0。
     */
    int maxRetries() default 0;

    /**
     * 重试指数退避基准间隔（毫秒），默认 5,000ms。
     */
    long retryBackoffMs() default 5_000L;

    /**
     * 宕机租约回收自愈重试上限，默认 1。
     */
    int failoverMaxRetries() default 1;

    /**
     * 单次执行硬超时阈值（毫秒），0 表示不限。
     */
    long timeoutMs() default 0L;

    /**
     * 连续失败触发告警阈值，默认 1。
     */
    int alertFailureThreshold() default 1;

    /**
     * 告警冷却窗口（毫秒），默认 300,000ms。
     */
    long alertCooldownMs() default 300_000L;

    /**
     * 首次建档初始启停状态（重启后以数据库为准），默认 {@code true}。
     */
    boolean enabled() default true;
}
