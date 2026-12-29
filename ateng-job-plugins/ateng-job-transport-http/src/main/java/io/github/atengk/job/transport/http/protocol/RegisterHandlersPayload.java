package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.HandlerRegistration;

import java.util.List;

/**
 * {@code POST /internal/worker/handlers/register} 请求载荷。
 *
 * @param nodeId      上报节点 ID
 * @param workerGroup 目标工作组（必须与全部 {@code handlers[*].workerGroup} 及鉴权绑定组一致）
 * @param handlers    本地声明的 {@code JobHandler} 元数据与 JSON Schema 列表
 * @author Ateng
 * @since 2026-12-29
 */
public record RegisterHandlersPayload(
        String nodeId,
        String workerGroup,
        List<HandlerRegistration> handlers
) {
    public RegisterHandlersPayload {
        handlers = handlers == null ? List.of() : List.copyOf(handlers);
    }
}
