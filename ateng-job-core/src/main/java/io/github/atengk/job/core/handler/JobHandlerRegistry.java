package io.github.atengk.job.core.handler;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 线程安全的 {@link JobHandler} 注册表，基于 {@link ConcurrentHashMap} 实现零锁竞争查找。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JobHandlerRegistry {

    private final ConcurrentHashMap<String, JobHandler<?>> handlers = new ConcurrentHashMap<>();

    /**
     * 注册一个 {@link JobHandler}；若同名处理器已存在则拒绝覆盖并抛出异常。
     *
     * @param handler 待注册处理器
     */
    public void register(JobHandler<?> handler) {
        Objects.requireNonNull(handler, "handler 不能为空");
        String name = handler.name();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("JobHandler.name() 不能为空");
        }
        JobHandler<?> previous = handlers.putIfAbsent(name, handler);
        if (previous != null) {
            throw new IllegalArgumentException("重复注册同名 JobHandler: " + name);
        }
    }

    public Optional<JobHandler<?>> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(handlers.get(name));
    }

    public List<String> handlerNames() {
        return new ArrayList<>(handlers.keySet());
    }

    public List<String> handlerNamesForGroup(String workerGroup) {
        List<String> names = new ArrayList<>();
        for (JobHandler<?> handler : handlers.values()) {
            if (Objects.equals(handler.workerGroup(), workerGroup)) {
                names.add(handler.name());
            }
        }
        return names;
    }

    public Collection<JobHandler<?>> all() {
        return List.copyOf(handlers.values());
    }
}
