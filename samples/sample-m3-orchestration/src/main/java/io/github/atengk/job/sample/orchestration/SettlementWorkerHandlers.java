package io.github.atengk.job.sample.orchestration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.sample.orchestration.OrchestrationPayloads.FinalReportParams;
import io.github.atengk.job.sample.orchestration.OrchestrationPayloads.SettlementPayoutParams;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code settlement} 资金清结算与终态汇总微服务工作组处理器集合（零 DB 远程执行节点）。
 *
 * <p>覆盖多条分支路由通道与菱形汇聚终点：</p>
 * <ul>
 *   <li>{@code small-auto-settle}：小额直通分支（大额批次下由 {@code RULE_TREE} 剪枝为 {@code SKIPPED}）；</li>
 *   <li>{@code fast-settle}：低风险极速分支（高风险批次下由 {@code CEL} 剪枝为 {@code SKIPPED}）；</li>
 *   <li>{@code settlement-payout}：高风险合规核验后的资金拨付，支持动态故障注入以演练不可变断点续跑；</li>
 *   <li>{@code settlement-final-report}：菱形条件汇聚终点（{@code joinPolicy=ALL_ACTIVE_SUCCESS}）。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@Component
@Profile("settlement")
public class SettlementWorkerHandlers {

    private static final Logger log = LoggerFactory.getLogger(SettlementWorkerHandlers.class);

    private final ObjectProvider<JobEngineConfig> engineConfigProvider;
    private final OrchestrationFaultRegistry faultRegistry;
    private final ObjectMapper objectMapper;

