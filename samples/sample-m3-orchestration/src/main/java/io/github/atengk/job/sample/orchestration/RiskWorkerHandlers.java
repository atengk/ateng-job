package io.github.atengk.job.sample.orchestration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.sample.orchestration.OrchestrationPayloads.ComplianceReviewParams;
import io.github.atengk.job.sample.orchestration.OrchestrationPayloads.RiskScoreParams;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code risk} 实时风控与合规审核微服务工作组处理器集合（零 DB 远程执行节点）。
 *
 * <p>承接跨微服务菱形工作流的中游评估与高风险合规复核节点：</p>
 * <ul>
 *   <li>{@code risk-score-eval}：消费 {@code etl} 组抽取结果计算风控分，供下游 {@code CEL} 条件节点路由；</li>
 *   <li>{@code risk-compliance-review}：命中 {@code CEL} 高风险分支后执行深度合规审核并签发合规票据。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@Component
@Profile("risk")
public class RiskWorkerHandlers {

    private static final Logger log = LoggerFactory.getLogger(RiskWorkerHandlers.class);

    private final ObjectProvider<JobEngineConfig> engineConfigProvider;
    private final OrchestrationFaultRegistry faultRegistry;
    private final ObjectMapper objectMapper;

    public RiskWorkerHandlers(ObjectProvider<JobEngineConfig> engineConfigProvider,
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
            name = "risk-score-eval",
            workerGroup = "risk",
            displayName = "跨组风控实时评分",
            description = "基于上游 etl 批次金额与 VIP 属性计算风控分，输出结构化 JSON 供 CEL 条件分支路由",
            defaultParams = "{\"batchId\":\"WF-DEFAULT-001\",\"totalAmount\":250000,\"vip\":true}"
    )
    public JobResult evaluateRisk(JobContext context, RiskScoreParams params) throws InterruptedException {
        String batchId = params != null && params.batchId() != null ? params.batchId() : "WF-DEFAULT-001";
        long totalAmount = params != null ? params.totalAmount() : 250000L;
        boolean vip = params == null || params.vip();

        String nodeId = resolveNodeId();
        int runs = faultRegistry.recordExecution("task:risk-score-eval");
        int riskScore = totalAmount >= 200000L ? 82 : (totalAmount >= 100000L ? 55 : 22);
        String level = riskScore >= 70 ? "HIGH" : "LOW";

        context.logInfo("[risk][" + nodeId + "] M3_WF_TRACE 风控评分完成 batchId=" + batchId
                + ", totalAmount=" + totalAmount + ", vip=" + vip
                + ", riskScore=" + riskScore + ", level=" + level + ", runs=" + runs);
        log.info("M3_WF_TRACE 风控评分完成: nodeId={}, batchId={}, riskScore={}, level={}, runs={}",
                nodeId, batchId, riskScore, level, runs);
        Thread.sleep(40L);

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("batchId", batchId);
        output.put("riskScore", riskScore);
        output.put("level", level);
        output.put("flags", List.of("CROSS_GROUP", "M3_DEMO"));
        return JobResult.ok("riskScore=" + riskScore + "(" + level + ")@" + nodeId, toJson(output));
    }

    @AtengJob(
            name = "risk-compliance-review",
            workerGroup = "risk",
            displayName = "高风险深度合规复核",
            description = "CEL 沙箱表达式命中高风险路径后执行深度合规核验并签发合规票据",
            defaultParams = "{\"batchId\":\"WF-DEFAULT-001\",\"riskScore\":82,\"level\":\"HIGH\"}"
    )
    public JobResult reviewCompliance(JobContext context, ComplianceReviewParams params) throws InterruptedException {
        String batchId = params != null && params.batchId() != null ? params.batchId() : "WF-DEFAULT-001";
        int riskScore = params != null ? params.riskScore() : 82;
        String level = params != null && params.level() != null ? params.level() : "HIGH";

        String nodeId = resolveNodeId();
        int runs = faultRegistry.recordExecution("task:risk-compliance-review");
        String ticket = "CMP-" + batchId;
        context.logInfo("[risk][" + nodeId + "] M3_WF_TRACE 深度合规复核通过 batchId=" + batchId
                + ", riskScore=" + riskScore + ", level=" + level + ", ticket=" + ticket + ", runs=" + runs);
        log.info("M3_WF_TRACE 合规复核签发: nodeId={}, batchId={}, ticket={}, runs={}", nodeId, batchId, ticket, runs);
        Thread.sleep(40L);

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("batchId", batchId);
        output.put("complianceTicket", ticket);
        output.put("approved", true);
        return JobResult.ok("approved:" + ticket + "@" + nodeId, toJson(output));
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化任务输出 JSON 失败", ex);
        }
    }
}
