package io.github.atengk.job.worker.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.spring.annotation.AtengJob;
import io.github.atengk.job.transport.http.protocol.ClaimBatchResponse;
import io.github.atengk.job.transport.http.protocol.RegisterHandlersResponse;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import io.github.atengk.job.transport.http.protocol.client.ClientExecutionProtocol;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证远程 Worker 宿主开启全局 {@code Long/long -> ToStringSerializer} 与 {@code SNAKE_CASE} 时，
 * {@code /internal/worker/*} 与 {@code /internal/worker/client/*} 上报报文中的数值字段与
 * {@code triggerConfig} 均严格保持 JSON {@code number} 与驼峰字段名（#165 / ADR-0002）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class AtengJobWorkerJacksonIsolationTest {

    private static final ObjectMapper CLEAN_READER = new ObjectMapper().findAndRegisterModules();
    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    static class FixedRateRemoteJob {
        @AtengJob(name = "remote-fixed-rate", fixedRateMs = 5000L)
        public JobResult run(JobContext ctx) {
            return JobResult.ok();
        }
    }

    @Configuration
    @ImportAutoConfiguration({
            JacksonAutoConfiguration.class,
            AtengJobWorkerAutoConfiguration.class
    })
    static class PollutedWorkerHostApp {
        @Bean
        ObjectMapper objectMapper() {
            ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
            SimpleModule longToString = new SimpleModule("worker-host-long-to-string");
            longToString.addSerializer(Long.class, ToStringSerializer.instance);
            longToString.addSerializer(Long.TYPE, ToStringSerializer.instance);
            mapper.registerModule(longToString);
            mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
            return mapper;
        }

        @Bean
        FixedRateRemoteJob fixedRateRemoteJob() {
            return new FixedRateRemoteJob();
        }
    }

    @Test
    void isolatesWorkerHttpProtocolPayloadsFromHostGlobalLongToStringAndSnakeCase() throws Exception {
        AtomicReference<String> rawRegisterBody = new AtomicReference<>();
        AtomicReference<String> rawClaimBody = new AtomicReference<>();
        AtomicReference<String> rawEnqueueBody = new AtomicReference<>();
        CountDownLatch claimSeen = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext(WorkerProtocolPaths.HANDLERS_REGISTER, exchange -> {
                rawRegisterBody.set(readBody(exchange));
                writeJson(exchange, 200, JSON.toJson(new RegisterHandlersResponse(1, 0)));
            });
            server.createContext(WorkerProtocolPaths.CLAIM, exchange -> {
                rawClaimBody.compareAndSet(null, readBody(exchange));
                claimSeen.countDown();
                writeJson(exchange, 200, JSON.toJson(new ClaimBatchResponse(List.of(), System.currentTimeMillis())));
            });
            server.createContext(WorkerProtocolPaths.NODE_HEARTBEAT, exchange -> {
                readBody(exchange);
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            });
            server.createContext(WorkerProtocolPaths.NODE_DEREGISTER, exchange -> {
                readBody(exchange);
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            });
            server.createContext(WorkerProtocolPaths.CLIENT_ENQUEUE, exchange -> {
                rawEnqueueBody.set(readBody(exchange));
                writeJson(exchange, 200, JSON.toJson(new ClientExecutionProtocol.EnqueueResponse("exec-iso-1")));
            });
            server.start();

            String serverUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            SpringApplication app = new SpringApplication(PollutedWorkerHostApp.class);
            app.setWebApplicationType(WebApplicationType.NONE);
            try (ConfigurableApplicationContext ctx = app.run(
                    "--ateng.job.worker-group=iso-group",
                    "--ateng.job.remote.server-urls=" + serverUrl,
                    "--ateng.job.remote.long-poll-wait=0s",
                    "--ateng.job.worker.poll-min-backoff=30ms",
                    "--ateng.job.worker.poll-max-backoff=80ms"
            )) {
                assertThat(claimSeen.await(5, TimeUnit.SECONDS)).isTrue();

                JobClient jobClient = ctx.getBean(JobClient.class);
                String execId = jobClient.enqueue(EnqueueRequest.builder("remote-fixed-rate")
                        .delay(Duration.ofSeconds(15))
                        .build());
                assertThat(execId).isEqualTo("exec-iso-1");
            }

            // 1. /handlers/register 上报的 triggerConfig.intervalMs 必须为 JSON number 且驼峰键
            assertThat(rawRegisterBody.get()).isNotBlank();
            JsonNode regJson = CLEAN_READER.readTree(rawRegisterBody.get());
            JsonNode firstHandler = regJson.get("handlers").get(0);
            assertThat(firstHandler.get("handlerName").asText()).isEqualTo("remote-fixed-rate");
            assertThat(firstHandler.get("timeoutMs").isIntegralNumber()).isTrue();
            JsonNode triggerCfg = CLEAN_READER.readTree(firstHandler.get("triggerConfig").asText());
            assertThat(triggerCfg.get("intervalMs").isIntegralNumber()).isTrue();
            assertThat(triggerCfg.get("intervalMs").asLong()).isEqualTo(5000L);

            // 2. /claim 上报的 leaseDurationMs / longPollWaitMs 必须为 JSON number 且驼峰键
            assertThat(rawClaimBody.get()).isNotBlank();
            JsonNode claimJson = CLEAN_READER.readTree(rawClaimBody.get());
            assertThat(claimJson.get("leaseDurationMs").isIntegralNumber()).isTrue();
            assertThat(claimJson.get("longPollWaitMs").isIntegralNumber()).isTrue();

            // 3. /client/enqueue 上报的 delayMs 必须为 JSON number 且驼峰键
            assertThat(rawEnqueueBody.get()).isNotBlank();
            JsonNode enqueueJson = CLEAN_READER.readTree(rawEnqueueBody.get());
            assertThat(enqueueJson.get("delayMs").isIntegralNumber()).isTrue();
            assertThat(enqueueJson.get("delayMs").asLong()).isEqualTo(15000L);
        } finally {
            server.stop(0);
        }
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
