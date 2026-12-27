package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobExecutionStatus;

/**
 * 调度与执行可观测性监听 SPI，供适配层按需桥接 {@code Micrometer} 指标与分布式追踪 Span。
 *
 * <p>所有回调均在引擎侧执行异常隔离，严禁影响调度状态机正确性。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobObservationListener {

    /**
     * 单次任务执行期观测作用域，由引擎以 {@code try-with-resources} 包裹 Handler 调用。
     */
    @FunctionalInterface
    interface ExecutionScope extends AutoCloseable {

        ExecutionScope NOOP = () -> {
        };

        @Override
        void close();
    }

    /**
     * 任务通过 {@code JobClient} 成功入队后触发。
     *
     * @param tenantId      租户域
     * @param definitionKey 定义键
     * @param workerGroup   工作组
     * @param wakeupNeeded  是否新建/重排并需唤醒执行节点
     */
    default void onEnqueue(String tenantId, String definitionKey, String workerGroup, boolean wakeupNeeded) {
    }

    /**
     * Worker 节点批量认领到执行实例后触发。
     *
     * @param workerGroup 工作组
     * @param count       本批认领条数
     */
    default void onClaimed(String workerGroup, int count) {
    }

    /**
     * 调用 {@code JobHandler} 前打开观测作用域（可用于恢复 {@code traceparent}、开启 Observation Span 或绑定 MDC）。
     *
     * @param context 本次执行上下文
     * @return 待关闭的作用域句柄，不可返回 {@code null}
     */
    default ExecutionScope beforeExecute(JobContext context) {
        return ExecutionScope.NOOP;
    }

    /**
     * 执行进入终态（成功/失败/取消）时触发。
     *
     * @param tenantId      租户域
     * @param definitionKey 定义键
     * @param workerGroup   工作组
     * @param status        终态枚举
     * @param durationMs    本次执行耗时（毫秒，非负）
     */
    default void onCompleted(String tenantId,
                             String definitionKey,
                             String workerGroup,
                             JobExecutionStatus status,
                             long durationMs) {
    }

    /**
     * 执行因可重试异常被回拨等待下次尝试时触发。
     *
     * @param tenantId      租户域
     * @param definitionKey 定义键
     * @param workerGroup   工作组
     */
    default void onRetried(String tenantId, String definitionKey, String workerGroup) {
    }

    /**
     * 单轮周期调度扫描推进到期定义后触发。
     *
     * @param advancedCount 本轮推进并成功抢占的定义数
     */
    default void onScheduleScan(int advancedCount) {
    }

    /**
     * 单轮过期租约巡检完成后触发。
     *
     * @param recoveredCount 回收重派数量
     * @param failedCount    超限转失败数量
     * @param cancelledCount 按取消信号收口数量
     */
    default void onLeaseSweep(int recoveredCount, int failedCount, int cancelledCount) {
    }

    /**
     * 返回零开销默认空实现。
     *
     * @return 空监听器
     */
    static JobObservationListener noop() {
        return NoopJobObservationListener.INSTANCE;
    }

    /**
     * 默认无操作实现单例。
     */
    final class NoopJobObservationListener implements JobObservationListener {
        private static final NoopJobObservationListener INSTANCE = new NoopJobObservationListener();

        private NoopJobObservationListener() {
        }
    }
}
