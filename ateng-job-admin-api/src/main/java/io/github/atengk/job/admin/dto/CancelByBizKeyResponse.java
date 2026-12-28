package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.CancelResult;

/**
 * 按业务幂等键取消活跃 {@code JobExecution} 的响应载荷。
 *
 * @param tenantId      生效的租户隔离域标识
 * @param definitionKey 目标定义键
 * @param bizKey        业务幂等键
 * @param result        原子取消结果分类
 * @param cancelledBy   执行取消操作的主体标识
 * @author Ateng
 * @since 2026-12-28
 */
public record CancelByBizKeyResponse(
        String tenantId,
        String definitionKey,
        String bizKey,
        CancelResult result,
        String cancelledBy
) {
}
