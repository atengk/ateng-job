package io.github.atengk.job.core.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * {@link JobDefinition} 全部 25 项受管运行态配置字段的不可变快照（严格排除高频运行态计数与调度指针列）。
 *
 * <p>用于持久化至 {@code ateng_job_definition_revision.snapshot_json}、计算字段级 {@link DefinitionRevisionDiff}
 * 以及一键追加式回滚还原。</p>
 *
 * @param workerGroup                 目标工作组
 * @param handlerName                 绑定的 {@code JobHandler} 名称
 * @param displayName                 控制台展示名称
 * @param description                 业务说明，可为空
 * @param triggerType                 触发类型
 * @param triggerConfig               触发配置 JSON，可为空
 * @param defaultParams               默认入参 JSON，可为空
 * @param paramsSchema                入参 JSON Schema，可为空
 * @param overlappingPolicy           并发重叠裁决策略
 * @param misfirePolicy               漏跑补偿策略
 * @param misfireThresholdMs          漏跑判定阈值（毫秒）
 * @param maxConcurrency              定义级并发上限，{@code 0} 表示不限
 * @param maxQueueSize                {@code QUEUE} 策略最大排队数，{@code 0} 表示不限
 * @param maxRetries                  业务异常自动重试上限
 * @param retryBackoffMs              退避重试基准间隔（毫秒）
 * @param failoverMaxRetries          宕机租约回收自愈重试上限
 * @param timeoutMs                   单次执行硬超时（毫秒），{@code 0} 表示不限
 * @param enabled                     是否启用
 * @param alertFailureThreshold       告警连续失败阈值
 * @param alertCooldownMs             告警冷却窗口（毫秒）
 * @param calendarKey                 绑定的 {@code ExclusionCalendar} 业务键，可为空
 * @param executionMode               执行分发模式（默认 {@link ExecutionMode#CLUSTER}）
 * @param shardMaxConcurrency         动态切片单父作业集群最大并行分片数，{@code 0} 表示不限
 * @param shardFailFast               动态切片快速止损开关
 * @param shardReduceOnPartialFailure 动态切片部分失败后仍触发 Reduce 开关
 * @author Ateng
 * @since 2026-12-29
 */
public record DefinitionRevisionSnapshot(
        String workerGroup,
        String handlerName,
        String displayName,
        String description,
        TriggerType triggerType,
        String triggerConfig,
        String defaultParams,
        String paramsSchema,
        OverlappingPolicy overlappingPolicy,
        MisfirePolicy misfirePolicy,
        long misfireThresholdMs,
        int maxConcurrency,
        int maxQueueSize,
        int maxRetries,
        long retryBackoffMs,
        int failoverMaxRetries,
        long timeoutMs,
        boolean enabled,
        int alertFailureThreshold,
        long alertCooldownMs,
        String calendarKey,
        ExecutionMode executionMode,
        int shardMaxConcurrency,
        boolean shardFailFast,
        boolean shardReduceOnPartialFailure
) {

    public DefinitionRevisionSnapshot {
        executionMode = executionMode != null ? executionMode : ExecutionMode.CLUSTER;
        shardMaxConcurrency = Math.max(0, shardMaxConcurrency);
    }

    /**
     * 向后兼容 22 参构造器（缺省动态切片配置为默认值）。
     */
    public DefinitionRevisionSnapshot(
            String workerGroup,
            String handlerName,
            String displayName,
            String description,
            TriggerType triggerType,
            String triggerConfig,
            String defaultParams,
            String paramsSchema,
            OverlappingPolicy overlappingPolicy,
            MisfirePolicy misfirePolicy,
            long misfireThresholdMs,
            int maxConcurrency,
            int maxQueueSize,
            int maxRetries,
            long retryBackoffMs,
            int failoverMaxRetries,
            long timeoutMs,
            boolean enabled,
            int alertFailureThreshold,
            long alertCooldownMs,
            String calendarKey,
            ExecutionMode executionMode
    ) {
        this(
                workerGroup, handlerName, displayName, description, triggerType, triggerConfig,
                defaultParams, paramsSchema, overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries, timeoutMs,
                enabled, alertFailureThreshold, alertCooldownMs, calendarKey, executionMode,
                JobDefinitionDefaults.DEFAULT_SHARD_MAX_CONCURRENCY,
                JobDefinitionDefaults.DEFAULT_SHARD_FAIL_FAST,
                JobDefinitionDefaults.DEFAULT_SHARD_REDUCE_ON_PARTIAL_FAILURE
        );
    }

    /**
     * 从 {@link JobDefinition} 提取完整受管配置快照。
     *
     * @param definition 任务定义实体
     * @return 受管配置不可变快照
     */
    public static DefinitionRevisionSnapshot from(JobDefinition definition) {
        Objects.requireNonNull(definition, "definition 不能为空");
        return new DefinitionRevisionSnapshot(
                definition.workerGroup(),
                definition.handlerName(),
                definition.displayName(),
                definition.description(),
                definition.triggerType(),
                definition.triggerConfig(),
                definition.defaultParams(),
                definition.paramsSchema(),
                definition.overlappingPolicy(),
                definition.misfirePolicy(),
                definition.misfireThresholdMs(),
                definition.maxConcurrency(),
                definition.maxQueueSize(),
                definition.maxRetries(),
                definition.retryBackoffMs(),
                definition.failoverMaxRetries(),
                definition.timeoutMs(),
                definition.enabled(),
                definition.alertFailureThreshold(),
                definition.alertCooldownMs(),
                definition.calendarKey(),
                definition.executionMode(),
                definition.shardMaxConcurrency(),
                definition.shardFailFast(),
                definition.shardReduceOnPartialFailure()
        );
    }

    /**
     * 逐字段对比两个受管配置快照，生成确定顺序的字段级 {@link DefinitionRevisionDiff}。
     *
     * <p>当 {@code before == null}（{@code CREATE} 建档）时，记录所有非空初始受管字段（{@code before = null}）；
     * 当 {@code before != null} 时，仅输出值发生实际变化的字段。</p>
     *
     * @param before 变更前快照（建档时传 {@code null}）
     * @param after  变更后快照（非空）
     * @return 结构化字段差异摘要
     */
    public static DefinitionRevisionDiff diff(DefinitionRevisionSnapshot before, DefinitionRevisionSnapshot after) {
        Objects.requireNonNull(after, "after 快照不能为空");
        List<DefinitionRevisionDiffItem> items = new ArrayList<>();
        compareField(items, "workerGroup", before == null ? null : before.workerGroup(), after.workerGroup());
        compareField(items, "handlerName", before == null ? null : before.handlerName(), after.handlerName());
        compareField(items, "displayName", before == null ? null : before.displayName(), after.displayName());
        compareField(items, "description", before == null ? null : before.description(), after.description());
        compareField(items, "triggerType", before == null ? null : before.triggerType(), after.triggerType());
        compareField(items, "triggerConfig", before == null ? null : before.triggerConfig(), after.triggerConfig());
        compareField(items, "defaultParams", before == null ? null : before.defaultParams(), after.defaultParams());
        compareField(items, "paramsSchema", before == null ? null : before.paramsSchema(), after.paramsSchema());
        compareField(items, "overlappingPolicy",
                before == null ? null : before.overlappingPolicy(), after.overlappingPolicy());
        compareField(items, "misfirePolicy", before == null ? null : before.misfirePolicy(), after.misfirePolicy());
        compareField(items, "misfireThresholdMs",
                before == null ? null : before.misfireThresholdMs(), after.misfireThresholdMs());
        compareField(items, "maxConcurrency", before == null ? null : before.maxConcurrency(), after.maxConcurrency());
        compareField(items, "maxQueueSize", before == null ? null : before.maxQueueSize(), after.maxQueueSize());
        compareField(items, "maxRetries", before == null ? null : before.maxRetries(), after.maxRetries());
        compareField(items, "retryBackoffMs", before == null ? null : before.retryBackoffMs(), after.retryBackoffMs());
        compareField(items, "failoverMaxRetries",
                before == null ? null : before.failoverMaxRetries(), after.failoverMaxRetries());
        compareField(items, "timeoutMs", before == null ? null : before.timeoutMs(), after.timeoutMs());
        compareField(items, "enabled", before == null ? null : before.enabled(), after.enabled());
        compareField(items, "alertFailureThreshold",
                before == null ? null : before.alertFailureThreshold(), after.alertFailureThreshold());
        compareField(items, "alertCooldownMs",
                before == null ? null : before.alertCooldownMs(), after.alertCooldownMs());
        compareField(items, "calendarKey", before == null ? null : before.calendarKey(), after.calendarKey());
        compareField(items, "executionMode", before == null ? null : before.executionMode(), after.executionMode());
        compareField(items, "shardMaxConcurrency",
                before == null ? null : before.shardMaxConcurrency(), after.shardMaxConcurrency());
        compareField(items, "shardFailFast",
                before == null ? null : before.shardFailFast(), after.shardFailFast());
        compareField(items, "shardReduceOnPartialFailure",
                before == null ? null : before.shardReduceOnPartialFailure(), after.shardReduceOnPartialFailure());
        return new DefinitionRevisionDiff(items);
    }

    private static void compareField(List<DefinitionRevisionDiffItem> items,
                                     String field,
                                     Object beforeVal,
                                     Object afterVal) {
        if (Objects.equals(beforeVal, afterVal)) {
            return;
        }
        items.add(new DefinitionRevisionDiffItem(field, formatValue(beforeVal), formatValue(afterVal)));
    }

    private static String formatValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Enum<?> e) {
            return e.name();
        }
        return String.valueOf(value);
    }
}
