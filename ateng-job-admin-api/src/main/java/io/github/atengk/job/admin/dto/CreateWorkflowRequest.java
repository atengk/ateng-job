package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;

/**
 * 新建 {@code WorkflowDefinition} 请求体（{@code POST /workflows}）。
 *
 * <p>支持直接提交强类型 {@code dag} 或原始 {@code dagJson}（二者至少指定其一，均提供时以 {@code dag} 为准）；
 * 触发类型限定为 {@link TriggerType#CRON} 与 {@link TriggerType#MANUAL}（缺省 {@code MANUAL}）。</p>
 *
 * @param workflowKey           租户内唯一工作流业务键（必填）
 * @param displayName           控制台展示名称（缺省回退为 {@code workflowKey}）
 * @param description           业务说明，可为空
 * @param dag                   强类型 DAG 拓扑对象（与 {@code dagJson} 二选一）
 * @param dagJson               原始 DAG JSON 字符串（与 {@code dag} 二选一）
 * @param triggerType           触发类型（{@code CRON} / {@code MANUAL}）
 * @param triggerConfig         触发配置 JSON 文本
 * @param defaultInput          默认全局入参 JSON 文本，可为空
 * @param overlappingPolicy     并发防重叠策略
 * @param misfirePolicy         漏跑补偿策略
 * @param misfireThresholdMs    漏跑判定阈值（毫秒）
 * @param failurePolicy         节点失败收敛策略（{@code FAIL_FAST} / {@code WAIT_ACTIVE}）
 * @param maxConcurrency        最大并发运行实例上限（{@code 0} 表示不限）
 * @param maxQueueSize          {@code QUEUE} 策略最大排队数（{@code 0} 表示不限）
 * @param enabled               是否立即启用（缺省 {@code true}）
 * @param alertFailureThreshold 工作流级告警连续失败阈值
 * @param alertCooldownMs       工作流级告警冷却窗口（毫秒）
 * @param calendarKey           可选绑定的 {@code ExclusionCalendar} 业务键
 * @param reason                可选变更原因（写入首条 {@code CREATE} 修订）
 * @author Ateng
 * @since 2026-12-30
 */
public record CreateWorkflowRequest(
        String workflowKey,
        String displayName,
        String description,
        WorkflowDag dag,
        String dagJson,
        TriggerType triggerType,
        String triggerConfig,
        String defaultInput,
        OverlappingPolicy overlappingPolicy,
        MisfirePolicy misfirePolicy,
        Long misfireThresholdMs,
        WorkflowFailurePolicy failurePolicy,
        Integer maxConcurrency,
        Integer maxQueueSize,
        Boolean enabled,
        Integer alertFailureThreshold,
        Long alertCooldownMs,
        String calendarKey,
        String reason
) {
}
