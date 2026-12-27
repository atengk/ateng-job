package io.github.atengk.job.core.spi;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 基于进程内监听表实现的零依赖 {@link ScheduleWakeupNotifier}，用于嵌入式单节点与确定性测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class InMemoryScheduleWakeupNotifier implements ScheduleWakeupNotifier {

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Runnable>> listenersByGroup = new ConcurrentHashMap<>();

    @Override
    public void notifyDue(String workerGroup) {
        if (workerGroup == null || workerGroup.isBlank()) {
            return;
        }
        CopyOnWriteArrayList<Runnable> listeners = listenersByGroup.get(workerGroup);
        if (listeners == null) {
            return;
        }
        for (Runnable listener : listeners) {
            listener.run();
        }
    }

    @Override
    public AutoCloseable subscribe(String workerGroup, Runnable listener) {
        Objects.requireNonNull(workerGroup, "workerGroup 不能为空");
        Objects.requireNonNull(listener, "listener 不能为空");
        CopyOnWriteArrayList<Runnable> listeners = listenersByGroup.computeIfAbsent(
                workerGroup, key -> new CopyOnWriteArrayList<>());
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }
}
