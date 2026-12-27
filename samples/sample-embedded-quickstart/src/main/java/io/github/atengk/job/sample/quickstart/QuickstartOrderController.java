package io.github.atengk.job.sample.quickstart;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.TenantScope;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 最小示例 HTTP 接口：下单并投递延迟关单任务、查询订单状态与定义 Schema。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@RestController
@RequestMapping("/demo/orders")
public class QuickstartOrderController {

    private final OrderTimeoutService orderTimeoutService;
    private final JobClient jobClient;

    public QuickstartOrderController(OrderTimeoutService orderTimeoutService, JobClient jobClient) {
        this.orderTimeoutService = orderTimeoutService;
        this.jobClient = jobClient;
    }

    @PostMapping("/{orderId}")
    public Map<String, Object> create(@PathVariable String orderId,
                                      @RequestParam(defaultValue = "2") long delaySeconds) {
        String executionId = orderTimeoutService.createOrderWithTimeout(
                orderId, Duration.ofSeconds(delaySeconds), false);
        return Map.of("orderId", orderId, "executionId", executionId, "delaySeconds", delaySeconds);
    }

    @GetMapping("/{orderId}")
    public Map<String, Object> state(@PathVariable String orderId) {
        String state = orderTimeoutService.queryOrderState(orderId);
        return Map.of("orderId", orderId, "state", state == null ? "NOT_FOUND" : state);
    }

    @GetMapping("/job-schema")
    public Map<String, Object> schema() {
        JobDefinition def = jobClient.findDefinition(TenantScope.DEFAULT_ID, "quickstart-order-timeout")
                .orElseThrow();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("definitionKey", def.definitionKey());
        body.put("paramsSchema", def.paramsSchema());
        return body;
    }
}
