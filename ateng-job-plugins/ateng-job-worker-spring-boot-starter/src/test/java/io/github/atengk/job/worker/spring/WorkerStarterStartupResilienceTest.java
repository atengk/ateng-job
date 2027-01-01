package io.github.atengk.job.worker.spring;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.annotation.AtengJob;
import io.github.atengk.job.transport.http.HttpTransportException;
import io.github.atengk.job.transport.http.protocol.ClaimBatchResponse;
import io.github.atengk.job.transport.http.protocol.RegisterHandlersPayload;
import io.github.atengk.job.transport.http.protocol.RegisterHandlersResponse;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 零 DB 跨库 Worker Starter 端到端冷启动容错与中心恢复自动补报集成测试（#171 / ADR-0010）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
@ExtendWith(OutputCaptureExtension.class)
class WorkerStarterStartupResilienceTest {

    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    record ResilientSyncParams(@NotBlank @JsonPropertyDescription("业务批次号") String batchNo) {
    }

    static class ResilientJobBean {

        @AtengJob(
                name = "cold-start-resilient-sync",
                displayName = "冷启动容错同步任务",
                cron = "0 */10 * * * *",
                zoneId = "Asia/Shanghai"
        )
        public JobResult sync(JobContext context, ResilientSyncParams params) {
            return JobResult.ok(params.batchNo());
        }
    }

    @Configuration
    @ImportAutoConfiguration({
            JacksonAutoConfiguration.class,
            AtengJobWorkerAutoConfiguration.class
    })
    static class ResilientWorkerAppConfig {

        @Bean
        ResilientJobBean resilientJobBean() {
            return new ResilientJobBean();
        }
    }

    @Test
    void startsCleanlyWhenCenterUnreachableAndAutoRegistersOnceCenterComesOnline(CapturedOutput output) throws Exception {
        int port = reserveUnusedPort();
        SpringApplication app = new SpringApplication(ResilientWorkerAppConfig.class);
        app.setWebApplicationType(WebApplicationType.NONE);

        HttpServer hub = null;
        try (ConfigurableApplicationContext ctx = app.run(
                "--ateng.job.node-id=resilient-worker-1",
                "--ateng.job.worker-group=inventory",
                "--ateng.job.remote.server-urls=http://127.0.0.1:" + port,
                "--ateng.job.remote.connect-timeout=1s",
                "--ateng.job.remote.request-timeout=1s",
                "--ateng.job.remote.max-retries=0",
                "--ateng.job.remote.long-poll-wait=0s",
                "--ateng.job.worker.heartbeat-interval=120ms",
                "--ateng.job.worker.poll-min-backoff=80ms",
                "--ateng.job.worker.poll-max-backoff=150ms"
        )) {
            JobEngine engine = ctx.getBean(JobEngine.class);
            assertThat(engine.isRunning()).isTrue();
            assertThat(engine.pendingRemoteRegistrationGroups()).containsExactly("inventory");
            assertThat(output.getOut())
                    .contains("registrationStatus=DEFERRED_PENDING_RETRY(pendingGroups=[inventory])")
                    .contains("ConnectException")
                    .doesNotContain("网络失败: null");

            // 模拟外置调度中心滞后上线
            CountDownLatch registeredLatch = new CountDownLatch(1);
            AtomicReference<RegisterHandlersPayload> registeredRef = new AtomicReference<>();
            hub = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            hub.createContext(WorkerProtocolPaths.HANDLERS_REGISTER, ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                registeredRef.set(JSON.fromJson(body, RegisterHandlersPayload.class));
                registeredLatch.countDown();
                writeJson(ex, 200, new RegisterHandlersResponse(1, 0));
            });
            hub.createContext(WorkerProtocolPaths.NODE_HEARTBEAT, ex -> {
                ex.getRequestBody().readAllBytes();
                ex.sendResponseHeaders(204, -1);
                ex.close();
            });
            hub.createContext(WorkerProtocolPaths.CLAIM, ex -> {
                ex.getRequestBody().readAllBytes();
                writeJson(ex, 200, ClaimBatchResponse.empty(System.currentTimeMillis()));
            });
            hub.createContext(WorkerProtocolPaths.NODE_DEREGISTER, ex -> {
                ex.getRequestBody().readAllBytes();
                ex.sendResponseHeaders(204, -1);
                ex.close();
            });
            hub.start();

            assertThat(registeredLatch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(registeredRef.get()).isNotNull();
            assertThat(registeredRef.get().workerGroup()).isEqualTo("inventory");
            assertThat(registeredRef.get().handlers()).hasSize(1);
            assertThat(registeredRef.get().handlers().get(0).handlerName()).isEqualTo("cold-start-resilient-sync");
            assertThat(registeredRef.get().handlers().get(0).paramsSchema()).contains("业务批次号");

            long deadline = System.currentTimeMillis() + 3000L;
            while (!engine.pendingRemoteRegistrationGroups().isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(30L);
            }
            assertThat(engine.pendingRemoteRegistrationGroups()).isEmpty();
        } finally {
            if (hub != null) {
                hub.stop(0);
            }
        }
    }

    @Test
    void failsFastAtStartupWhenFailFastOnStartupRegisterIsEnabled() throws Exception {
        int port = reserveUnusedPort();
        SpringApplication app = new SpringApplication(ResilientWorkerAppConfig.class);
        app.setWebApplicationType(WebApplicationType.NONE);

        assertThatThrownBy(() -> app.run(
                "--ateng.job.node-id=resilient-worker-failfast",
                "--ateng.job.worker-group=inventory",
                "--ateng.job.remote.server-urls=http://127.0.0.1:" + port,
                "--ateng.job.remote.connect-timeout=1s",
                "--ateng.job.remote.request-timeout=1s",
                "--ateng.job.remote.max-retries=0",
                "--ateng.job.remote.fail-fast-on-startup-register=true"
        ))
                .satisfies(ex -> {
                    Throwable cur = ex;
                    HttpTransportException transportEx = null;
                    while (cur != null) {
                        if (cur instanceof HttpTransportException hte) {
                            transportEx = hte;
                            break;
                        }
                        cur = cur.getCause();
                    }
                    assertThat(transportEx)
                            .as("启动异常链应包含 HttpTransportException")
                            .isNotNull();
                    assertThat(transportEx.getMessage())
                            .contains("ConnectException")
                            .doesNotContain("网络失败: null");
                });
    }

    private static int reserveUnusedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void writeJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
