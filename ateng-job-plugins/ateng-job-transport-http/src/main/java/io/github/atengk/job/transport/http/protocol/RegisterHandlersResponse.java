package io.github.atengk.job.transport.http.protocol;

/**
 * {@code POST /internal/worker/handlers/register} 响应载荷。
 *
 * @param registeredCount 首次按 DB-Wins 建档成功的数量
 * @param skippedCount    因数据库已存在而跳过（DB-Wins 不覆盖）的数量
 * @author Ateng
 * @since 2026-12-29
 */
public record RegisterHandlersResponse(
        int registeredCount,
        int skippedCount
) {
}
