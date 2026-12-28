package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.WorkerGroup;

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

    /**
     * 解析 {@link JobHandler} 实际生效的工作组名称：优先使用处理器显式声明的 {@link JobHandler#workerGroup()}，
     * 缺省（{@code null} 或空白）时继承 {@code defaultWorkerGroup}，最终兜底 {@link WorkerGroup#DEFAULT_NAME}。
     *
     * @param handler            任务处理器
     * @param defaultWorkerGroup 引擎级缺省工作组，可为空
     * @return 解析后的非空工作组名称
     */
    public static String resolveWorkerGroup(JobHandler<?> handler, String defaultWorkerGroup) {
        Objects.requireNonNull(handler, "handler 不能为空");
        String explicit = JobInputValidator.trimToNull(handler.workerGroup());
        if (explicit != null) {
            return explicit;
        }
        String fallback = JobInputValidator.trimToNull(defaultWorkerGroup);
        return fallback != null ? fallback : WorkerGroup.DEFAULT_NAME;
    }

    public List<String> handlerNamesForGroup(String workerGroup) {
        return handlerNamesForGroup(workerGroup, WorkerGroup.DEFAULT_NAME);
    }

    /**
     * 查询归属指定 {@code workerGroup} 的处理器名称列表（未显式声明工作组的处理器按 {@code defaultWorkerGroup} 归组）。
     *
     * @param workerGroup        目标工作组名称
     * @param defaultWorkerGroup 引擎级缺省工作组名称，可为空
     * @return 匹配的处理器名称列表（返回新的可变集合）
     */
    public List<String> handlerNamesForGroup(String workerGroup, String defaultWorkerGroup) {
        String target = JobInputValidator.trimToNull(workerGroup);
        if (target == null) {
            return new ArrayList<>();
        }
        List<String> names = new ArrayList<>();
        for (JobHandler<?> handler : handlers.values()) {
            if (target.equals(resolveWorkerGroup(handler, defaultWorkerGroup))) {
                names.add(handler.name());
            }
        }
        return names;
    }

    public Collection<JobHandler<?>> all() {
        return List.copyOf(handlers.values());
    }
}
