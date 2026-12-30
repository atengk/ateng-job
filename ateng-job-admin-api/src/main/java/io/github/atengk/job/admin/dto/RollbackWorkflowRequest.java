package io.github.atengk.job.admin.dto;

/**
 * 一键追加式回滚 {@code WorkflowDefinition} 请求体（{@code POST /workflows/{key}/revisions/{revisionNo}/rollback}）。
 *
 * @param version 可选预期乐观锁版本号；提供时严格校验当前版本防过期覆盖，缺省时钉住已鉴权预查版本执行 CAS
 * @param reason  可选回滚变更原因（最长 512 字符）
 * @author Ateng
 * @since 2026-12-30
 */
public record RollbackWorkflowRequest(
        Long version,
        String reason
) {
}
