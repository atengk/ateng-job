package io.github.atengk.job.sample.distributed;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.engine.JobEngineConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 分布式集群示例业务 API 控制器：演示零数据库微服务经由远程 {@code HttpJobClient}（{@link JobClient}）
 * 入队一次性/延迟任务、触发 {@code BROADCAST} 广播执行、查询执行状态，并作为中心内置 {@code HttpJob (ateng.http)}
 * 的标准 HTTP 回调接收目标（返回结构化 JSON 供 JSONPath 断言校验）。
 *
 * @author Ateng
 * @since 2026-12-30
 */
@RestController
@RequestMapping("/demo")
public class DistributedDemoController {

    private static final int MAX_RETAINED_CALLBACKS = 50;

    private final JobClient jobClient;
    private final ObjectProvider<DataSource> dataSourceProvider;
    private final ObjectProvider<JobEngineConfig> engineConfigProvider;
    private final String fallbackWorkerGroup;
    private final AtomicInteger callbackCounter = new AtomicInteger(0);
    private final ConcurrentLinkedDeque<Map<String, Object>> recentCallbacks = new ConcurrentLinkedDeque<>();

    public DistributedDemoController(JobClient jobClient,
                                     ObjectProvider<DataSource> dataSourceProvider,
                                     ObjectProvider<JobEngineConfig> engineConfigProvider,
                                     @Value("${ateng.job.worker-group:orders}") String fallbackWorkerGroup) {
        this.jobClient = jobClient;
        this.dataSourceProvider = dataSourceProvider;
        this.engineConfigProvider = engineConfigProvider;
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
     * 查看当前业务微服务节点信息，验证无任何 {@link DataSource} Bean（彻底零数据库依赖）。
     */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodeId", resolveNodeId());
        result.put("workerGroup", resolveWorkerGroup());
        result.put("hasDataSource", dataSourceProvider.getIfAvailable() != null);
        result.put("jobClientType", jobClient.getClass().getSimpleName());
        result.put("receivedCallbacks", callbackCounter.get());
        return result;
    }

    /**
     * 通过自动装配的远程 {@code HttpJobClient} 向 {@code orders} 组入队一次订单履约任务。
     */
    @PostMapping("/orders/enqueue")
    public Map<String, Object> enqueueOrder(
            @RequestParam(defaultValue = "ORD-2026-0001") String orderNo,
            @RequestParam(defaultValue = "3") int batchSize,
            @RequestParam(defaultValue = "api") String channel) {
        String executionId = jobClient.enqueue(EnqueueRequest.immediate(
                "order-fulfillment",
                new OrderFulfillmentParams(orderNo, batchSize, channel)));
        return Map.of(
                "executionId", executionId,
                "definitionKey", "order-fulfillment",
                "enqueuedByNode", resolveNodeId()
        );
    }

    /**
     * 通过远程 {@code HttpJobClient} 触发 {@code orders} 组全节点 {@code BROADCAST} 广播缓存刷新。
     */
    @PostMapping("/orders/broadcast")
    public Map<String, Object> triggerOrdersBroadcast() {
        JobExecution parent = jobClient.triggerDefinition(
                TriggerJobRequest.builder("orders-cache-broadcast").build());
        return Map.of(
                "parentExecutionId", parent.id(),
                "executionKind", parent.executionKind().name(),
                "status", parent.status().name()
        );
    }

    /**
     * 通过自动装配的远程 {@code HttpJobClient} 向 {@code billing} 组入队一次日终账单对账任务。
     */
    @PostMapping("/billing/enqueue")
    public Map<String, Object> enqueueBilling(
            @RequestParam(defaultValue = "2026-12-30") String accountDate,
            @RequestParam(defaultValue = "CNY") String currency) {
        String executionId = jobClient.enqueue(EnqueueRequest.immediate(
                "billing-reconcile",
                new BillingReconcileParams(accountDate, currency)));
        return Map.of(
                "executionId", executionId,
                "definitionKey", "billing-reconcile",
                "enqueuedByNode", resolveNodeId()
        );
    }

    /**
     * 通过远程 {@code HttpJobClient} 查询任意归属工作组的执行实例最新状态。
     */
    @GetMapping("/executions/{executionId}")
    public ResponseEntity<Map<String, Object>> getExecution(@PathVariable String executionId) {
        return jobClient.findExecution(executionId)
                .map(exec -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("id", exec.id());
                    body.put("definitionKey", exec.definitionKey());
                    body.put("workerGroup", exec.workerGroup());
                    body.put("executionKind", exec.executionKind().name());
                    body.put("status", exec.status().name());
                    body.put("attempt", exec.attempt());
                    body.put("leaseOwner", exec.leaseOwner());
                    body.put("resultSummary", exec.resultSummary());
                    return ResponseEntity.ok(body);
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 供中心内置无代码 {@code HttpJob (ateng.http)} 调用的标准业务回调接口，
     * 返回包含 {@code code=0} 与 {@code status="ok"} 的 JSON 供 JSONPath 断言校验。
     */
    @PostMapping("/callback")
    public Map<String, Object> receiveHttpJobCallback(
            @RequestBody(required = false) Map<String, Object> payload,
            @RequestHeader(value = "X-Demo-Source", required = false) String sourceHeader) {
        int count = callbackCounter.incrementAndGet();
        String activeNodeId = resolveNodeId();
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("seq", count);
        record.put("nodeId", activeNodeId);
        record.put("source", sourceHeader != null ? sourceHeader : "unknown");
        record.put("receivedAt", Instant.now().toString());
        record.put("payload", payload == null ? Map.of() : payload);

        recentCallbacks.addFirst(record);
        while (recentCallbacks.size() > MAX_RETAINED_CALLBACKS) {
            recentCallbacks.pollLast();
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("code", 0);
        response.put("status", "ok");
        response.put("nodeId", activeNodeId);
        response.put("receivedCount", count);
        return response;
    }

    /**
     * 查看近期收到的 {@code HttpJob} 定时回调记录，用于端到端自动化验收。
     */
    @GetMapping("/callbacks")
    public Map<String, Object> listCallbacks() {
        return Map.of(
                "nodeId", resolveNodeId(),
                "count", callbackCounter.get(),
                "items", new ArrayList<>(recentCallbacks)
        );
    }
}
