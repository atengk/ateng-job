package io.github.atengk.job.plugin.log.clickhouse;

import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.store.JobExecutionStore;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 面向 {@link ClickHouseJobLogStore} 的轻量化执行元数据与终态探测接缝。
 *
 * <p>在不反向依赖 {@code ateng-job-storage-jdbc} 的前提下，按 {@code executionId} 解析
 * {@code tenantId}、{@code definitionKey}、{@code workerGroup} 及执行终态状态，
 * 用于在写入 ClickHouse 列存表时自动补全跨执行全文检索所需的结构化列，
 * 并驱动实时 {@code tail()} 在任务终态后安全排空回调 {@code onComplete()}。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@FunctionalInterface
public interface ClickHouseExecutionMetadataProvider {

    /**
     * 执行实例最小元数据快照。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 所属任务定义键，可为空
     * @param workerGroup   所属工作组名称，可为空
     * @param createdAtMs   创建 UTC 毫秒时间戳
     * @param finishedAtMs  终态 UTC 毫秒时间戳，未结束时可为 {@code null}
     * @param terminal      是否已进入终态
     */
    record ExecutionMetadata(
            String tenantId,
            String definitionKey,
            String workerGroup,
            long createdAtMs,
            Long finishedAtMs,
            boolean terminal
    ) {
    }

    /**
     * 按 {@code executionId} 查询当前执行元数据快照；不存在或未配置存储时返回空。
     */
    Optional<ExecutionMetadata> find(String executionId);

    /**
     * 指示底层执行元数据存储当前是否可用。
     */
    default boolean isAvailable() {
        return true;
    }

    /**
     * 返回始终无元数据的空实现（脱离数据库独立使用 {@link ClickHouseJobLogStore} 场景）。
     */
    static ClickHouseExecutionMetadataProvider none() {
        return new ClickHouseExecutionMetadataProvider() {
            @Override
            public Optional<ExecutionMetadata> find(String executionId) {
                return Optional.empty();
            }

            @Override
            public boolean isAvailable() {
                return false;
            }
        };
    }

    /**
     * 通过懒供应的 {@link JobExecutionStore} 适配为元数据提供器，避免 Spring 自动装配期发生循环依赖。
     */
    static ClickHouseExecutionMetadataProvider fromExecutionStore(Supplier<JobExecutionStore> storeSupplier) {
        Objects.requireNonNull(storeSupplier, "storeSupplier 不能为空");
        return new ClickHouseExecutionMetadataProvider() {
            @Override
            public boolean isAvailable() {
                return storeSupplier.get() != null;
            }

            @Override
            public Optional<ExecutionMetadata> find(String executionId) {
                if (executionId == null || executionId.isBlank()) {
                    return Optional.empty();
                }
                JobExecutionStore store = storeSupplier.get();
                if (store == null) {
                    return Optional.empty();
                }
                Optional<JobExecution> found = store.findById(executionId);
                return found.map(exec -> new ExecutionMetadata(
                        exec.tenantId(),
                        exec.definitionKey(),
                        exec.workerGroup(),
                        exec.createdAt(),
                        exec.finishedAt(),
                        exec.status().isTerminal()
                ));
            }
        };
    }
}
