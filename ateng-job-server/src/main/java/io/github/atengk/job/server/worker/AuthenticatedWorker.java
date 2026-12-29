package io.github.atengk.job.server.worker;

import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;

/**
 * 经 {@link WorkerMachineAuthenticator} 校验通过的远程执行节点机器主体。
 *
 * <p>在 {@link WorkerAuthMode#HMAC_SHA256} 模式下强绑定签名归属 {@code WorkerGroup}，
 * 任何试图跨组认领、续期、写日志、结算或注销的操作均会被立即拦截并返回 {@code 403 WORKER_GROUP_FORBIDDEN}。</p>
 *
 * @param mode             生效机器鉴权模式
 * @param boundWorkerGroup 强绑定的工作组名称（{@code NONE} / {@code STATIC_TOKEN} 模式下为 {@code null}）
 * @author Ateng
 * @since 2026-12-29
 */
public record AuthenticatedWorker(
        WorkerAuthMode mode,
        String boundWorkerGroup
) {

    /**
     * 校验目标 {@code WorkerGroup} 是否位于当前机器主体的授权边界之内。
     *
     * @param targetWorkerGroup 请求载荷或目标执行实例归属的工作组
     */
    public void requireAllowedWorkerGroup(String targetWorkerGroup) {
        if (boundWorkerGroup == null) {
            return;
        }
        if (targetWorkerGroup == null || !boundWorkerGroup.equals(targetWorkerGroup.trim())) {
            throw WorkerRequestException.forbidden(
                    "WORKER_GROUP_FORBIDDEN",
                    "当前机器凭证仅授权访问工作组 [" + boundWorkerGroup + "]，禁止越权访问 [" + targetWorkerGroup + "]"
            );
        }
    }
}
