package io.github.atengk.job.server.token;

/**
 * 托管 {@code AccessToken} 分页筛选条件。
 *
 * @param status  可选状态筛选（{@code null} 表示全部状态）
 * @param keyword 可选模糊关键词（匹配 {@code principal_id}/{@code display_name}/{@code token_prefix}/{@code description}）
 * @param page    1-based 页码
 * @param size    单页条数
 * @param nowMs   计算 {@code ACTIVE}/{@code EXPIRED} 边界的当前 UTC 毫秒时间戳
 * @author Ateng
 * @since 2027-01-01
 */
public record AccessTokenQuery(
        AccessTokenStatus status,
        String keyword,
        int page,
        int size,
        long nowMs
) {

    public AccessTokenQuery {
        page = Math.max(1, page);
        size = Math.min(Math.max(1, size), 100);
        keyword = (keyword == null || keyword.isBlank()) ? null : keyword.trim();
    }
}
