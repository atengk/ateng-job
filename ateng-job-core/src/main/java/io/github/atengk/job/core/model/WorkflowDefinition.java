package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * 与 {@link JobDefinition} 平级的一等领域聚合 {@code WorkflowDefinition}（对应物理表 {@code ateng_job_workflow}），
 * 承载 {@link WorkflowDag} 拓扑、触发计划、排除日历、失败策略、防重叠并发控制与工作流级聚合告警配置。
 *
 * @param id                    UUIDv7 主键
 * @param tenantId              租户隔离域标识
 * @param workflowKey           租户内唯一工作流业务键
 * @param displayName           控制台展示名称
 * @param description           业务说明，可为空
 * @param dagJson               规范化后的 {@link WorkflowDag} JSON 文本
 * @param triggerType           触发类型（{@link TriggerType#CRON} / {@link TriggerType#MANUAL}）
 * @param triggerConfig         触发配置 JSON 文本
 * @param defaultInput          默认全局工作流入参 JSON，可为空
 * @param overlappingPolicy     并发防重叠裁决策略
 * @param misfirePolicy         漏跑补偿策略
 * @param misfireThresholdMs    漏跑判定阈值（毫秒）
 * @param failurePolicy         工作流级节点失败收敛策略（{@code FAIL_FAST} / {@code WAIT_ACTIVE}）
 * @param maxConcurrency        最大并发运行实例上限（{@code 0} 表示不限）
 * @param maxQueueSize          {@code QUEUE} 策略最大排队数（{@code 0} 表示不限）
 * @param runningCount          当前活跃运行实例计数
 * @param enabled               是否启用
 * @param nextFireAt            下次计划触发 UTC 毫秒时间戳，可为空
 * @param lastFireAt            上次触发 UTC 毫秒时间戳，可为空
 * @param consecutiveFailures   连续失败次数（工作流级三阶防风暴聚合告警）
 * @param alertFailureThreshold 告警触发连续失败阈值
 * @param alertCooldownMs       告警冷却窗口（毫秒）
 * @param lastAlertAt           最近一次告警触发 UTC 毫秒时间戳，可为空
 * @param suppressedAlertCount  冷却期内被抑制的失败告警次数
 * @param calendarKey           绑定的 {@link ExclusionCalendar} 业务键，可为空
 * @param source                配置来源（{@code API} / {@code CONSOLE}）
 * @param updatedBy             最近修改人标识，可为空
 * @param version               乐观锁版本号
 * @param createdAt             创建 UTC 毫秒时间戳
 * @param updatedAt             最后更新 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowDefinition(
        String id,
        String tenantId,
        String workflowKey,
        String displayName,
        String description,
        String dagJson,
        TriggerType triggerType,
        String triggerConfig,
        String defaultInput,
        OverlappingPolicy overlappingPolicy,
        MisfirePolicy misfirePolicy,
        long misfireThresholdMs,
        WorkflowFailurePolicy failurePolicy,
        int maxConcurrency,
        int maxQueueSize,
        int runningCount,
        boolean enabled,
        Long nextFireAt,
        Long lastFireAt,
        int consecutiveFailures,
        int alertFailureThreshold,
        long alertCooldownMs,
        Long lastAlertAt,
        int suppressedAlertCount,
        String calendarKey,
        DefinitionSource source,
        String updatedBy,
        long version,
        long createdAt,
        long updatedAt
) {

    public WorkflowDefinition {
        Objects.requireNonNull(id, "id 不能为空");
        Objects.requireNonNull(tenantId, "tenantId 不能为空");
        Objects.requireNonNull(workflowKey, "workflowKey 不能为空");
        Objects.requireNonNull(displayName, "displayName 不能为空");
        Objects.requireNonNull(dagJson, "dagJson 不能为空");
        Objects.requireNonNull(triggerType, "triggerType 不能为空");
        Objects.requireNonNull(triggerConfig, "triggerConfig 不能为空");
        overlappingPolicy = overlappingPolicy != null ? overlappingPolicy : WorkflowDefaults.DEFAULT_OVERLAPPING_POLICY;
        misfirePolicy = misfirePolicy != null ? misfirePolicy : WorkflowDefaults.DEFAULT_MISFIRE_POLICY;
        failurePolicy = failurePolicy != null ? failurePolicy : WorkflowDefaults.DEFAULT_FAILURE_POLICY;
        source = source != null ? source : DefinitionSource.API;
        maxConcurrency = Math.max(0, maxConcurrency);
        maxQueueSize = Math.max(0, maxQueueSize);
        runningCount = Math.max(0, runningCount);
        alertFailureThreshold = Math.max(1, alertFailureThreshold);
        alertCooldownMs = Math.max(0L, alertCooldownMs);
    }
}
