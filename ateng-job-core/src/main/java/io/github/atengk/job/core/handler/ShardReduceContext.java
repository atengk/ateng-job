package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.ShardResultItem;
import io.github.atengk.job.core.model.ShardResultPage;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.ShardingDefaults;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * {@code DynamicSharding} 的 {@code SHARD_REDUCE} 汇总阶段流式消费上下文。
 *
 * <p>基于 {@code ExecutionTransport#queryShardResults} 游标分页（{@code afterShardIndex + limit}，默认每页 200 条）
 * 按需拉取子分片受控 {@code output_json}，保障万片级大作业在同库与跨库 HTTP 模式下均保持恒定 O(1) 内存开销，
 * 同时提供 {@link #summary()} 聚合统计与面向中小作业的便捷 {@link #collectAll()} 方法。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class ShardReduceContext {

    private final JobContext jobContext;
    private final String parentExecutionId;
    private final String rootExecutionId;
    private final ShardSummaryStats summary;
    private final int pageSize;
    private final JobJsonCodec jsonCodec;
    private final BiFunction<Integer, Integer, ShardResultPage> pageFetcher;

    public ShardReduceContext(JobContext jobContext,
                              String parentExecutionId,
                              String rootExecutionId,
                              ShardSummaryStats summary,
                              int pageSize,
                              JobJsonCodec jsonCodec,
                              BiFunction<Integer, Integer, ShardResultPage> pageFetcher) {
        this.jobContext = Objects.requireNonNull(jobContext, "jobContext 不能为空");
        this.parentExecutionId = Objects.requireNonNull(parentExecutionId, "parentExecutionId 不能为空");
        this.rootExecutionId = rootExecutionId != null ? rootExecutionId : parentExecutionId;
        this.summary = summary != null ? summary : ShardSummaryStats.empty();
        this.pageSize = pageSize > 0 ? pageSize : ShardingDefaults.DEFAULT_REDUCE_PAGE_SIZE;
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.pageFetcher = Objects.requireNonNull(pageFetcher, "pageFetcher 不能为空");
    }

    public JobContext jobContext() {
        return jobContext;
    }

    public String executionId() {
        return jobContext.executionId();
    }

    public String parentExecutionId() {
        return parentExecutionId;
    }

    public String rootExecutionId() {
        return rootExecutionId;
    }

    public String tenantId() {
        return jobContext.tenantId();
    }

    public String definitionKey() {
        return jobContext.definitionKey();
    }

    public String workerGroup() {
        return jobContext.workerGroup();
    }

    public int attempt() {
        return jobContext.attempt();
    }

    /**
     * 返回全部 {@code SHARD_TASK} 子分片的实时状态聚合统计（含成功/失败/取消计数）。
     */
    public ShardSummaryStats summary() {
        return summary;
    }

    /**
     * 返回底层游标分页拉取的默认每页条数。
     */
    public int pageSize() {
        return pageSize;
    }

    public boolean isCancelled() {
        return jobContext.isCancelled();
    }

    public JobLogger log() {
        return jobContext.log();
    }

    public void log(LogLevel level, String message) {
        jobContext.log(level, message);
    }

    /**
     * 按游标分页流式遍历全部子分片结果（每页恒定内存，按 {@code shardIndex ASC} 严格递增）。
     *
     * @param pageConsumer 单页分片结果消费者
     */
    public void forEachPage(Consumer<List<ShardResultItem>> pageConsumer) {
        Objects.requireNonNull(pageConsumer, "pageConsumer 不能为空");
        int cursor = -1;
        while (true) {
            if (isCancelled()) {
                return;
            }
            ShardResultPage page = pageFetcher.apply(cursor, pageSize);
            if (page == null || page.items().isEmpty()) {
                return;
            }
            pageConsumer.accept(page.items());
            int nextCursor = page.nextAfterShardIndex();
            if (!page.hasMore() || nextCursor <= cursor) {
                return;
            }
            cursor = nextCursor;
        }
    }

    /**
     * 逐条流式遍历全部子分片结果（底层自动按页游标拉取，保持恒定内存）。
     *
     * @param itemConsumer 单个分片结果消费者
     */
    public void forEachShard(Consumer<ShardResultItem> itemConsumer) {
        Objects.requireNonNull(itemConsumer, "itemConsumer 不能为空");
        forEachPage(items -> {
            for (ShardResultItem item : items) {
                if (isCancelled()) {
                    return;
                }
                itemConsumer.accept(item);
            }
        });
    }

    /**
     * 逐条流式遍历全部子分片结果并将每条 {@code outputJson} 反序列化为指定类型后回调。
     *
     * @param outputType 目标输出类型
     * @param consumer   接收 {@code (item, parsedOutput)} 的消费者
     * @param <T>        分片输出 DTO 类型
     */
    public <T> void forEachOutput(Class<T> outputType, BiConsumer<ShardResultItem, T> consumer) {
        Objects.requireNonNull(outputType, "outputType 不能为空");
        Objects.requireNonNull(consumer, "consumer 不能为空");
        forEachShard(item -> consumer.accept(item, item.parseOutput(jsonCodec, outputType)));
    }

    /**
     * 便捷全量收集子分片结果（面向中小作业，默认上限 {@value ShardingDefaults#DEFAULT_REDUCE_COLLECT_MAX_ITEMS} 条；
     * 大作业请使用 {@link #forEachPage} 或 {@link #forEachShard} 流式聚合以保持恒定内存）。
     *
     * @return 按 {@code shardIndex ASC} 排序的全部分片结果列表
     */
    public List<ShardResultItem> collectAll() {
        return collectAll(ShardingDefaults.DEFAULT_REDUCE_COLLECT_MAX_ITEMS);
    }

    /**
     * 便捷全量收集子分片结果，超出 {@code maxItems} 护栏时立即抛出 {@link IllegalStateException}。
     *
     * @param maxItems 允许一次性装载到内存的最大分片条数（必须 > 0）
     * @return 按 {@code shardIndex ASC} 排序的分片结果列表
     */
    public List<ShardResultItem> collectAll(int maxItems) {
        if (maxItems <= 0) {
            throw new IllegalArgumentException("maxItems 必须大于 0");
        }
        List<ShardResultItem> collected = new ArrayList<>();
        forEachPage(items -> {
            if (collected.size() + items.size() > maxItems) {
                throw new IllegalStateException("collectAll 超过内存保护上限 " + maxItems
                        + " 条，请改用 forEachPage / forEachShard 游标流式聚合");
            }
            collected.addAll(items);
        });
        return List.copyOf(collected);
    }

    /**
     * 使用当前引擎 {@link JobJsonCodec} 解析单条分片的结构化输出 JSON。
     */
    public <T> T parseOutput(ShardResultItem item, Class<T> targetType) {
        Objects.requireNonNull(item, "item 不能为空");
        return item.parseOutput(jsonCodec, targetType);
    }

    /**
     * 使用当前引擎 {@link JobJsonCodec} 解析单条分片的泛型结构化输出 JSON。
     */
    public <T> T parseOutput(ShardResultItem item, Type targetType) {
        Objects.requireNonNull(item, "item 不能为空");
        return item.parseOutput(jsonCodec, targetType);
    }
}
