package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;

/**
 * 基于乐观锁更新 {@code WorkflowDefinition} 请求体（{@code PUT /workflows/{key}}）。
 *
 * <p>除必填 {@code version} 外，其余字段传 {@code null} 表示保留原值；
 * {@code calendarKey} 传空字符串 {@code ""} 表示显式解绑当前排除日历。</p>
 *
 * @param displayName           可选展示名称
 * @param description           可选业务说明
 * @param dag                   可选新强类型 DAG 拓扑对象
 * @param dagJson               可选新原始 DAG JSON 文本
 * @param triggerType           可选触发类型（{@code CRON} / {@code MANUAL}）
 * @param triggerConfig         可选触发配置 JSON 文本
 * @param defaultInput          可选默认全局入参 JSON 文本
 * @param overlappingPolicy     可选并发防重叠策略
 * @param misfirePolicy         可选漏跑补偿策略
 * @param misfireThresholdMs    可选漏跑判定阈值（毫秒）
 * @param failurePolicy         可选节点失败收敛策略
 * @param maxConcurrency        可选最大并发运行实例上限
 * @param maxQueueSize          可选最大排队数
 * @param enabled               可选启停状态
 * @param alertFailureThreshold 可选告警连续失败阈值
 * @param alertCooldownMs       可选告警冷却窗口（毫秒）
 * @param calendarKey           可选排除日历业务键（{@code ""} 解绑）
 * @param version               必填预期乐观锁版本号
 * @param reason                可选变更原因（写入 {@code UPDATE} 修订）
 * @author Ateng
 * @since 2026-12-30
 */
public record UpdateWorkflowRequest(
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
        Long version,
        String reason
) {
}
