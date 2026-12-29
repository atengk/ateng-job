package io.github.atengk.job.admin.dto;

/**
 * 一键追加式回滚 {@code JobDefinition} 请求体（{@code POST /definitions/{key}/revisions/{revisionNo}/rollback}）。
 *
 * @param version 可选预期乐观锁版本号；提供时严格校验当前版本防止界面过期覆盖，缺省时以最新读取版本执行单次 CAS
 * @param reason  可选回滚变更原因（最长 512 字符）
 * @author Ateng
 * @since 2026-12-29
 */
public record RollbackDefinitionRequest(
        Long version,
        String reason
) {
}
