package io.github.atengk.job.sample.quickstart;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.TenantScope;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 30 秒 H2 快启示例端到端集成测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "quickstart.heartbeat.cron=*/1 * * * * *"
)
class QuickstartApplicationIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private HeartbeatReportJob heartbeatReportJob;

    @Autowired
    private OrderTimeoutService orderTimeoutService;

    @Autowired
    private JobClient jobClient;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void runsCronJobTransactionalDelayedJobAndGeneratesVictoolsSchema() throws InterruptedException {
        // 1. 验证定时任务已自动建档并真实触发
        long cronDeadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (System.nanoTime() < cronDeadline && heartbeatReportJob.runCount() < 1) {
            Thread.sleep(50);
        }
        assertThat(heartbeatReportJob.runCount()).isGreaterThanOrEqualTo(1);

        // 2. 验证 victools Draft 2020-12 Schema 已生成
        JobDefinition def = jobClient.findDefinition(TenantScope.DEFAULT_ID, "quickstart-order-timeout")
                .orElseThrow();
        assertThat(def.paramsSchema())
                .contains("https://json-schema.org/draft/2020-12/schema")
                .contains("业务订单号");

        // 3. 验证同事务异常双回滚
        assertThatThrownBy(() -> orderTimeoutService.createOrderWithTimeout(
                "QS-RB-1", Duration.ofMillis(100), true))
                .isInstanceOf(IllegalStateException.class);
        assertThat(orderTimeoutService.queryOrderState("QS-RB-1")).isNull();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ateng_job_execution WHERE biz_key = 'QS-RB-1'", Integer.class)).isZero();

        // 4. 通过真实 HTTP 接口下单并等待延迟任务执行关单
        ResponseEntity<Map> created = restTemplate.postForEntity(
                "/demo/orders/QS-OK-1?delaySeconds=1", null, Map.class);
        assertThat(created.getStatusCode().is2xxSuccessful()).isTrue();
        String executionId = String.valueOf(created.getBody().get("executionId"));

        long execDeadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        boolean reachedSucceeded = false;
        while (System.nanoTime() < execDeadline) {
            JobExecution snap = jobClient.findExecution(executionId).orElseThrow();
            if (snap.status().isTerminal()) {
                assertThat(snap.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                reachedSucceeded = true;
                break;
            }
            Thread.sleep(50);
        }
        assertThat(reachedSucceeded).isTrue();
        assertThat(orderTimeoutService.queryOrderState("QS-OK-1")).isEqualTo("CLOSED");

        // 5. 验证查询订单状态与 Schema 接口返回一致
        ResponseEntity<Map> stateResp = restTemplate.getForEntity("/demo/orders/QS-OK-1", Map.class);
        assertThat(stateResp.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(stateResp.getBody()).containsEntry("state", "CLOSED");

        ResponseEntity<Map> schemaResp = restTemplate.getForEntity("/demo/orders/job-schema", Map.class);
        assertThat(schemaResp.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(String.valueOf(schemaResp.getBody().get("paramsSchema")))
                .contains("https://json-schema.org/draft/2020-12/schema");
    }
}
