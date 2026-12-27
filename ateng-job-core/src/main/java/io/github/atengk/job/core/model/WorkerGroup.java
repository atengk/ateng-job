package io.github.atengk.job.core.model;

/**
 * 共享同一组 {@code JobHandler} 代码集合的执行节点逻辑分组 {@code WorkerGroup}。
 *
 * @param name 工作组名称，单应用零配置缺省为 {@link #DEFAULT_NAME}
 * @author Ateng
 * @since 2026-12-27
 */
public record WorkerGroup(String name) {

    public static final String DEFAULT_NAME = "default";
    public static final WorkerGroup DEFAULT = new WorkerGroup(DEFAULT_NAME);

    public WorkerGroup {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("WorkerGroup.name 不能为空");
        }
    }

    public static WorkerGroup of(String name) {
        return name == null || name.isBlank() ? DEFAULT : new WorkerGroup(name);
    }
}
