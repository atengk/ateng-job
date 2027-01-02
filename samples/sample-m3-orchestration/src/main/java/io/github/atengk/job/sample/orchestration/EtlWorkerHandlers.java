package io.github.atengk.job.sample.orchestration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.ShardReduceContext;
import io.github.atengk.job.core.handler.ShardTaskContext;
import io.github.atengk.job.core.handler.ShardingJobHandler;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.ShardResultItem;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.sample.orchestration.OrchestrationPayloads.BatchExtractParams;
import io.github.atengk.job.sample.orchestration.OrchestrationPayloads.DailyReconcileParams;
import io.github.atengk.job.sample.orchestration.OrchestrationPayloads.ReconcileShardPayload;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * {@code etl} 数据抽取与分布式批处理微服务工作组处理器装配（零 DB 远程执行节点）。
 *
 * <p>主流程涵盖两类 M3 标志性处理器：</p>
 * <ol>
 *   <li>{@code daily-ledger-reconcile}：{@link ShardingJobHandler} 动态切片作业，演示多副本
 *       {@code worker-etl-1}/{@code worker-etl-2} 并发认领分片、模拟部分分片故障后的不可变续跑与游标分页流式 Reduce；</li>
 *   <li>{@code batch-extract}：跨微服务菱形工作流的起点任务，产出供 {@code RULE_TREE} 与 {@code CEL} 条件节点求值的结构化 {@code output_json}。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@Configuration
@Profile({"etl", "default"})
public class EtlWorkerHandlers {

    // ===== 1. 常量、依赖与构造 =====

    private static final Logger log = LoggerFactory.getLogger(EtlWorkerHandlers.class);
    private static final String[] REGIONS = {"CN-EAST", "CN-SOUTH", "EU-WEST", "US-EAST"};

    private final ObjectProvider<JobEngineConfig> engineConfigProvider;
    private final OrchestrationFaultRegistry faultRegistry;
    private final ObjectMapper objectMapper;

    public EtlWorkerHandlers(ObjectProvider<JobEngineConfig> engineConfigProvider,
                             OrchestrationFaultRegistry faultRegistry,
                             ObjectMapper objectMapper) {
        this.engineConfigProvider = engineConfigProvider;
        this.faultRegistry = faultRegistry;
        this.objectMapper = objectMapper;
    }

    private String resolveNodeId() {
        JobEngineConfig config = engineConfigProvider.getIfAvailable();
        return config != null ? config.nodeId() : "unknown";
    }

    // ===== 2. DynamicSharding 动态切片处理器 =====

    /**
     * 动态切片日终对账处理器（{@code MAP} → N × {@code SHARD} → 流式分页 {@code REDUCE}）。
     */
    @Bean
    public ShardingJobHandler<DailyReconcileParams, ReconcileShardPayload> dailyLedgerReconcileHandler() {
        return new ShardingJobHandler<>() {
            @Override
            public String name() {
                return "daily-ledger-reconcile";
            }

            @Override
            public String workerGroup() {
                return "etl";
            }

            @Override
            public String displayName() {
                return "日终多区域账务动态切片对账";
            }

            @Override
            public String description() {
                return "DynamicSharding 三阶段 Pull 批处理：按区域动态切分账务对账分片、双副本并发计算并流式汇总";
            }

            @Override
            public String defaultParams() {
                return "{\"batchId\":\"RECON-DEFAULT-001\",\"shardCount\":8,\"recordsPerShard\":100}";
            }

            @Override
            public Class<DailyReconcileParams> parameterType() {
                return DailyReconcileParams.class;
            }

            @Override
            public Class<ReconcileShardPayload> shardType() {
                return ReconcileShardPayload.class;
            }

            @Override
            public boolean reduceEnabled() {
                return true;
            }

            @Override
            public List<ReconcileShardPayload> map(JobContext context, DailyReconcileParams params) {
                String batchId = params != null && params.batchId() != null ? params.batchId() : "RECON-DEFAULT";
                int shardCount = params != null && params.shardCount() > 0 ? Math.min(params.shardCount(), 64) : 8;
                int baseRecords = params != null && params.recordsPerShard() > 0 ? params.recordsPerShard() : 100;

                String nodeId = resolveNodeId();
                faultRegistry.recordExecution("sharding:map");
                context.logInfo("[etl][" + nodeId + "] M3_SHARD_TRACE MAP 开始拆片 batchId=" + batchId
                        + ", shardCount=" + shardCount + ", recordsPerShard=" + baseRecords);
                log.info("M3_SHARD_TRACE MAP 拆片完成: nodeId={}, batchId={}, shardCount={}", nodeId, batchId, shardCount);

                List<ReconcileShardPayload> shards = new ArrayList<>(shardCount);
                for (int i = 0; i < shardCount; i++) {
                    String region = REGIONS[i % REGIONS.length];
                    int records = baseRecords + i * 10;
                    long amountCents = (long) records * 1000L;
                    shards.add(new ReconcileShardPayload(batchId, i, region, records, amountCents));
                }
                return shards;
            }

            @Override
            public JobResult process(ShardTaskContext<ReconcileShardPayload> context) throws Exception {
                String nodeId = resolveNodeId();
                ReconcileShardPayload shard = context.shard();
                int shardIdx = context.shardIndex();
                int runs = faultRegistry.recordExecution("sharding:shard:" + shardIdx);

                context.jobContext().logInfo("[etl][" + nodeId + "] M3_SHARD_TRACE 执行分片 batchId=" + shard.batchId()
                        + ", shardIndex=" + shardIdx + "/" + context.shardTotal()
                        + ", region=" + shard.region() + ", localRuns=" + runs);
                log.info("M3_SHARD_TRACE 分片处理: nodeId={}, batchId={}, shardIndex={}, region={}",
                        nodeId, shard.batchId(), shardIdx, shard.region());

                // 轻量延迟使双副本 worker-etl-1 / worker-etl-2 均能并发认领分片，体现真实集群负载均衡
                Thread.sleep(60L);

                if (faultRegistry.shouldFailShard(shardIdx)) {
                    context.jobContext().logError("[etl][" + nodeId + "] M3_SHARD_TRACE 模拟下游账务文件超时 batchId="
                            + shard.batchId() + ", shardIndex=" + shardIdx);
                    return JobResult.failed(
                            "SHARD_IO_TIMEOUT",
                            "模拟分片 #" + shardIdx + " (" + shard.region() + ") 账务对账文件拉取超时");
                }

                Map<String, Object> output = new LinkedHashMap<>();
                output.put("batchId", shard.batchId());
                output.put("shardIndex", shardIdx);
                output.put("region", shard.region());
                output.put("workerNode", nodeId);
                output.put("recordCount", shard.recordCount());
                output.put("amountCents", shard.amountCents());
                return JobResult.ok(
                        "shard#" + shardIdx + ":" + shard.region() + "@" + nodeId,
                        toJson(output));
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                String nodeId = resolveNodeId();
                faultRegistry.recordExecution("sharding:reduce");
                ReduceAccumulator acc = new ReduceAccumulator();

                context.forEachPage(items -> {
                    for (ShardResultItem item : items) {
                        Map<?, ?> data = context.parseOutput(item, Map.class);
                        acc.accumulate(data);
                    }
                });

                context.jobContext().logInfo("[etl][" + nodeId + "] M3_SHARD_TRACE REDUCE 汇总完成 batchId="
                        + acc.batchId
                        + ", shardCount=" + acc.shardCount
                        + ", totalRecords=" + acc.totalRecords
                        + ", totalAmountCents=" + acc.totalAmountCents
                        + ", workers=" + acc.workers);
                log.info("M3_SHARD_TRACE REDUCE 汇总完成: batchId={}, shardCount={}, totalAmountCents={}, workers={}",
                        acc.batchId, acc.shardCount, acc.totalAmountCents, acc.workers);

                return JobResult.ok(
                        "reduced:" + acc.shardCount + " shards, amountCents=" + acc.totalAmountCents,
                        toJson(acc.toOutputMap()));
            }
        };
    }

