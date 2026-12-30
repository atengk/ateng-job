package io.github.atengk.job.admin.dto;

/**
 * 启停 {@code WorkflowDefinition} 可选请求体（{@code POST /workflows/{key}/enable|disable}）。
 *
 * @param reason 可选变更原因（最长 512 字符，写入 {@code ENABLE}/{@code DISABLE} 修订审计记录）
 * @author Ateng
 * @since 2026-12-30
 */
public record ToggleWorkflowRequest(
        String reason
) {
}
