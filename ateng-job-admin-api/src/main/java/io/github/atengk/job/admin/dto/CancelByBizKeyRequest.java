package io.github.atengk.job.admin.dto;

/**
 * 按业务幂等键（{@code definitionKey + bizKey}）取消活跃 {@code JobExecution} 的请求载荷。
 *
 * @param definitionKey 目标 {@code JobDefinition} 定义键（必填，最长 128 字符）
 * @param bizKey        目标活跃业务幂等键（必填，最长 255 字符）
 * @author Ateng
 * @since 2026-12-28
 */
public record CancelByBizKeyRequest(
        String definitionKey,
        String bizKey
) {
}
