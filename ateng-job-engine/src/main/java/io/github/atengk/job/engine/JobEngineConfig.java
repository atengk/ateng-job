package io.github.atengk.job.engine;

import io.github.atengk.job.core.model.WorkerGroup;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link JobEngine} 运行参数配置对象，含正交节点角色开关（{@code schedulerEnabled} / {@code workerEnabled}）。
 *
 * @param nodeId                节点唯一标识，缺省随机生成
 * @param workerGroup           默认工作组名称
 * @param schedulerEnabled      是否启用 Active-Active 周期调度扫描角色
 * @param workerEnabled         是否启用 Pull 任务执行角色
 * @param schedulerScanInterval 周期调度扫描间隔，必须为正数
 * @param schedulerBatchSize    单次扫描到期定义上限，必须 > 0
 * @param maxConcurrency        并发执行槽位上限（经由 {@code Semaphore} 管控），必须 > 0
 * @param claimBatchSize        单次批量认领上限，必须 > 0
 * @param leaseDuration         初始租约有效期，必须为正数
 * @param pollMinBackoff        空轮询最小退避间隔，必须为正数
 * @param pollMaxBackoff        空轮询最大退避间隔，必须 >= {@code pollMinBackoff}
 * @param shutdownTimeout       优雅停机排空等待上限
 * @param virtualThreads        是否请求在 JDK 21+ 环境下启用虚拟线程执行器
 * @author Ateng
 * @since 2026-12-27
 */
public record JobEngineConfig(
        String nodeId,
        String workerGroup,
        boolean schedulerEnabled,
        boolean workerEnabled,
        Duration schedulerScanInterval,
        int schedulerBatchSize,
        int maxConcurrency,
        int claimBatchSize,
        Duration leaseDuration,
        Duration pollMinBackoff,
        Duration pollMaxBackoff,
        Duration shutdownTimeout,
        boolean virtualThreads
) {

    public JobEngineConfig {
        if (nodeId == null || nodeId.isBlank()) {
            nodeId = "node-" + UUID.randomUUID();
        }
        if (workerGroup == null || workerGroup.isBlank()) {
            workerGroup = WorkerGroup.DEFAULT_NAME;
        }
        Objects.requireNonNull(schedulerScanInterval, "schedulerScanInterval 不能为空");
        if (schedulerScanInterval.isZero() || schedulerScanInterval.isNegative()) {
            throw new IllegalArgumentException("schedulerScanInterval 必须为正数");
        }
        if (schedulerBatchSize <= 0) {
            throw new IllegalArgumentException("schedulerBatchSize 必须大于 0");
        }
        if (maxConcurrency <= 0) {
            throw new IllegalArgumentException("maxConcurrency 必须大于 0");
        }
        if (claimBatchSize <= 0) {
            throw new IllegalArgumentException("claimBatchSize 必须大于 0");
        }
        Objects.requireNonNull(leaseDuration, "leaseDuration 不能为空");
        Objects.requireNonNull(pollMinBackoff, "pollMinBackoff 不能为空");
        Objects.requireNonNull(pollMaxBackoff, "pollMaxBackoff 不能为空");
        Objects.requireNonNull(shutdownTimeout, "shutdownTimeout 不能为空");
        if (leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("leaseDuration 必须为正数");
        }
        if (pollMinBackoff.isZero() || pollMinBackoff.isNegative()) {
            throw new IllegalArgumentException("pollMinBackoff 必须为正数");
        }
        if (pollMaxBackoff.compareTo(pollMinBackoff) < 0) {
            throw new IllegalArgumentException("pollMaxBackoff 不能小于 pollMinBackoff");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String nodeId = "node-" + UUID.randomUUID();
        private String workerGroup = WorkerGroup.DEFAULT_NAME;
        private boolean schedulerEnabled = true;
        private boolean workerEnabled = true;
        private Duration schedulerScanInterval = Duration.ofMillis(500);
        private int schedulerBatchSize = 100;
        private int maxConcurrency = Math.max(2, Runtime.getRuntime().availableProcessors() * 2);
        private int claimBatchSize;
        private Duration leaseDuration = Duration.ofSeconds(60);
        private Duration pollMinBackoff = Duration.ofMillis(200);
        private Duration pollMaxBackoff = Duration.ofSeconds(2);
        private Duration shutdownTimeout = Duration.ofSeconds(10);
        private boolean virtualThreads = Boolean.getBoolean("ateng.job.virtual-threads");

        public Builder nodeId(String nodeId) {
            this.nodeId = nodeId;
            return this;
        }

        public Builder workerGroup(String workerGroup) {
            this.workerGroup = workerGroup;
            return this;
        }

        public Builder schedulerEnabled(boolean schedulerEnabled) {
            this.schedulerEnabled = schedulerEnabled;
            return this;
        }

        public Builder workerEnabled(boolean workerEnabled) {
            this.workerEnabled = workerEnabled;
            return this;
        }

        public Builder schedulerScanInterval(Duration schedulerScanInterval) {
            this.schedulerScanInterval = schedulerScanInterval;
            return this;
        }

        public Builder schedulerBatchSize(int schedulerBatchSize) {
            this.schedulerBatchSize = schedulerBatchSize;
            return this;
        }

        public Builder maxConcurrency(int maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
            return this;
        }

        public Builder claimBatchSize(int claimBatchSize) {
            this.claimBatchSize = claimBatchSize;
            return this;
        }

        public Builder leaseDuration(Duration leaseDuration) {
            this.leaseDuration = leaseDuration;
            return this;
        }

        public Builder pollMinBackoff(Duration pollMinBackoff) {
            this.pollMinBackoff = pollMinBackoff;
            return this;
        }

        public Builder pollMaxBackoff(Duration pollMaxBackoff) {
            this.pollMaxBackoff = pollMaxBackoff;
            return this;
        }

        public Builder shutdownTimeout(Duration shutdownTimeout) {
            this.shutdownTimeout = shutdownTimeout;
            return this;
        }

        public Builder virtualThreads(boolean virtualThreads) {
            this.virtualThreads = virtualThreads;
            return this;
        }

        public JobEngineConfig build() {
            int batch = claimBatchSize > 0 ? claimBatchSize : maxConcurrency;
            return new JobEngineConfig(nodeId, workerGroup, schedulerEnabled, workerEnabled,
                    schedulerScanInterval, schedulerBatchSize, maxConcurrency, batch,
                    leaseDuration, pollMinBackoff, pollMaxBackoff, shutdownTimeout, virtualThreads);
        }
    }
}
