package io.github.atengk.job.server.token;

import io.github.atengk.job.core.model.PageResult;

import java.util.Optional;

/**
 * 独立服务端托管 {@code AccessToken} 持久化仓储接口（ADR-0014）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
public interface AccessTokenStore {

    /**
     * 按 SHA-256 哈希精确查询托管令牌（请求鉴权热路径，走唯一索引直查）。
     *
     * @param tokenHash 64 位小写 SHA-256 哈希
     * @return 匹配记录
     */
    Optional<AccessTokenRecord> findByTokenHash(String tokenHash);

    /**
     * 按 UUIDv7 主键查询托管令牌。
     *
     * @param id 主键
     * @return 匹配记录
     */
    Optional<AccessTokenRecord> findById(String id);

    /**
     * 按状态与关键词倒序分页检索托管令牌清单。
     *
     * @param query 筛选条件
     * @return 分页结果
     */
    PageResult<AccessTokenRecord> findPage(AccessTokenQuery query);

    /**
     * 持久化新签发的托管令牌记录。
     *
     * @param record 令牌记录（仅含前缀与 SHA-256 哈希，绝不含明文）
     */
    void insert(AccessTokenRecord record);

    /**
     * 更新未吊销令牌的非密钥元数据（严禁修改 {@code principal_id}/{@code token_hash}/{@code token_prefix}）。
     *
     * @param update 元数据与审计更新载荷
     * @return 更新成功返回 {@code true}；记录不存在或已吊销返回 {@code false}
     */
    boolean updateMetadata(AccessTokenMetadataUpdate update);

    /**
     * 永久吊销指定未吊销令牌并保留审计字段。
     *
     * @param id        主键
     * @param revokedBy 吊销操作人
     * @param revokedAt 吊销时刻
     * @return 实际完成吊销返回 {@code true}；不存在或已吊销返回 {@code false}
     */
    boolean revoke(String id, String revokedBy, long revokedAt);

    /**
     * 低频节流刷新令牌最近活跃时刻（仅在超过节流窗口时实际更新，避免高频轮询写放大）。
     *
     * @param id            主键
     * @param nowMs         当前 UTC 毫秒时间戳
     * @param staleBeforeMs 仅当库内 {@code last_used_at IS NULL OR last_used_at <= staleBeforeMs} 时写入
     * @return 实际刷新行返回 {@code true}
     */
    boolean touchLastUsedAt(String id, long nowMs, long staleBeforeMs);
}
