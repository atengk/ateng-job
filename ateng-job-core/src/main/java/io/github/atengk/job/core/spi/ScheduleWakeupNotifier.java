package io.github.atengk.job.core.spi;

/**
 * 接缝二：无状态触发唤醒信号契约。
 *
 * <p>M1 默认使用进程内通知叠加自适应数据库轮询；M2 可无缝切换 Redis Pub/Sub 等无状态唤醒插件。
 * 唤醒信号仅用于降低空轮询延迟，丢失信号绝不影响调度正确性。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface ScheduleWakeupNotifier {

    /**
     * 通知指定工作组可能存在到期就绪的任务。
     *
     * @param workerGroup 工作组名称
     */
    void notifyDue(String workerGroup);

    /**
     * 订阅指定工作组的到期唤醒信号。
     *
     * @param workerGroup 工作组名称
     * @param listener    唤醒回调，应保持轻量非阻塞
     * @return 用于取消订阅的句柄
     */
    AutoCloseable subscribe(String workerGroup, Runnable listener);
}