    // ===== 3. 跨微服务工作流起点处理器 =====

    /**
     * 跨微服务工作流起点任务：抽取批次数据并产出带嵌套明细列表的结构化 {@code output_json}。
     */
    @AtengJob(
            name = "batch-extract",
            workerGroup = "etl",
            displayName = "跨组清结算批次数据抽取",
            description = "WorkflowDag 起点任务：抽取清结算批次摘要与明细评分，供 RULE_TREE 与 CEL 条件节点求值",
            defaultParams = "{\"batchId\":\"WF-DEFAULT-001\",\"totalAmount\":250000,\"currency\":\"CNY\",\"vip\":true}"
    )
    public JobResult extractBatch(JobContext context, BatchExtractParams params) throws InterruptedException {
        String batchId = params != null && params.batchId() != null ? params.batchId() : "WF-DEFAULT-001";
        long totalAmount = params != null && params.totalAmount() > 0 ? params.totalAmount() : 250000L;
        String currency = params != null && params.currency() != null ? params.currency() : "CNY";
        boolean vip = params == null || params.vip();

        String nodeId = resolveNodeId();
        int runs = faultRegistry.recordExecution("task:batch-extract");
        context.logInfo("[etl][" + nodeId + "] M3_WF_TRACE 抽取清结算批次 batchId=" + batchId
                + ", totalAmount=" + totalAmount + ", currency=" + currency + ", vip=" + vip + ", runs=" + runs);
        log.info("M3_WF_TRACE 批次抽取完成: nodeId={}, batchId={}, totalAmount={}, runs={}",
                nodeId, batchId, totalAmount, runs);
        Thread.sleep(40L);

        int topScore = totalAmount >= 100000L ? 94 : 62;
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("batchId", batchId);
        output.put("totalAmount", totalAmount);
        output.put("currency", currency);
        output.put("vip", vip);
        output.put("extractedBy", nodeId);
        output.put("items", List.of(
                Map.of("region", "CN", "score", topScore),
                Map.of("region", "EU", "score", 85)));
        return JobResult.ok("extracted:" + batchId + "@" + nodeId, toJson(output));
    }

    // ===== 4. 辅助汇总与 JSON 序列化 =====

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化任务输出 JSON 失败", ex);
        }
    }

    private static final class ReduceAccumulator {
        private String batchId = "UNKNOWN";
        private int shardCount;
        private long totalRecords;
        private long totalAmountCents;
        private final Set<String> workers = new TreeSet<>();

        private void accumulate(Map<?, ?> data) {
            if (data == null) {
                return;
            }
            Object batch = data.get("batchId");
            if (batch != null) {
                this.batchId = String.valueOf(batch);
            }
            this.totalRecords += ((Number) data.get("recordCount")).longValue();
            this.totalAmountCents += ((Number) data.get("amountCents")).longValue();
            Object worker = data.get("workerNode");
            if (worker != null) {
                this.workers.add(String.valueOf(worker));
            }
            this.shardCount++;
        }

        private Map<String, Object> toOutputMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("batchId", batchId);
            out.put("shardCount", shardCount);
            out.put("totalRecords", totalRecords);
            out.put("totalAmountCents", totalAmountCents);
            out.put("workers", new ArrayList<>(workers));
            return out;
        }
    }
}
