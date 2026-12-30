package io.github.atengk.job.core.model;

/**
 * {@code DynamicSharding} 动态切片父作业的实时聚合进度与状态统计快照。
 *
 * @param total     总分片数（{@code SHARD_TASK} 数量，0 分片空作业为 {@code 0}）
 * @param pending   待认领分片数
 * @param running   执行中分片数
 * @param succeeded 成功分片数
 * @param failed    失败分片数
 * @param cancelled 已取消分片数
 * @param discarded 已丢弃分片数
 * @author Ateng
 * @since 2026-12-30
 */
public record ShardSummaryStats(
        int total,
        int pending,
        int running,
        int succeeded,
        int failed,
        int cancelled,
        int discarded
) {

    public ShardSummaryStats {
        if (total < 0 || pending < 0 || running < 0 || succeeded < 0
                || failed < 0 || cancelled < 0 || discarded < 0) {
            throw new IllegalArgumentException("分片统计计数不能为负数");
        }
    }

    /**
     * 返回空分片统计（0 分片作业或尚未产出分片）。
     */
    public static ShardSummaryStats empty() {
        return new ShardSummaryStats(0, 0, 0, 0, 0, 0, 0);
    }

    /**
     * 返回已进入终态的分片总数（{@code succeeded + failed + cancelled + discarded}）。
     */
    public int completed() {
        return succeeded + failed + cancelled + discarded;
    }

    /**
     * 返回仍处于活跃态的分片总数（{@code pending + running}）。
     */
    public int active() {
        return pending + running;
    }

    /**
     * 返回已完成百分比（范围 {@code 0.0..100.0}；{@code total == 0} 时视为 {@code 100.0}）。
     */
    public double progressPercent() {
        if (total <= 0) {
            return 100.0;
        }
        return Math.min(100.0, (completed() * 100.0) / total);
    }

    /**
     * 判断是否全部已拆分分片均以 {@code SUCCEEDED} 终态完成（含 0 分片合法空作业）。
     */
    public boolean allSucceeded() {
        return active() == 0 && failed == 0 && cancelled == 0 && discarded == 0 && succeeded == total;
    }

    /**
     * 判断是否存在失败分片。
     */
    public boolean hasFailures() {
        return failed > 0;
    }

    /**
     * 生成与控制面/广播聚合口径一致的可读统计摘要文本。
     */
    public String toSummaryString() {
        StringBuilder sb = new StringBuilder(64);
        sb.append("total=").append(total)
                .append(", succeeded=").append(succeeded)
                .append(", failed=").append(failed)
                .append(", cancelled=").append(cancelled);
        if (discarded > 0) {
            sb.append(", discarded=").append(discarded);
        }
        return sb.toString();
    }
}
