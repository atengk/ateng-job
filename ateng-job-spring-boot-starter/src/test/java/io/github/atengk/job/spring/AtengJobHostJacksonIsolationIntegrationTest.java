package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证宿主全局开启 {@code Long/long -> ToStringSerializer} 与 {@code SNAKE_CASE} 命名策略时，
 * 嵌入式控制面 REST 响应、分页 {@code PageResult.total}、SSE 日志流、OpenAPI、
 * {@code TriggerConfig} 存储与 {@code @AtengJob} Java Time DTO 编解码均不受污染，
 * 且宿主自身业务控制器严格保持原全局策略（#165 / ADR-0002）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class AtengJobHostJacksonIsolationIntegrationTest {

    private static final ObjectMapper CLEAN_READER = new ObjectMapper().findAndRegisterModules();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    record HostSampleResponse(long orderId, String displayName) {
    }

    record TimeAwareJobParams(long batchNo, LocalDateTime scheduledAt) {
    }

    @SpringBootApplication
    static class PollutedJacksonHostApp {

        static final AtomicReference<TimeAwareJobParams> CAPTURED_PARAMS = new AtomicReference<>();

        /**
         * 模拟国内业务宿主标配：全局 Long/long 转 String + 蛇形命名策略。
         */
        @Bean
        ObjectMapper objectMapper() {
            ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
            SimpleModule longToString = new SimpleModule("host-long-to-string");
            longToString.addSerializer(Long.class, ToStringSerializer.instance);
            longToString.addSerializer(Long.TYPE, ToStringSerializer.instance);
            mapper.registerModule(longToString);
            mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
            return mapper;
        }

        @Bean
        HostSampleController hostSampleController() {
            return new HostSampleController();
        }

        @Bean
        IsolatedSampleJobs isolatedSampleJobs() {
            return new IsolatedSampleJobs();
        }
    }

    @RestController
    static class HostSampleController {
        @GetMapping("/host/sample")
        HostSampleResponse sample() {
            return new HostSampleResponse(1892345678901234567L, "host-biz");
        }
    }

    static class IsolatedSampleJobs {
        @AtengJob(
                name = "fixed-rate-iso",
                displayName = "固定频率隔离校验",
                fixedRateMs = 5000L
        )
        public JobResult run(JobContext ctx, TimeAwareJobParams params) {
            PollutedJacksonHostApp.CAPTURED_PARAMS.set(params);
            ctx.logInfo("isolated-log-line");
            return JobResult.ok("ok");
        }
    }

    @Test
    void isolatesAdminApiAndEngineJsonFromHostGlobalLongToStringAndSnakeCase() throws Exception {
        String dbUrl = "jdbc:h2:mem:jackson_iso_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        PollutedJacksonHostApp.CAPTURED_PARAMS.set(null);

        try (ConfigurableApplicationContext ctx = new SpringApplication(PollutedJacksonHostApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker.poll-min-backoff=20ms",
                "--ateng.job.worker.poll-max-backoff=60ms",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.log.flush-interval=50ms"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port;

            // 1. 宿主自身业务控制器仍保持宿主全局 Long -> String 与 SNAKE_CASE（零副作用）
            HttpResponse<String> hostResp = get(base + "/host/sample");
            assertThat(hostResp.statusCode()).isEqualTo(200);
            JsonNode hostJson = CLEAN_READER.readTree(hostResp.body());
            assertThat(hostJson.get("order_id").isTextual()).isTrue();
            assertThat(hostJson.get("order_id").asText()).isEqualTo("1892345678901234567");
            assertThat(hostJson.get("display_name").asText()).isEqualTo("host-biz");

            // 2. 控制面 /definitions：PageResult.total、version 与 triggerConfig.intervalMs 均须为 JSON number 且驼峰键
            HttpResponse<String> defsResp = get(base + "/ateng-job/api/v1/definitions");
            assertThat(defsResp.statusCode()).isEqualTo(200);
            JsonNode defsJson = CLEAN_READER.readTree(defsResp.body());
            assertThat(defsJson.get("total").isIntegralNumber()).isTrue();
            assertThat(defsJson.get("total").asLong()).isGreaterThanOrEqualTo(1L);
            JsonNode firstDef = defsJson.get("items").get(0);
            assertThat(firstDef.get("definitionKey").asText()).isEqualTo("fixed-rate-iso");
            assertThat(firstDef.get("version").isIntegralNumber()).isTrue();
            JsonNode triggerCfg = CLEAN_READER.readTree(firstDef.get("triggerConfig").asText());
            assertThat(triggerCfg.get("intervalMs").isIntegralNumber()).isTrue();
            assertThat(triggerCfg.get("intervalMs").asLong()).isEqualTo(5000L);

            // 3. 控制面 @RequestBody 驼峰入参不受宿主全局 SNAKE_CASE 影响
            HttpResponse<String> createResp = postJson(
                    base + "/ateng-job/api/v1/definitions",
                    """
                    {
                      "definitionKey": "api-created-iso",
                      "handlerName": "fixed-rate-iso",
                      "displayName": "API创建校验",
                      "triggerType": "FIXED_DELAY",
                      "triggerConfig": "{\\"delayMs\\":3000}",
                      "enabled": false
                    }
                    """
            );
            assertThat(createResp.statusCode()).isEqualTo(201);
            JsonNode createdDef = CLEAN_READER.readTree(createResp.body());
            assertThat(createdDef.get("definitionKey").asText()).isEqualTo("api-created-iso");
            assertThat(createdDef.get("version").isIntegralNumber()).isTrue();

            // 4. 业务 DTO 含 LocalDateTime + long 经 JobClient.enqueue 往返正常
            LocalDateTime expectedTime = LocalDateTime.of(2027, 1, 1, 14, 30, 0);
            JobClient client = ctx.getBean(JobClient.class);
            String execId = client.enqueue(EnqueueRequest.builder("fixed-rate-iso")
                    .params(new TimeAwareJobParams(42L, expectedTime))
                    .build());
            JobExecution terminal = awaitTerminal(client, execId);
            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(PollutedJacksonHostApp.CAPTURED_PARAMS.get())
                    .isEqualTo(new TimeAwareJobParams(42L, expectedTime));

            // 5. 控制面 /executions、/overview/metrics 与 /logs 所有 long/Long 时间戳、计数与序号均为 JSON number
            HttpResponse<String> execsResp = get(base + "/ateng-job/api/v1/executions");
            assertThat(execsResp.statusCode()).isEqualTo(200);
            JsonNode execsJson = CLEAN_READER.readTree(execsResp.body());
            assertThat(execsJson.get("total").isIntegralNumber()).isTrue();
            JsonNode execNode = execsJson.get("items").get(0);
            assertThat(execNode.get("scheduledAt").isIntegralNumber()).isTrue();
            assertThat(execNode.get("startedAt").isIntegralNumber()).isTrue();
            assertThat(execNode.get("finishedAt").isIntegralNumber()).isTrue();
            assertThat(execNode.get("createdAt").isIntegralNumber()).isTrue();
            assertThat(execNode.get("updatedAt").isIntegralNumber()).isTrue();

            HttpResponse<String> metricsResp = get(base + "/ateng-job/api/v1/overview/metrics");
            assertThat(metricsResp.statusCode()).isEqualTo(200);
            JsonNode metricsJson = CLEAN_READER.readTree(metricsResp.body());
            assertThat(metricsJson.get("fromMs").isIntegralNumber()).isTrue();
            assertThat(metricsJson.get("toMs").isIntegralNumber()).isTrue();
            assertThat(metricsJson.get("totalDefinitions").isIntegralNumber()).isTrue();
            assertThat(metricsJson.get("succeededInWindow").isIntegralNumber()).isTrue();

            HttpResponse<String> logsResp = get(base + "/ateng-job/api/v1/executions/" + execId + "/logs");
            assertThat(logsResp.statusCode()).isEqualTo(200);
            JsonNode logsJson = CLEAN_READER.readTree(logsResp.body());
            assertThat(logsJson.get("items").size()).isGreaterThanOrEqualTo(1);
            JsonNode logItem = logsJson.get("items").get(0);
            assertThat(logItem.get("seq").isIntegralNumber()).isTrue();
            assertThat(logItem.get("ts").isIntegralNumber()).isTrue();

            // 5b. SSE 实时日志流（/logs/stream）：event: log 的 seq/ts 与 event: end 的 lastSeq 均为 JSON number
            HttpResponse<String> sseResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/ateng-job/api/v1/executions/" + execId + "/logs/stream"))
                            .header("Accept", "text/event-stream")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(sseResp.statusCode()).isEqualTo(200);
            String sseBody = sseResp.body();
            assertThat(sseBody).contains("event: log").contains("event: end");
            String currentEvent = null;
            boolean verifiedLogFrame = false;
            boolean verifiedEndFrame = false;
            for (String line : sseBody.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("event:")) {
                    currentEvent = trimmed.substring("event:".length()).trim();
                } else if (trimmed.startsWith("data:")) {
                    JsonNode frameJson = CLEAN_READER.readTree(trimmed.substring("data:".length()).trim());
                    if ("log".equals(currentEvent)) {
                        assertThat(frameJson.get("seq").isIntegralNumber()).isTrue();
                        assertThat(frameJson.get("ts").isIntegralNumber()).isTrue();
                        verifiedLogFrame = true;
                    } else if ("end".equals(currentEvent)) {
                        assertThat(frameJson.get("lastSeq").isIntegralNumber()).isTrue();
                        verifiedEndFrame = true;
                    }
                }
            }
            assertThat(verifiedLogFrame).isTrue();
            assertThat(verifiedEndFrame).isTrue();

            // 6. OpenAPI 端点仍输出原生 JSON 对象（不被二次字符串引号包裹），异常响应保持驼峰与数值状态码
            HttpResponse<String> openApiResp = get(base + "/ateng-job/api/v1/openapi.json");
            assertThat(openApiResp.statusCode()).isEqualTo(200);
            JsonNode openApiJson = CLEAN_READER.readTree(openApiResp.body());
            assertThat(openApiJson.isObject()).isTrue();
            assertThat(openApiJson.get("openapi").asText()).isEqualTo("3.1.0");

            HttpResponse<String> notFoundResp = get(base + "/ateng-job/api/v1/definitions/does-not-exist");
            assertThat(notFoundResp.statusCode()).isEqualTo(404);
            assertThat(notFoundResp.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
            JsonNode problemJson = CLEAN_READER.readTree(notFoundResp.body());
            assertThat(problemJson.get("status").isIntegralNumber()).isTrue();
            assertThat(problemJson.get("code").asText()).isEqualTo("NOT_FOUND");
        }
    }

    private static HttpResponse<String> get(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> postJson(String url, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static JobExecution awaitTerminal(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution snap = client.findExecution(executionId).orElseThrow();
            if (snap.status().isTerminal()) {
                return snap;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待执行进入终态超时: " + executionId);
    }
}
