package io.github.atengk.job.sample.orchestration;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.sample.orchestration.OrchestrationPayloads.DailyReconcileParams;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M3 综合编排示例业务节点状态、远程触发与故障注入控制接口。
 *
 * <p>用于核验零数据库依赖（{@code hasDataSource=false}）与远程 {@code HttpJobClient}/{@code HttpWorkflowClient}
 * 自动装配状态，并在端到端演练中精确注入/清除动态切片分片故障与工作流拨付故障、观测各节点执行计数。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@RestController
@RequestMapping("/demo")
public class OrchestrationDemoController {

    private final JobClient jobClient;
    private final WorkflowClient workflowClient;
    private final ObjectProvider<DataSource> dataSourceProvider;
    private final ObjectProvider<JobEngineConfig> engineConfigProvider;
    private final OrchestrationFaultRegistry faultRegistry;
    private final String fallbackWorkerGroup;

    public OrchestrationDemoController(JobClient jobClient,
                                       WorkflowClient workflowClient,
                                       ObjectProvider<DataSource> dataSourceProvider,
                                       ObjectProvider<JobEngineConfig> engineConfigProvider,
                                       OrchestrationFaultRegistry faultRegistry,
                                       @Value("${ateng.job.worker-group:etl}") String fallbackWorkerGroup) {
        this.jobClient = jobClient;
        this.workflowClient = workflowClient;
        this.dataSourceProvider = dataSourceProvider;
        this.engineConfigProvider = engineConfigProvider;
        this.faultRegistry = faultRegistry;
        this.fallbackWorkerGroup = fallbackWorkerGroup;
    }

    private String resolveNodeId() {
        JobEngineConfig config = engineConfigProvider.getIfAvailable();
        return config != null ? config.nodeId() : "";
    }

    private String resolveWorkerGroup() {
        JobEngineConfig config = engineConfigProvider.getIfAvailable();
        return config != null ? config.workerGroup() : fallbackWorkerGroup;
    }

    /**
     * 查看当前零 DB 微服务执行节点状态、故障开关与任务执行计数快照。
     */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodeId", resolveNodeId());
        result.put("workerGroup", resolveWorkerGroup());
        result.put("hasDataSource", dataSourceProvider.getIfAvailable() != null);
        result.put("jobClientType", jobClient.getClass().getSimpleName());
        result.put("workflowClientType", workflowClient.getClass().getSimpleName());
        result.put("failingShards", faultRegistry.failingShardIndices());
        result.put("settlementPayoutFail", faultRegistry.isSettlementPayoutFailEnabled());
        result.put("counters", faultRegistry.snapshotCounters());
        return result;
    }

    /**
     * 配置或清空动态切片模拟失败分片序号（逗号分隔，如 {@code 2,5}；留空表示恢复全部正常）。
     */
    @PostMapping("/faults/sharding")
    public Map<String, Object> configureShardingFaults(
            @RequestParam(defaultValue = "") String failShards) {
        List<Integer> indices = new ArrayList<>();
        if (failShards != null && !failShards.isBlank()) {
            for (String token : failShards.split(",")) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    indices.add(Integer.parseInt(trimmed));
                }
            }
        }
        faultRegistry.setFailingShardIndices(indices);
        return Map.of(
                "nodeId", resolveNodeId(),
                "failingShards", faultRegistry.failingShardIndices()
        );
    }

    /**
     * 开启或关闭清结算拨付节点模拟故障（用于演练工作流失败收敛与不可变断点续跑）。
     */
    @PostMapping("/faults/settlement")
    public Map<String, Object> configureSettlementFault(@RequestParam boolean fail) {
        faultRegistry.setSettlementPayoutFail(fail);
        return Map.of(
                "nodeId", resolveNodeId(),
                "settlementPayoutFail", faultRegistry.isSettlementPayoutFailEnabled()
        );
    }

    /**
     * 重置本节点执行计数器，便于反复执行端到端演练。
     */
    @PostMapping("/counters/reset")
    public Map<String, Object> resetCounters() {
        faultRegistry.resetCounters();
        return Map.of("nodeId", resolveNodeId(), "reset", true);
    }

    /**
     * 通过零 DB 远程 {@code HttpJobClient} 触发一次 {@code daily-ledger-reconcile} 动态切片对账作业。
     */
    @PostMapping("/sharding/trigger")
    public Map<String, Object> triggerSharding(
            @RequestParam(defaultValue = "RECON-DEMO-001") String batchId,
            @RequestParam(defaultValue = "8") int shardCount,
            @RequestParam(defaultValue = "100") int recordsPerShard) {
        JobExecution parent = jobClient.triggerDefinition(
                TriggerJobRequest.builder("daily-ledger-reconcile")
                        .params(new DailyReconcileParams(batchId, shardCount, recordsPerShard))
                        .build());
        return Map.of(
                "parentExecutionId", parent.id(),
                "definitionKey", parent.definitionKey(),
                "executionKind", parent.executionKind().name(),
                "status", parent.status().name(),
                "triggeredByNode", resolveNodeId()
        );
    }
}
