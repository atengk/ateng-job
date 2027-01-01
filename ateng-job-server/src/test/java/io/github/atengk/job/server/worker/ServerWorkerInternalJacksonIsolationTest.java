package io.github.atengk.job.server.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import io.github.atengk.job.server.AtengJobServerApplication;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证独立服务端若存在污染的全局 {@code ObjectMapper}（{@code Long/long -> ToStringSerializer} +
 * {@code SNAKE_CASE}）时，{@code /internal/worker/**} 协议端点（含异步 {@code DeferredResult} 响应）
 * 仍通过 {@code ScopedJsonWebMvcConfigurer} 严格输出标准驼峰与 JSON {@code number}（#165 / ADR-0002）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class ServerWorkerInternalJacksonIsolationTest {

    private static final ObjectMapper CLEAN_READER = new ObjectMapper().findAndRegisterModules();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Configuration
    static class PollutedServerObjectMapperConfig {
        @Bean
        @Primary
        ObjectMapper pollutedGlobalObjectMapper() {
            ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
            SimpleModule longToString = new SimpleModule("server-host-long-to-string");
            longToString.addSerializer(Long.class, ToStringSerializer.instance);
            longToString.addSerializer(Long.TYPE, ToStringSerializer.instance);
            mapper.registerModule(longToString);
            mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
            return mapper;
        }
    }

    @Test
    void isolatesWorkerInternalResponsesFromPollutedGlobalObjectMapper() throws Exception {
        String dbUrl = "jdbc:h2:mem:srv_wk_iso_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(
                AtengJobServerApplication.class, PollutedServerObjectMapperConfig.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.server.auth.mode=NONE",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=NONE"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port;

            // 1. /internal/worker/claim（DeferredResult<ClaimBatchResponse>，立即返回分支）：serverNowMs 必须为 JSON number 且驼峰键
            HttpResponse<String> claimResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + WorkerProtocolPaths.CLAIM))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("""
                                    {
                                      "nodeId": "worker-iso-1",
                                      "workerGroup": "default",
                                      "handlerNames": ["demo-handler"],
                                      "maxBatch": 4,
                                      "leaseDurationMs": 30000,
                                      "longPollWaitMs": 0
                                    }
                                    """))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(claimResp.statusCode()).isEqualTo(200);
            JsonNode claimJson = CLEAN_READER.readTree(claimResp.body());
            assertThat(claimJson.has("serverNowMs"))
                    .as("响应体应包含驼峰字段 serverNowMs，实际为: %s", claimResp.body())
                    .isTrue();
            assertThat(claimJson.get("serverNowMs").isIntegralNumber()).isTrue();
            assertThat(claimJson.has("server_now_ms")).isFalse();

            // 2. /internal/worker/claim（真异步挂起后由超时线程 setResult 触发 Servlet ASYNC 派发）
            HttpResponse<String> asyncClaimResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + WorkerProtocolPaths.CLAIM))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("""
                                    {
                                      "nodeId": "worker-iso-1",
                                      "workerGroup": "default",
                                      "handlerNames": ["demo-handler"],
                                      "maxBatch": 4,
                                      "leaseDurationMs": 30000,
                                      "longPollWaitMs": 120
                                    }
                                    """))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(asyncClaimResp.statusCode()).isEqualTo(200);
            JsonNode asyncClaimJson = CLEAN_READER.readTree(asyncClaimResp.body());
            assertThat(asyncClaimJson.has("serverNowMs"))
                    .as("真异步 DeferredResult 响应应包含驼峰字段 serverNowMs，实际为: %s", asyncClaimResp.body())
                    .isTrue();
            assertThat(asyncClaimJson.get("serverNowMs").isIntegralNumber()).isTrue();
            assertThat(asyncClaimJson.has("server_now_ms")).isFalse();

            // 3. /internal/worker/handlers/register：响应字段保持驼峰与数值
            HttpResponse<String> regResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + WorkerProtocolPaths.HANDLERS_REGISTER))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("""
                                    {
                                      "nodeId": "worker-iso-1",
                                      "workerGroup": "default",
                                      "handlers": []
                                    }
                                    """))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(regResp.statusCode()).isEqualTo(200);
            JsonNode regJson = CLEAN_READER.readTree(regResp.body());
            assertThat(regJson.has("registeredCount"))
                    .as("响应体应包含驼峰字段 registeredCount，实际为: %s", regResp.body())
                    .isTrue();
            assertThat(regJson.get("registeredCount").isIntegralNumber()).isTrue();
            assertThat(regJson.get("skippedCount").isIntegralNumber()).isTrue();
            assertThat(regJson.has("registered_count")).isFalse();
            assertThat(regJson.has("skipped_count")).isFalse();
        }
    }
}
