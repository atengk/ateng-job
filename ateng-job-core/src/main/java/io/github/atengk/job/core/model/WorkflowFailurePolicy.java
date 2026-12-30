package io.github.atengk.job.core.model;

/**
 * {@code WorkflowDefinition} 在单个节点进入失败终态时的工作流级失败收敛策略。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public enum WorkflowFailurePolicy {

    /**
     * 快速止损（默认）：任一未标记 {@code continueOnFailure} 的节点终态失败后，
     * 立即停止派发新下游并级联协作取消其他在途分支，全量收口后置 {@code WorkflowRun = FAILED}。
     */
    FAIL_FAST,

    /**
     * 等待在途分支自然收敛：不再派发失败节点的下游，但允许已启动的无依赖并行分支自然执行完成后
     * 再统一将 {@code WorkflowRun} 收口为 {@code FAILED}。
     */
    WAIT_ACTIVE
}
