package io.github.atengk.job.core.spi;

import java.util.Objects;

/**
 * 事务提交后回调注册 SPI，用于将 {@link ScheduleWakeupNotifier} 唤醒严格推迟到数据库事务提交之后。
 *
 * <p>宿主适配层（如 Spring Boot Starter）可桥接 {@code TransactionSynchronizationManager.registerSynchronization}；
 * 纯 JDBC 场景可直接复用 {@link ThreadBoundConnectionProvider}。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@FunctionalInterface
public interface TransactionHookRegistry {

    /**
     * 若当前线程处于活跃事务内，注册一个仅在事务成功提交后触发的回调；否则立即执行。
     *
     * @param action 待执行回调，不可为空
     */
    void afterCommit(Runnable action);

    /**
     * 返回无事务上下文时立即执行回调的默认实现。
     *
     * @return 立即执行注册器
     */
    static TransactionHookRegistry immediate() {
        return action -> Objects.requireNonNull(action, "action 不能为空").run();
    }
}