    public SettlementWorkerHandlers(ObjectProvider<JobEngineConfig> engineConfigProvider,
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

    @AtengJob(
            name = "small-auto-settle",
            workerGroup = "settlement",
            displayName = "小额自动清结算通道",
            description = "RULE_TREE 条件未命中大额阈值时的默认小额直通分支",
            defaultParams = "{\"batchId\":\"WF-SMALL-001\",\"totalAmount\":5000,\"channel\":\"SMALL_AUTO\"}"
    )
    public JobResult smallAutoSettle(JobContext context, SettlementPayoutParams params) {
        String nodeId = resolveNodeId();
        String batchId = params != null && params.batchId() != null ? params.batchId() : "WF-SMALL-001";
        faultRegistry.recordExecution("task:small-auto-settle");
        String ref = "SML-" + batchId;
        context.logInfo("[settlement][" + nodeId + "] M3_WF_TRACE 小额直通结算完成 batchId=" + batchId + ", ref=" + ref);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("smallRef", ref);
        output.put("channel", "SMALL_AUTO");
        return JobResult.ok("small:" + ref, toJson(output));
    }

    @AtengJob(
            name = "fast-settle",
            workerGroup = "settlement",
            displayName = "低风险极速结算通道",
            description = "CEL 条件未命中高风险阈值时的默认极速结算分支",
            defaultParams = "{\"batchId\":\"WF-FAST-001\",\"totalAmount\":120000,\"channel\":\"FAST_TRACK\"}"
    )
    public JobResult fastSettle(JobContext context, SettlementPayoutParams params) {
        String nodeId = resolveNodeId();
        String batchId = params != null && params.batchId() != null ? params.batchId() : "WF-FAST-001";
        faultRegistry.recordExecution("task:fast-settle");
        String ref = "FST-" + batchId;
        context.logInfo("[settlement][" + nodeId + "] M3_WF_TRACE 极速结算完成 batchId=" + batchId + ", ref=" + ref);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("fastTrackRef", ref);
        output.put("channel", "FAST_TRACK");
        return JobResult.ok("fast:" + ref, toJson(output));
    }

    @AtengJob(
            name = "settlement-payout",
            workerGroup = "settlement",
            displayName = "合规复核后大额资金拨付",
            description = "高风险合规复核通过后的清结算拨付节点，支持故障注入演练 WorkflowRun 失败收敛与断点续跑",
            defaultParams = "{\"batchId\":\"WF-DEFAULT-001\",\"totalAmount\":250000,\"channel\":\"COMPLIANCE_PAYOUT\",\"riskScore\":82,\"complianceTicket\":\"CMP-WF-DEFAULT-001\"}"
    )
    public JobResult executePayout(JobContext context, SettlementPayoutParams params) throws InterruptedException {
        String batchId = params != null && params.batchId() != null ? params.batchId() : "WF-DEFAULT-001";
        long totalAmount = params != null ? params.totalAmount() : 250000L;
        String ticket = params != null && params.complianceTicket() != null ? params.complianceTicket() : "NONE";

        String nodeId = resolveNodeId();
        int runs = faultRegistry.recordExecution("task:settlement-payout");
        context.logInfo("[settlement][" + nodeId + "] M3_WF_TRACE 开始资金拨付 batchId=" + batchId
                + ", totalAmount=" + totalAmount + ", ticket=" + ticket + ", runs=" + runs);
        Thread.sleep(40L);

        if (faultRegistry.isSettlementPayoutFailEnabled()) {
            context.logError("[settlement][" + nodeId + "] M3_WF_TRACE 银行清算网关临时不可用 batchId=" + batchId
                    + ", ticket=" + ticket + ", runs=" + runs);
            log.warn("M3_WF_TRACE 模拟清算网关 503 失败: nodeId={}, batchId={}, runs={}", nodeId, batchId, runs);
            return JobResult.failed("SETTLEMENT_GATEWAY_503", "模拟清算网关临时维护（恢复后请执行工作流断点续跑）");
        }

        String payoutRef = "PAY-" + batchId;
        context.logInfo("[settlement][" + nodeId + "] M3_WF_TRACE 资金拨付成功 batchId=" + batchId
                + ", payoutRef=" + payoutRef + ", ticket=" + ticket);
        log.info("M3_WF_TRACE 资金拨付成功: nodeId={}, batchId={}, payoutRef={}, runs={}",
                nodeId, batchId, payoutRef, runs);

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("batchId", batchId);
        output.put("payoutRef", payoutRef);
        output.put("complianceTicket", ticket);
        output.put("channel", "COMPLIANCE_PAYOUT");
        return JobResult.ok("paid:" + payoutRef + "@" + nodeId, toJson(output));
    }

    @AtengJob(
            name = "settlement-final-report",
            workerGroup = "settlement",
            displayName = "菱形汇聚清结算终态报告",
            description = "WorkflowDag 菱形汇聚终点（joinPolicy=ALL_ACTIVE_SUCCESS）：汇总任意活跃分支结果生成清结算回单",
            defaultParams = "{\"batchId\":\"WF-DEFAULT-001\",\"totalAmount\":250000,\"payoutRef\":\"PAY-WF-DEFAULT-001\"}"
    )
    public JobResult publishFinalReport(JobContext context, FinalReportParams params) {
        String batchId = params != null && params.batchId() != null ? params.batchId() : "WF-DEFAULT-001";
        long totalAmount = params != null ? params.totalAmount() : 0L;
        String activeRef = firstNonBlank(
                params != null ? params.payoutRef() : null,
                params != null ? params.fastTrackRef() : null,
                params != null ? params.smallRef() : null,
                "UNKNOWN");

        String nodeId = resolveNodeId();
        int runs = faultRegistry.recordExecution("task:settlement-final-report");
        context.logInfo("[settlement][" + nodeId + "] M3_WF_TRACE 菱形汇聚清结算报告落盘 batchId=" + batchId
                + ", totalAmount=" + totalAmount + ", activeRef=" + activeRef + ", runs=" + runs);
        log.info("M3_WF_TRACE 清结算报告完成: nodeId={}, batchId={}, activeRef={}, runs={}",
                nodeId, batchId, activeRef, runs);

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("batchId", batchId);
        output.put("totalAmount", totalAmount);
        output.put("activeRef", activeRef);
        output.put("reportedBy", nodeId);
        return JobResult.ok("reported:" + batchId + ":" + activeRef, toJson(output));
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return "";
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化任务输出 JSON 失败", ex);
        }
    }
}
