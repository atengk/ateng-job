package io.github.atengk.job.plugin.log.loki;

import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.store.JobExecutionStore;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 面向 {@link LokiJobLogStore} 的轻量化执行元数据与终态探测接缝。
 *
 * <p>用于在不直接依赖 {@code ateng-job-storage-jdbc} 的前提下，按 {@code executionId} 解析低基数
 * {@code tenant_id}/{@code worker_group}、精准时间窗（{@code createdAt}/{@code finishedAt}）及执行终态，
 * 既加速 Loki 索引定位，又保障 {@code tail()} 终态排空后准确回调 {@code onComplete()}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@FunctionalInterface
public interface LokiExecutionMetadataProvider {

    /**
     * 执行实例最小元数据快照。
     *
     * @param tenantId     租户域标识
     * @param workerGroup  执行工作组
     * @param createdAtMs  创建 UTC 毫秒时间戳
     * @param finishedAtMs 终态 UTC 毫秒时间戳，未结束时可为 {@code null}
     * @param terminal     是否已进入终态（{@code SUCCEEDED}/{@code FAILED}/{@code TIMED_OUT}/{@code CANCELLED}/{@code DISCARDED}）
     */
    record ExecutionMetadata(
            String tenantId,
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
     *
     * <p>返回 {@code false}（如 {@link #none()} 或独立无数据库模式）时，{@link LokiJobLogStore#tail}
     * 将执行视为未追踪状态，不会因连续未命中元数据而提前触发 {@code onComplete()}。</p>
     */
    default boolean isAvailable() {
        return true;
    }

    /**
     * 返回始终无元数据的空实现（用于脱离数据库独立使用 {@link LokiJobLogStore} 的纯日志客户端场景）。
     */
    static LokiExecutionMetadataProvider none() {
        return new LokiExecutionMetadataProvider() {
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
    static LokiExecutionMetadataProvider fromExecutionStore(Supplier<JobExecutionStore> storeSupplier) {
        Objects.requireNonNull(storeSupplier, "storeSupplier 不能为空");
        return new LokiExecutionMetadataProvider() {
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
                        exec.workerGroup(),
                        exec.createdAt(),
                        exec.finishedAt(),
                        exec.status().isTerminal()
                ));
            }
        };
    }
}
