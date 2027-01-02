package io.github.atengk.job.engine;

import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.NodeIdentitySupport;
import io.github.atengk.job.core.model.ShardingDefaults;
import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.model.WorkflowDefaults;
import io.github.atengk.job.core.spi.JobLogStore;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * {@link JobEngine} 运行参数配置对象，含正交节点角色开关、租约续期、巡检、超时宽限、离线阈值与致命异常清单。
 *
 * @param nodeId                 节点唯一标识，缺省随机生成
 * @param workerGroup            默认工作组名称
 * @param schedulerEnabled       是否启用 Active-Active 周期调度扫描角色
 * @param workerEnabled          是否启用 Pull 任务执行角色
 * @param consoleEnabled         是否标记启用控制台角色（写入 {@code WorkerNode} 角色掩码）
 * @param schedulerScanInterval  周期调度扫描间隔，必须为正数
 * @param schedulerBatchSize     单次扫描到期定义上限，必须 > 0
 * @param maxConcurrency         并发执行槽位上限（经由 {@code Semaphore} 管控），必须 > 0
 * @param claimBatchSize         单次批量认领上限，必须 > 0
 * @param leaseDuration          租约有效期，默认 {@code 60s}，必须为正数
 * @param heartbeatInterval      租约批量续期与节点存活心跳间隔，默认 {@code 15s}，必须为正数
 * @param leaseSweepInterval     过期租约扫描与离线节点判定间隔，默认 {@code 15s}，必须为正数
 * @param leaseSweepBatchSize    单次过期租约扫描上限，默认 {@code 100}，必须 > 0
 * @param timeoutGracePeriod     硬超时中断后的优雅收尾宽限期，默认 {@code 5s}，不能为负
 * @param workerOfflineThreshold {@code WorkerNode} 无心跳离线判定阈值，默认 {@code 45s}，必须为正数
 * @param pollMinBackoff         空轮询最小退避间隔，必须为正数
 * @param pollMaxBackoff         空轮询最大退避间隔，必须 >= {@code pollMinBackoff}
 * @param shutdownTimeout        优雅停机排空等待上限
 * @param virtualThreads         是否请求在 JDK 21+ 环境下启用虚拟线程执行器
 * @param fatalExceptions        直接短路进入终态 {@code FAILED}（不重试）的致命异常类集合
 * @param retentionEnabled       是否在 {@code schedulerEnabled=true} 节点启用低冲击 Retention 自动清理
 * @param retentionInterval      Retention 清理周期，默认 {@code 1h}，必须为正数
 * @param executionRetention     终态 {@code JobExecution} 保留时长，默认 {@code 30d}，必须为正数
 * @param logRetention           非活跃执行日志保留时长，默认 {@code 7d}，必须为正数
 * @param offlineNodeRetention   离线 {@code WorkerNode} 保留时长，默认 {@code 1h}，必须为正数
 * @param retentionBatchSize     Retention 单批删除上限，默认 {@code 500}，必须 > 0
 * @param retentionBatchPause    Retention 批间休眠间隔，默认 {@code 100ms}，不能为负
 * @param logBatchSize           结构化日志攒批大小阈值，默认 {@code 100}，必须 > 0
 * @param logFlushInterval        结构化日志定时刷写周期，默认 {@code 250ms}，必须为正数
 * @param logMaxLinesPerExecution 单次执行日志软上限，默认 {@code 50,000}，必须 > 0
 * @param mirrorLogToSlf4j               是否将 {@code ctx.log()} 同步镜像输出到宿主 SLF4J（默认 {@code true}）
 * @param claimLongPollWait              跨库长轮询认领单次挂起等待上限，默认 {@link Duration#ZERO}（立即返回），不能为负
 * @param definitionRevisionRetentionCount 单个定义保留的最新 {@code DefinitionRevision} 修订条数上限，默认 {@code 100}，必须 > 0
 * @param maxOutputBytes                   单次执行受控结构化输出 {@code output_json} 最大 UTF-8 字节上限，默认 {@code 65,536}（64 KiB），必须 > 0
 * @param shardingMaxShards                单次 {@code SHARD_MAP} 允许产出的最大分片数上限，默认 {@code 10,000}，必须 > 0
 * @param shardingMaxShardPayloadBytes     单个分片载荷 JSON 最大 UTF-8 字节上限，默认 {@code 16,384}（16 KiB），必须 > 0
 * @param shardingDispatchBatchSize        {@code SHARD_MAP} 分批幂等落盘子分片的单批数量，默认 {@code 500}，必须 > 0
 * @param shardingReducePageSize           {@code SHARD_REDUCE} 游标分页流式读取单页条数，默认 {@code 200}，范围 {@code 1..1000}
 * @param workflowMaxNodes                 单张 {@code WorkflowDag} 允许的最大节点数上限，默认 {@code 200}，必须 > 0
 * @param workflowRunRetention             终态 {@code WorkflowRun} 及关联 {@code WorkflowNodeRun} 保留时长，默认 {@code 30d}，必须为正数
 * @param workflowRevisionRetentionCount   单个工作流保留的最新 {@code WorkflowRevision} 修订条数上限，默认 {@code 100}，必须 > 0
 * @param failFastOnStartupRegister        纯远程 Worker 启动期上报 {@code JobHandler} 元数据失败时是否立即阻断启动（默认 {@code false}，容错放行并后台按组补偿建档）
 * @param removeNodeOnGracefulShutdown     优雅停机时是否直接物理移除 {@code WorkerNode} 记录（默认 {@code false}，保留短期离线观测窗）
 * @param runtimeMetadata                  可选节点运行环境观测元数据 JSON（为空时由引擎自动填充基础 JDK/OS/PID 信息）
 * @author Ateng
 * @since 2026-12-27
 */
public record JobEngineConfig(
        String nodeId,
        String workerGroup,
        boolean schedulerEnabled,
        boolean workerEnabled,
        boolean consoleEnabled,
        Duration schedulerScanInterval,
        int schedulerBatchSize,
        int maxConcurrency,
        int claimBatchSize,
        Duration leaseDuration,
        Duration heartbeatInterval,
        Duration leaseSweepInterval,
        int leaseSweepBatchSize,
        Duration timeoutGracePeriod,
        Duration workerOfflineThreshold,
        Duration pollMinBackoff,
        Duration pollMaxBackoff,
        Duration shutdownTimeout,
        boolean virtualThreads,
        Set<Class<? extends Throwable>> fatalExceptions,
        boolean retentionEnabled,
        Duration retentionInterval,
        Duration executionRetention,
        Duration logRetention,
        Duration offlineNodeRetention,
        int retentionBatchSize,
        Duration retentionBatchPause,
        int logBatchSize,
        Duration logFlushInterval,
        int logMaxLinesPerExecution,
        boolean mirrorLogToSlf4j,
        Duration claimLongPollWait,
        int definitionRevisionRetentionCount,
        int maxOutputBytes,
        int shardingMaxShards,
        int shardingMaxShardPayloadBytes,
        int shardingDispatchBatchSize,
        int shardingReducePageSize,
        int workflowMaxNodes,
        Duration workflowRunRetention,
        int workflowRevisionRetentionCount,
        boolean failFastOnStartupRegister,
        boolean removeNodeOnGracefulShutdown,
        String runtimeMetadata
) {

    /**
     * 离线 {@code WorkerNode} 默认保留时长（1 小时）。
     */
    public static final Duration DEFAULT_OFFLINE_NODE_RETENTION = Duration.ofHours(1);

    /**
     * 优雅停机是否直接物理删除节点记录默认策略（默认 {@code false}，保留 1h 离线观测窗）。
     */
    public static final boolean DEFAULT_REMOVE_NODE_ON_GRACEFUL_SHUTDOWN = false;

    /**
     * 纯远程 Worker 启动期上报处理器失败默认策略：容错放行并由后台心跳联动补偿建档（{@code false}）。
     */
    public static final boolean DEFAULT_FAIL_FAST_ON_STARTUP_REGISTER = false;

    /**
     * 终态 {@code WorkflowRun} 默认保留时长（30 天）。
     */
    public static final Duration DEFAULT_WORKFLOW_RUN_RETENTION = Duration.ofDays(30);

    /**
     * 单个 {@code WorkflowDefinition} 默认保留的最新审计修订版本数上限（100 条）。
     */
    public static final int DEFAULT_WORKFLOW_REVISION_RETENTION_COUNT = 100;

    /**
     * 单张 {@code WorkflowDag} 默认最大节点数上限（200）。
     */
    public static final int DEFAULT_WORKFLOW_MAX_NODES = WorkflowDefaults.DEFAULT_MAX_NODES;

    /**
     * 单个 {@code JobDefinition} 默认保留的最新审计修订版本数上限。
     */
    public static final int DEFAULT_DEFINITION_REVISION_RETENTION_COUNT = 100;

    /**
     * 单次 {@code JobExecution} 结构化输出 {@code output_json} 默认最大 UTF-8 字节上限（64 KiB）。
     */
    public static final int DEFAULT_MAX_OUTPUT_BYTES = JobResult.DEFAULT_MAX_OUTPUT_BYTES;

    /**
     * 单次 {@code SHARD_MAP} 默认最大分片数上限（10,000）。
     */
    public static final int DEFAULT_SHARDING_MAX_SHARDS = ShardingDefaults.DEFAULT_MAX_SHARDS;

    /**
     * 单个分片 JSON 载荷默认最大 UTF-8 字节上限（16 KiB）。
     */
    public static final int DEFAULT_SHARDING_MAX_SHARD_PAYLOAD_BYTES = ShardingDefaults.DEFAULT_MAX_SHARD_PAYLOAD_BYTES;

    /**
     * {@code SHARD_MAP} 默认单批幂等下发分片数（500）。
     */
    public static final int DEFAULT_SHARDING_DISPATCH_BATCH_SIZE = ShardingDefaults.DEFAULT_DISPATCH_BATCH_SIZE;

    /**
     * {@code SHARD_REDUCE} 默认游标分页单页条数（200）。
     */
    public static final int DEFAULT_SHARDING_REDUCE_PAGE_SIZE = ShardingDefaults.DEFAULT_REDUCE_PAGE_SIZE;

    /**
     * 兼容 42 参构造器（缺省 {@code removeNodeOnGracefulShutdown = false}、{@code runtimeMetadata = null}）。
     */
    public JobEngineConfig(String nodeId,
                           String workerGroup,
                           boolean schedulerEnabled,
                           boolean workerEnabled,
                           boolean consoleEnabled,
                           Duration schedulerScanInterval,
                           int schedulerBatchSize,
                           int maxConcurrency,
                           int claimBatchSize,
                           Duration leaseDuration,
                           Duration heartbeatInterval,
                           Duration leaseSweepInterval,
                           int leaseSweepBatchSize,
                           Duration timeoutGracePeriod,
                           Duration workerOfflineThreshold,
                           Duration pollMinBackoff,
                           Duration pollMaxBackoff,
                           Duration shutdownTimeout,
                           boolean virtualThreads,
                           Set<Class<? extends Throwable>> fatalExceptions,
                           boolean retentionEnabled,
                           Duration retentionInterval,
                           Duration executionRetention,
                           Duration logRetention,
                           Duration offlineNodeRetention,
                           int retentionBatchSize,
                           Duration retentionBatchPause,
                           int logBatchSize,
                           Duration logFlushInterval,
                           int logMaxLinesPerExecution,
                           boolean mirrorLogToSlf4j,
                           Duration claimLongPollWait,
                           int definitionRevisionRetentionCount,
                           int maxOutputBytes,
                           int shardingMaxShards,
                           int shardingMaxShardPayloadBytes,
                           int shardingDispatchBatchSize,
                           int shardingReducePageSize,
                           int workflowMaxNodes,
                           Duration workflowRunRetention,
                           int workflowRevisionRetentionCount,
                           boolean failFastOnStartupRegister) {
        this(nodeId, workerGroup, schedulerEnabled, workerEnabled, consoleEnabled,
                schedulerScanInterval, schedulerBatchSize, maxConcurrency, claimBatchSize,
                leaseDuration, heartbeatInterval, leaseSweepInterval, leaseSweepBatchSize,
                timeoutGracePeriod, workerOfflineThreshold, pollMinBackoff, pollMaxBackoff,
                shutdownTimeout, virtualThreads, fatalExceptions, retentionEnabled,
                retentionInterval, executionRetention, logRetention, offlineNodeRetention,
                retentionBatchSize, retentionBatchPause, logBatchSize, logFlushInterval,
                logMaxLinesPerExecution, mirrorLogToSlf4j, claimLongPollWait,
                definitionRevisionRetentionCount, maxOutputBytes,
                shardingMaxShards, shardingMaxShardPayloadBytes,
                shardingDispatchBatchSize, shardingReducePageSize, workflowMaxNodes,
                workflowRunRetention, workflowRevisionRetentionCount, failFastOnStartupRegister,
                DEFAULT_REMOVE_NODE_ON_GRACEFUL_SHUTDOWN, null);
    }

    /**
     * 兼容 41 参构造器（缺省 {@code failFastOnStartupRegister = false}）。
     */
    public JobEngineConfig(String nodeId,
                           String workerGroup,
                           boolean schedulerEnabled,
                           boolean workerEnabled,
                           boolean consoleEnabled,
                           Duration schedulerScanInterval,
                           int schedulerBatchSize,
                           int maxConcurrency,
                           int claimBatchSize,
                           Duration leaseDuration,
                           Duration heartbeatInterval,
                           Duration leaseSweepInterval,
                           int leaseSweepBatchSize,
                           Duration timeoutGracePeriod,
                           Duration workerOfflineThreshold,
                           Duration pollMinBackoff,
                           Duration pollMaxBackoff,
                           Duration shutdownTimeout,
                           boolean virtualThreads,
                           Set<Class<? extends Throwable>> fatalExceptions,
                           boolean retentionEnabled,
                           Duration retentionInterval,
                           Duration executionRetention,
                           Duration logRetention,
                           Duration offlineNodeRetention,
                           int retentionBatchSize,
                           Duration retentionBatchPause,
                           int logBatchSize,
                           Duration logFlushInterval,
                           int logMaxLinesPerExecution,
                           boolean mirrorLogToSlf4j,
                           Duration claimLongPollWait,
                           int definitionRevisionRetentionCount,
                           int maxOutputBytes,
                           int shardingMaxShards,
                           int shardingMaxShardPayloadBytes,
                           int shardingDispatchBatchSize,
                           int shardingReducePageSize,
                           int workflowMaxNodes,
                           Duration workflowRunRetention,
                           int workflowRevisionRetentionCount) {
        this(nodeId, workerGroup, schedulerEnabled, workerEnabled, consoleEnabled,
                schedulerScanInterval, schedulerBatchSize, maxConcurrency, claimBatchSize,
                leaseDuration, heartbeatInterval, leaseSweepInterval, leaseSweepBatchSize,
                timeoutGracePeriod, workerOfflineThreshold, pollMinBackoff, pollMaxBackoff,
                shutdownTimeout, virtualThreads, fatalExceptions, retentionEnabled,
                retentionInterval, executionRetention, logRetention, offlineNodeRetention,
                retentionBatchSize, retentionBatchPause, logBatchSize, logFlushInterval,
                logMaxLinesPerExecution, mirrorLogToSlf4j, claimLongPollWait,
                definitionRevisionRetentionCount, maxOutputBytes,
                shardingMaxShards, shardingMaxShardPayloadBytes,
                shardingDispatchBatchSize, shardingReducePageSize, workflowMaxNodes,
                workflowRunRetention, workflowRevisionRetentionCount,
                DEFAULT_FAIL_FAST_ON_STARTUP_REGISTER);
    }

    /**
     * 兼容 M3-04/M3-05 39 参构造器（缺省 {@code workflowRunRetention = 30d}、{@code workflowRevisionRetentionCount = 100}）。
     */
    public JobEngineConfig(String nodeId,
                           String workerGroup,
                           boolean schedulerEnabled,
                           boolean workerEnabled,
                           boolean consoleEnabled,
                           Duration schedulerScanInterval,
                           int schedulerBatchSize,
                           int maxConcurrency,
                           int claimBatchSize,
                           Duration leaseDuration,
                           Duration heartbeatInterval,
                           Duration leaseSweepInterval,
                           int leaseSweepBatchSize,
                           Duration timeoutGracePeriod,
                           Duration workerOfflineThreshold,
                           Duration pollMinBackoff,
                           Duration pollMaxBackoff,
                           Duration shutdownTimeout,
                           boolean virtualThreads,
                           Set<Class<? extends Throwable>> fatalExceptions,
                           boolean retentionEnabled,
                           Duration retentionInterval,
                           Duration executionRetention,
                           Duration logRetention,
                           Duration offlineNodeRetention,
                           int retentionBatchSize,
                           Duration retentionBatchPause,
                           int logBatchSize,
                           Duration logFlushInterval,
                           int logMaxLinesPerExecution,
                           boolean mirrorLogToSlf4j,
                           Duration claimLongPollWait,
                           int definitionRevisionRetentionCount,
                           int maxOutputBytes,
                           int shardingMaxShards,
                           int shardingMaxShardPayloadBytes,
                           int shardingDispatchBatchSize,
                           int shardingReducePageSize,
                           int workflowMaxNodes) {
        this(nodeId, workerGroup, schedulerEnabled, workerEnabled, consoleEnabled,
                schedulerScanInterval, schedulerBatchSize, maxConcurrency, claimBatchSize,
                leaseDuration, heartbeatInterval, leaseSweepInterval, leaseSweepBatchSize,
                timeoutGracePeriod, workerOfflineThreshold, pollMinBackoff, pollMaxBackoff,
                shutdownTimeout, virtualThreads, fatalExceptions, retentionEnabled,
                retentionInterval, executionRetention, logRetention, offlineNodeRetention,
                retentionBatchSize, retentionBatchPause, logBatchSize, logFlushInterval,
                logMaxLinesPerExecution, mirrorLogToSlf4j, claimLongPollWait,
                definitionRevisionRetentionCount, maxOutputBytes,
                shardingMaxShards, shardingMaxShardPayloadBytes,
                shardingDispatchBatchSize, shardingReducePageSize, workflowMaxNodes,
                DEFAULT_WORKFLOW_RUN_RETENTION, DEFAULT_WORKFLOW_REVISION_RETENTION_COUNT);
    }

    /**
     * 兼容 M3-02/M3-03 38 参构造器（缺省 {@code workflowMaxNodes = 200}）。
     */
    public JobEngineConfig(String nodeId,
                           String workerGroup,
                           boolean schedulerEnabled,
                           boolean workerEnabled,
                           boolean consoleEnabled,
                           Duration schedulerScanInterval,
                           int schedulerBatchSize,
                           int maxConcurrency,
                           int claimBatchSize,
                           Duration leaseDuration,
                           Duration heartbeatInterval,
                           Duration leaseSweepInterval,
                           int leaseSweepBatchSize,
                           Duration timeoutGracePeriod,
                           Duration workerOfflineThreshold,
                           Duration pollMinBackoff,
                           Duration pollMaxBackoff,
                           Duration shutdownTimeout,
                           boolean virtualThreads,
                           Set<Class<? extends Throwable>> fatalExceptions,
                           boolean retentionEnabled,
                           Duration retentionInterval,
                           Duration executionRetention,
                           Duration logRetention,
                           Duration offlineNodeRetention,
                           int retentionBatchSize,
                           Duration retentionBatchPause,
                           int logBatchSize,
                           Duration logFlushInterval,
                           int logMaxLinesPerExecution,
                           boolean mirrorLogToSlf4j,
                           Duration claimLongPollWait,
                           int definitionRevisionRetentionCount,
                           int maxOutputBytes,
                           int shardingMaxShards,
                           int shardingMaxShardPayloadBytes,
                           int shardingDispatchBatchSize,
                           int shardingReducePageSize) {
        this(nodeId, workerGroup, schedulerEnabled, workerEnabled, consoleEnabled,
                schedulerScanInterval, schedulerBatchSize, maxConcurrency, claimBatchSize,
                leaseDuration, heartbeatInterval, leaseSweepInterval, leaseSweepBatchSize,
                timeoutGracePeriod, workerOfflineThreshold, pollMinBackoff, pollMaxBackoff,
                shutdownTimeout, virtualThreads, fatalExceptions, retentionEnabled,
                retentionInterval, executionRetention, logRetention, offlineNodeRetention,
                retentionBatchSize, retentionBatchPause, logBatchSize, logFlushInterval,
                logMaxLinesPerExecution, mirrorLogToSlf4j, claimLongPollWait,
                definitionRevisionRetentionCount, maxOutputBytes,
                shardingMaxShards, shardingMaxShardPayloadBytes,
                shardingDispatchBatchSize, shardingReducePageSize, DEFAULT_WORKFLOW_MAX_NODES);
    }

    /**
     * 兼容 M3-01 34 参构造器（动态切片护栏与分页步长采用缺省基线）。
     */
    public JobEngineConfig(String nodeId,
                           String workerGroup,
                           boolean schedulerEnabled,
                           boolean workerEnabled,
                           boolean consoleEnabled,
                           Duration schedulerScanInterval,
                           int schedulerBatchSize,
                           int maxConcurrency,
                           int claimBatchSize,
                           Duration leaseDuration,
                           Duration heartbeatInterval,
                           Duration leaseSweepInterval,
                           int leaseSweepBatchSize,
                           Duration timeoutGracePeriod,
                           Duration workerOfflineThreshold,
                           Duration pollMinBackoff,
                           Duration pollMaxBackoff,
                           Duration shutdownTimeout,
                           boolean virtualThreads,
                           Set<Class<? extends Throwable>> fatalExceptions,
                           boolean retentionEnabled,
                           Duration retentionInterval,
                           Duration executionRetention,
                           Duration logRetention,
                           Duration offlineNodeRetention,
                           int retentionBatchSize,
                           Duration retentionBatchPause,
                           int logBatchSize,
                           Duration logFlushInterval,
                           int logMaxLinesPerExecution,
                           boolean mirrorLogToSlf4j,
                           Duration claimLongPollWait,
                           int definitionRevisionRetentionCount,
                           int maxOutputBytes) {
        this(nodeId, workerGroup, schedulerEnabled, workerEnabled, consoleEnabled,
                schedulerScanInterval, schedulerBatchSize, maxConcurrency, claimBatchSize,
                leaseDuration, heartbeatInterval, leaseSweepInterval, leaseSweepBatchSize,
                timeoutGracePeriod, workerOfflineThreshold, pollMinBackoff, pollMaxBackoff,
                shutdownTimeout, virtualThreads, fatalExceptions, retentionEnabled,
                retentionInterval, executionRetention, logRetention, offlineNodeRetention,
                retentionBatchSize, retentionBatchPause, logBatchSize, logFlushInterval,
                logMaxLinesPerExecution, mirrorLogToSlf4j, claimLongPollWait,
                definitionRevisionRetentionCount, maxOutputBytes,
                DEFAULT_SHARDING_MAX_SHARDS, DEFAULT_SHARDING_MAX_SHARD_PAYLOAD_BYTES,
                DEFAULT_SHARDING_DISPATCH_BATCH_SIZE, DEFAULT_SHARDING_REDUCE_PAGE_SIZE);
    }

    /**
     * 兼容 M2 33 参构造器（缺省 {@code maxOutputBytes = 65_536}）。
     */
    public JobEngineConfig(String nodeId,
                           String workerGroup,
                           boolean schedulerEnabled,
                           boolean workerEnabled,
                           boolean consoleEnabled,
                           Duration schedulerScanInterval,
                           int schedulerBatchSize,
                           int maxConcurrency,
                           int claimBatchSize,
                           Duration leaseDuration,
                           Duration heartbeatInterval,
                           Duration leaseSweepInterval,
                           int leaseSweepBatchSize,
                           Duration timeoutGracePeriod,
                           Duration workerOfflineThreshold,
                           Duration pollMinBackoff,
                           Duration pollMaxBackoff,
                           Duration shutdownTimeout,
                           boolean virtualThreads,
                           Set<Class<? extends Throwable>> fatalExceptions,
                           boolean retentionEnabled,
                           Duration retentionInterval,
                           Duration executionRetention,
                           Duration logRetention,
                           Duration offlineNodeRetention,
                           int retentionBatchSize,
                           Duration retentionBatchPause,
                           int logBatchSize,
                           Duration logFlushInterval,
                           int logMaxLinesPerExecution,
                           boolean mirrorLogToSlf4j,
                           Duration claimLongPollWait,
                           int definitionRevisionRetentionCount) {
        this(nodeId, workerGroup, schedulerEnabled, workerEnabled, consoleEnabled,
                schedulerScanInterval, schedulerBatchSize, maxConcurrency, claimBatchSize,
                leaseDuration, heartbeatInterval, leaseSweepInterval, leaseSweepBatchSize,
                timeoutGracePeriod, workerOfflineThreshold, pollMinBackoff, pollMaxBackoff,
                shutdownTimeout, virtualThreads, fatalExceptions, retentionEnabled,
                retentionInterval, executionRetention, logRetention, offlineNodeRetention,
                retentionBatchSize, retentionBatchPause, logBatchSize, logFlushInterval,
                logMaxLinesPerExecution, mirrorLogToSlf4j, claimLongPollWait,
                definitionRevisionRetentionCount, DEFAULT_MAX_OUTPUT_BYTES);
    }

    /**
     * 兼容 M2-04 32 参构造器（缺省 {@code definitionRevisionRetentionCount = 100}）。
     */
    public JobEngineConfig(String nodeId,
                           String workerGroup,
                           boolean schedulerEnabled,
                           boolean workerEnabled,
                           boolean consoleEnabled,
                           Duration schedulerScanInterval,
                           int schedulerBatchSize,
                           int maxConcurrency,
                           int claimBatchSize,
                           Duration leaseDuration,
                           Duration heartbeatInterval,
                           Duration leaseSweepInterval,
                           int leaseSweepBatchSize,
                           Duration timeoutGracePeriod,
                           Duration workerOfflineThreshold,
                           Duration pollMinBackoff,
                           Duration pollMaxBackoff,
                           Duration shutdownTimeout,
                           boolean virtualThreads,
                           Set<Class<? extends Throwable>> fatalExceptions,
                           boolean retentionEnabled,
                           Duration retentionInterval,
                           Duration executionRetention,
                           Duration logRetention,
                           Duration offlineNodeRetention,
                           int retentionBatchSize,
                           Duration retentionBatchPause,
                           int logBatchSize,
                           Duration logFlushInterval,
                           int logMaxLinesPerExecution,
                           boolean mirrorLogToSlf4j,
                           Duration claimLongPollWait) {
        this(nodeId, workerGroup, schedulerEnabled, workerEnabled, consoleEnabled,
                schedulerScanInterval, schedulerBatchSize, maxConcurrency, claimBatchSize,
                leaseDuration, heartbeatInterval, leaseSweepInterval, leaseSweepBatchSize,
                timeoutGracePeriod, workerOfflineThreshold, pollMinBackoff, pollMaxBackoff,
                shutdownTimeout, virtualThreads, fatalExceptions, retentionEnabled,
                retentionInterval, executionRetention, logRetention, offlineNodeRetention,
                retentionBatchSize, retentionBatchPause, logBatchSize, logFlushInterval,
                logMaxLinesPerExecution, mirrorLogToSlf4j, claimLongPollWait,
                DEFAULT_DEFINITION_REVISION_RETENTION_COUNT);
    }

    /**
     * 兼容 M1 31 参构造器（缺省 {@code claimLongPollWait = Duration.ZERO}、{@code definitionRevisionRetentionCount = 100}）。
     */
    public JobEngineConfig(String nodeId,
                           String workerGroup,
                           boolean schedulerEnabled,
                           boolean workerEnabled,
                           boolean consoleEnabled,
                           Duration schedulerScanInterval,
                           int schedulerBatchSize,
                           int maxConcurrency,
                           int claimBatchSize,
                           Duration leaseDuration,
                           Duration heartbeatInterval,
                           Duration leaseSweepInterval,
                           int leaseSweepBatchSize,
                           Duration timeoutGracePeriod,
                           Duration workerOfflineThreshold,
                           Duration pollMinBackoff,
                           Duration pollMaxBackoff,
                           Duration shutdownTimeout,
                           boolean virtualThreads,
                           Set<Class<? extends Throwable>> fatalExceptions,
                           boolean retentionEnabled,
                           Duration retentionInterval,
                           Duration executionRetention,
                           Duration logRetention,
                           Duration offlineNodeRetention,
                           int retentionBatchSize,
                           Duration retentionBatchPause,
                           int logBatchSize,
                           Duration logFlushInterval,
                           int logMaxLinesPerExecution,
                           boolean mirrorLogToSlf4j) {
        this(nodeId, workerGroup, schedulerEnabled, workerEnabled, consoleEnabled,
                schedulerScanInterval, schedulerBatchSize, maxConcurrency, claimBatchSize,
                leaseDuration, heartbeatInterval, leaseSweepInterval, leaseSweepBatchSize,
                timeoutGracePeriod, workerOfflineThreshold, pollMinBackoff, pollMaxBackoff,
                shutdownTimeout, virtualThreads, fatalExceptions, retentionEnabled,
                retentionInterval, executionRetention, logRetention, offlineNodeRetention,
                retentionBatchSize, retentionBatchPause, logBatchSize, logFlushInterval,
                logMaxLinesPerExecution, mirrorLogToSlf4j, Duration.ZERO,
                DEFAULT_DEFINITION_REVISION_RETENTION_COUNT);
    }

    public JobEngineConfig {
        NodeIdentitySupport.rejectControlChars(workerGroup, "workerGroup");
        if (workerGroup == null || workerGroup.isBlank()) {
            workerGroup = WorkerGroup.DEFAULT_NAME;
        } else {
            workerGroup = workerGroup.trim();
            if (workerGroup.length() > JobInputValidator.MAX_WORKER_GROUP_LENGTH) {
                throw new IllegalArgumentException(
                        "workerGroup 长度不能超过 " + JobInputValidator.MAX_WORKER_GROUP_LENGTH
                                + " 个字符（当前 " + workerGroup.length() + "）");
            }
        }
        String explicitNodeId = NodeIdentitySupport.validateExplicitNodeId(nodeId);
        if (explicitNodeId == null) {
            nodeId = NodeIdentitySupport.resolveDefaultNodeId(null, workerGroup, null, null);
        } else {
            nodeId = explicitNodeId;
        }
        requirePositive(schedulerScanInterval, "schedulerScanInterval");
        if (schedulerBatchSize <= 0) {
            throw new IllegalArgumentException("schedulerBatchSize 必须大于 0");
        }
        if (maxConcurrency <= 0) {
            throw new IllegalArgumentException("maxConcurrency 必须大于 0");
        }
        if (claimBatchSize <= 0) {
            throw new IllegalArgumentException("claimBatchSize 必须大于 0");
        }
        requirePositive(leaseDuration, "leaseDuration");
        requirePositive(heartbeatInterval, "heartbeatInterval");
        requirePositive(leaseSweepInterval, "leaseSweepInterval");
        if (leaseSweepBatchSize <= 0) {
            throw new IllegalArgumentException("leaseSweepBatchSize 必须大于 0");
        }
        Objects.requireNonNull(timeoutGracePeriod, "timeoutGracePeriod 不能为空");
        if (timeoutGracePeriod.isNegative()) {
            throw new IllegalArgumentException("timeoutGracePeriod 不能为负数");
        }
        requirePositive(workerOfflineThreshold, "workerOfflineThreshold");
        requirePositive(pollMinBackoff, "pollMinBackoff");
        Objects.requireNonNull(pollMaxBackoff, "pollMaxBackoff 不能为空");
        Objects.requireNonNull(shutdownTimeout, "shutdownTimeout 不能为空");
        if (pollMaxBackoff.compareTo(pollMinBackoff) < 0) {
            throw new IllegalArgumentException("pollMaxBackoff 不能小于 pollMinBackoff");
        }
        fatalExceptions = fatalExceptions == null ? Set.of() : Set.copyOf(fatalExceptions);
        requirePositive(retentionInterval, "retentionInterval");
        requirePositive(executionRetention, "executionRetention");
        requirePositive(logRetention, "logRetention");
        requirePositive(offlineNodeRetention, "offlineNodeRetention");
        if (retentionBatchSize <= 0) {
            throw new IllegalArgumentException("retentionBatchSize 必须大于 0");
        }
        Objects.requireNonNull(retentionBatchPause, "retentionBatchPause 不能为空");
        if (retentionBatchPause.isNegative()) {
            throw new IllegalArgumentException("retentionBatchPause 不能为负数");
        }
        if (logBatchSize <= 0) {
            throw new IllegalArgumentException("logBatchSize 必须大于 0");
        }
        requirePositive(logFlushInterval, "logFlushInterval");
        if (logMaxLinesPerExecution <= 0) {
            throw new IllegalArgumentException("logMaxLinesPerExecution 必须大于 0");
        }
        Objects.requireNonNull(claimLongPollWait, "claimLongPollWait 不能为空");
        if (claimLongPollWait.isNegative()) {
            throw new IllegalArgumentException("claimLongPollWait 不能为负数");
        }
        if (definitionRevisionRetentionCount <= 0) {
            throw new IllegalArgumentException("definitionRevisionRetentionCount 必须大于 0");
        }
        if (maxOutputBytes <= 0) {
            throw new IllegalArgumentException("maxOutputBytes 必须大于 0");
        }
        if (shardingMaxShards <= 0) {
            throw new IllegalArgumentException("shardingMaxShards 必须大于 0");
        }
        if (shardingMaxShardPayloadBytes <= 0) {
            throw new IllegalArgumentException("shardingMaxShardPayloadBytes 必须大于 0");
        }
        if (shardingDispatchBatchSize <= 0) {
            throw new IllegalArgumentException("shardingDispatchBatchSize 必须大于 0");
        }
        if (shardingReducePageSize <= 0 || shardingReducePageSize > ShardingDefaults.MAX_REDUCE_PAGE_SIZE) {
            throw new IllegalArgumentException(
                    "shardingReducePageSize 必须在 1.." + ShardingDefaults.MAX_REDUCE_PAGE_SIZE + " 之间");
        }
        if (workflowMaxNodes <= 0) {
            throw new IllegalArgumentException("workflowMaxNodes 必须大于 0");
        }
        requirePositive(workflowRunRetention, "workflowRunRetention");
        if (workflowRevisionRetentionCount <= 0) {
            throw new IllegalArgumentException("workflowRevisionRetentionCount 必须大于 0");
        }
    }

    private static void requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name + " 不能为空");
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " 必须为正数");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String nodeId;
        private String workerGroup = WorkerGroup.DEFAULT_NAME;
        private boolean schedulerEnabled = true;
        private boolean workerEnabled = true;
        private boolean consoleEnabled = false;
        private Duration schedulerScanInterval = Duration.ofMillis(500);
        private int schedulerBatchSize = 100;
        private int maxConcurrency = Math.max(2, Runtime.getRuntime().availableProcessors() * 2);
        private int claimBatchSize;
        private Duration leaseDuration = Duration.ofSeconds(60);
        private Duration heartbeatInterval = Duration.ofSeconds(15);
        private Duration leaseSweepInterval = Duration.ofSeconds(15);
        private int leaseSweepBatchSize = 100;
        private Duration timeoutGracePeriod = Duration.ofSeconds(5);
        private Duration workerOfflineThreshold = Duration.ofSeconds(45);
        private Duration pollMinBackoff = Duration.ofMillis(200);
        private Duration pollMaxBackoff = Duration.ofSeconds(2);
        private Duration shutdownTimeout = Duration.ofSeconds(10);
        private boolean virtualThreads = Boolean.getBoolean("ateng.job.virtual-threads");
        private final Set<Class<? extends Throwable>> fatalExceptions = new LinkedHashSet<>();
        private boolean retentionEnabled = true;
        private Duration retentionInterval = Duration.ofHours(1);
        private Duration executionRetention = Duration.ofDays(30);
        private Duration logRetention = Duration.ofDays(7);
        private Duration offlineNodeRetention = DEFAULT_OFFLINE_NODE_RETENTION;
        private int retentionBatchSize = 500;
        private Duration retentionBatchPause = Duration.ofMillis(100);
        private int logBatchSize = 100;
        private Duration logFlushInterval = Duration.ofMillis(250);
        private int logMaxLinesPerExecution = JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION;
        private boolean mirrorLogToSlf4j = true;
        private Duration claimLongPollWait = Duration.ZERO;
        private int definitionRevisionRetentionCount = DEFAULT_DEFINITION_REVISION_RETENTION_COUNT;
        private int maxOutputBytes = DEFAULT_MAX_OUTPUT_BYTES;
        private int shardingMaxShards = DEFAULT_SHARDING_MAX_SHARDS;
        private int shardingMaxShardPayloadBytes = DEFAULT_SHARDING_MAX_SHARD_PAYLOAD_BYTES;
        private int shardingDispatchBatchSize = DEFAULT_SHARDING_DISPATCH_BATCH_SIZE;
        private int shardingReducePageSize = DEFAULT_SHARDING_REDUCE_PAGE_SIZE;
        private int workflowMaxNodes = DEFAULT_WORKFLOW_MAX_NODES;
        private Duration workflowRunRetention = DEFAULT_WORKFLOW_RUN_RETENTION;
        private int workflowRevisionRetentionCount = DEFAULT_WORKFLOW_REVISION_RETENTION_COUNT;
        private boolean failFastOnStartupRegister = DEFAULT_FAIL_FAST_ON_STARTUP_REGISTER;
        private boolean removeNodeOnGracefulShutdown = DEFAULT_REMOVE_NODE_ON_GRACEFUL_SHUTDOWN;
        private String runtimeMetadata;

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

        public Builder consoleEnabled(boolean consoleEnabled) {
            this.consoleEnabled = consoleEnabled;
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

        public Builder heartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
            return this;
        }

        public Builder leaseSweepInterval(Duration leaseSweepInterval) {
            this.leaseSweepInterval = leaseSweepInterval;
            return this;
        }

        public Builder leaseSweepBatchSize(int leaseSweepBatchSize) {
            this.leaseSweepBatchSize = leaseSweepBatchSize;
            return this;
        }

        public Builder timeoutGracePeriod(Duration timeoutGracePeriod) {
            this.timeoutGracePeriod = timeoutGracePeriod;
            return this;
        }

        public Builder workerOfflineThreshold(Duration workerOfflineThreshold) {
            this.workerOfflineThreshold = workerOfflineThreshold;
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

        public Builder fatalException(Class<? extends Throwable> exceptionType) {
            this.fatalExceptions.add(Objects.requireNonNull(exceptionType, "exceptionType 不能为空"));
            return this;
        }

        public Builder fatalExceptions(Collection<Class<? extends Throwable>> exceptionTypes) {
            Objects.requireNonNull(exceptionTypes, "exceptionTypes 不能为空");
            for (Class<? extends Throwable> type : exceptionTypes) {
                fatalException(type);
            }
            return this;
        }

        public Builder retentionEnabled(boolean retentionEnabled) {
            this.retentionEnabled = retentionEnabled;
            return this;
        }

        public Builder retentionInterval(Duration retentionInterval) {
            this.retentionInterval = retentionInterval;
            return this;
        }

        public Builder executionRetention(Duration executionRetention) {
            this.executionRetention = executionRetention;
            return this;
        }

        public Builder logRetention(Duration logRetention) {
            this.logRetention = logRetention;
            return this;
        }

        public Builder offlineNodeRetention(Duration offlineNodeRetention) {
            this.offlineNodeRetention = offlineNodeRetention;
            return this;
        }

        public Builder retentionBatchSize(int retentionBatchSize) {
            this.retentionBatchSize = retentionBatchSize;
            return this;
        }

        public Builder retentionBatchPause(Duration retentionBatchPause) {
            this.retentionBatchPause = retentionBatchPause;
            return this;
        }

        public Builder logBatchSize(int logBatchSize) {
            this.logBatchSize = logBatchSize;
            return this;
        }

        public Builder logFlushInterval(Duration logFlushInterval) {
            this.logFlushInterval = logFlushInterval;
            return this;
        }

        public Builder logMaxLinesPerExecution(int logMaxLinesPerExecution) {
            this.logMaxLinesPerExecution = logMaxLinesPerExecution;
            return this;
        }

        public Builder mirrorLogToSlf4j(boolean mirrorLogToSlf4j) {
            this.mirrorLogToSlf4j = mirrorLogToSlf4j;
            return this;
        }

        public Builder claimLongPollWait(Duration claimLongPollWait) {
            this.claimLongPollWait = claimLongPollWait;
            return this;
        }

        public Builder definitionRevisionRetentionCount(int definitionRevisionRetentionCount) {
            this.definitionRevisionRetentionCount = definitionRevisionRetentionCount;
            return this;
        }

        public Builder maxOutputBytes(int maxOutputBytes) {
            this.maxOutputBytes = maxOutputBytes;
            return this;
        }

        public Builder shardingMaxShards(int shardingMaxShards) {
            this.shardingMaxShards = shardingMaxShards;
            return this;
        }

        public Builder shardingMaxShardPayloadBytes(int shardingMaxShardPayloadBytes) {
            this.shardingMaxShardPayloadBytes = shardingMaxShardPayloadBytes;
            return this;
        }

        public Builder shardingDispatchBatchSize(int shardingDispatchBatchSize) {
            this.shardingDispatchBatchSize = shardingDispatchBatchSize;
            return this;
        }

        public Builder shardingReducePageSize(int shardingReducePageSize) {
            this.shardingReducePageSize = shardingReducePageSize;
            return this;
        }

        public Builder workflowMaxNodes(int workflowMaxNodes) {
            this.workflowMaxNodes = workflowMaxNodes;
            return this;
        }

        public Builder workflowRunRetention(Duration workflowRunRetention) {
            this.workflowRunRetention = workflowRunRetention;
            return this;
        }

        public Builder workflowRevisionRetentionCount(int workflowRevisionRetentionCount) {
            this.workflowRevisionRetentionCount = workflowRevisionRetentionCount;
            return this;
        }

        /**
         * 配置纯远程 Worker 启动期注册处理器失败时是否快速失败阻断启动（默认 {@code false}）。
         */
        public Builder failFastOnStartupRegister(boolean failFastOnStartupRegister) {
            this.failFastOnStartupRegister = failFastOnStartupRegister;
            return this;
        }

        /**
         * 配置优雅停机时是否直接物理移除 {@code WorkerNode} 记录（默认 {@code false}）。
         */
        public Builder removeNodeOnGracefulShutdown(boolean removeNodeOnGracefulShutdown) {
            this.removeNodeOnGracefulShutdown = removeNodeOnGracefulShutdown;
            return this;
        }

        /**
         * 配置节点运行环境只读观测元数据 JSON（为空时由引擎自动填充基础环境信息）。
         */
        public Builder runtimeMetadata(String runtimeMetadata) {
            this.runtimeMetadata = runtimeMetadata;
            return this;
        }

        public JobEngineConfig build() {
            int batch = claimBatchSize > 0 ? claimBatchSize : maxConcurrency;
            return new JobEngineConfig(nodeId, workerGroup, schedulerEnabled, workerEnabled, consoleEnabled,
                    schedulerScanInterval, schedulerBatchSize, maxConcurrency, batch,
                    leaseDuration, heartbeatInterval, leaseSweepInterval, leaseSweepBatchSize,
                    timeoutGracePeriod, workerOfflineThreshold, pollMinBackoff, pollMaxBackoff,
                    shutdownTimeout, virtualThreads, fatalExceptions, retentionEnabled,
                    retentionInterval, executionRetention, logRetention, offlineNodeRetention,
                    retentionBatchSize, retentionBatchPause, logBatchSize, logFlushInterval,
                    logMaxLinesPerExecution, mirrorLogToSlf4j, claimLongPollWait,
                    definitionRevisionRetentionCount, maxOutputBytes,
                    shardingMaxShards, shardingMaxShardPayloadBytes,
                    shardingDispatchBatchSize, shardingReducePageSize, workflowMaxNodes,
                    workflowRunRetention, workflowRevisionRetentionCount, failFastOnStartupRegister,
                    removeNodeOnGracefulShutdown, runtimeMetadata);
        }
    }
}
