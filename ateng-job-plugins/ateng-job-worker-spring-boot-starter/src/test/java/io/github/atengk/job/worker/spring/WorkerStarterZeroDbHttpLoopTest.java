package io.github.atengk.job.worker.spring;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.spring.annotation.AtengJob;
import io.github.atengk.job.transport.http.HttpJobClient;
import io.github.atengk.job.transport.http.protocol.AppendLogsPayload;
import io.github.atengk.job.transport.http.protocol.AppendLogsResponse;
import io.github.atengk.job.transport.http.protocol.ClaimBatchResponse;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionPayload;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionResponse;
import io.github.atengk.job.transport.http.protocol.NodeDeregisterPayload;
import io.github.atengk.job.transport.http.protocol.RegisterHandlersPayload;
import io.github.atengk.job.transport.http.protocol.RegisterHandlersResponse;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import io.github.atengk.job.transport.http.protocol.client.ClientExecutionProtocol;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerLogbackMdcAutoConfiguration;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 彻底零数据库依赖 Classpath 验证测试：在类路径完全不存在 {@code spring-jdbc}、
 * {@code ateng-job-storage-jdbc} 与任何 JDBC 驱动的前提下，验证纯 Spring Boot 微服务启动、
 * {@code @AtengJob} + victools DTO JSON Schema 自动上报、任务认领执行、日志上报、
 * {@link HttpJobClient} 远程调用与优雅停机主动注销全闭环。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class WorkerStarterZeroDbHttpLoopTest {

    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    record PureZeroDbParams(
            @NotBlank @JsonPropertyDescription("仓库编码") String warehouseCode,
            @Min(1) int batchSize
    ) {
    }

    static class PureZeroDbInventoryService {

        @AtengJob(
                name = "zero-db-inventory-sync",
                displayName = "零库库存同步",
                cron = "0 */5 * * * *",
                zoneId = "Asia/Shanghai"
        )
        public JobResult syncInventory(JobContext context, PureZeroDbParams params) {
            context.logInfo("syncing warehouse=" + params.warehouseCode() + " batch=" + params.batchSize());
            return JobResult.ok("synced:" + params.warehouseCode());
        }
    }

    @Configuration
    @ImportAutoConfiguration({
            JacksonAutoConfiguration.class,
            AtengJobWorkerLogbackMdcAutoConfiguration.class,
            AtengJobWorkerAutoConfiguration.class
    })
    static class PureZeroDbAppConfig {

        @Bean
        PureZeroDbInventoryService pureZeroDbInventoryService() {
            return new PureZeroDbInventoryService();
        }
    }

    @Test
    void runsFullWorkerAndClientLoopOnPureZeroJdbcClasspath() throws Exception {
        // 断言测试类路径本身也不含 spring-jdbc、ateng-job-storage-jdbc 或 Netty
        assertClassAbsent("org.springframework.jdbc.core.JdbcTemplate");
        assertClassAbsent("io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport");
        assertClassAbsent("io.netty.channel.Channel");

        AtomicReference<RegisterHandlersPayload> registeredRef = new AtomicReference<>();
        AtomicBoolean claimedOnce = new AtomicBoolean(false);
        CopyOnWriteArrayList<String> receivedLogs = new CopyOnWriteArrayList<>();
        AtomicReference<CompleteExecutionPayload> completedRef = new AtomicReference<>();
        CountDownLatch completedLatch = new CountDownLatch(1);
        CountDownLatch deregisterLatch = new CountDownLatch(1);
        AtomicReference<NodeDeregisterPayload> deregisteredRef = new AtomicReference<>();

        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            hub.createContext(WorkerProtocolPaths.HANDLERS_REGISTER, ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                registeredRef.set(JSON.fromJson(body, RegisterHandlersPayload.class));
                writeJson(ex, 200, new RegisterHandlersResponse(1, 0));
            });
            hub.createContext(WorkerProtocolPaths.CLAIM, ex -> {
                ex.getRequestBody().readAllBytes();
                if (claimedOnce.compareAndSet(false, true)) {
                    ClaimedExecution exec = new ClaimedExecution(
                            "exec-zero-1", "default", "def-1", "zero-db-inventory-sync", "inventory",
                            "zero-db-inventory-sync", 1, "zero-db-node-1", System.currentTimeMillis() + 60_000L,
                            "{\"warehouseCode\":\"WH-01\",\"batchSize\":50}", 0L, 0, 5_000L, 0,
                            null, System.currentTimeMillis(), System.currentTimeMillis(), TriggerSource.MANUAL);
                    writeJson(ex, 200, new ClaimBatchResponse(List.of(exec), System.currentTimeMillis()));
                } else {
                    writeJson(ex, 200, ClaimBatchResponse.empty(System.currentTimeMillis()));
                }
            });
            hub.createContext(WorkerProtocolPaths.LOGS, ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                AppendLogsPayload payload = JSON.fromJson(body, AppendLogsPayload.class);
                payload.entries().forEach(e -> receivedLogs.add(e.message()));
                writeJson(ex, 200, new AppendLogsResponse(payload.entries().size()));
            });
            hub.createContext(WorkerProtocolPaths.COMPLETE, ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                completedRef.set(JSON.fromJson(body, CompleteExecutionPayload.class));
                completedLatch.countDown();
                writeJson(ex, 200, new CompleteExecutionResponse(true, false, List.of(), System.currentTimeMillis()));
            });
            hub.createContext(WorkerProtocolPaths.NODE_HEARTBEAT, ex -> {
                ex.getRequestBody().readAllBytes();
                ex.sendResponseHeaders(204, -1);
                ex.close();
            });
            hub.createContext(WorkerProtocolPaths.NODE_DEREGISTER, ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                deregisteredRef.set(JSON.fromJson(body, NodeDeregisterPayload.class));
                deregisterLatch.countDown();
                ex.sendResponseHeaders(204, -1);
                ex.close();
            });
            hub.createContext(WorkerProtocolPaths.CLIENT_ENQUEUE, ex -> {
                ex.getRequestBody().readAllBytes();
                writeJson(ex, 200, new ClientExecutionProtocol.EnqueueResponse("exec-enqueued-1"));
            });
            hub.start();

            SpringApplication app = new SpringApplication(PureZeroDbAppConfig.class);
            app.setWebApplicationType(WebApplicationType.NONE);
            try (ConfigurableApplicationContext ctx = app.run(
                    "--ateng.job.node-id=zero-db-node-1",
                    "--ateng.job.worker-group=inventory",
                    "--ateng.job.remote.server-urls=http://127.0.0.1:" + hub.getAddress().getPort(),
                    "--ateng.job.remote.long-poll-wait=0s",
                    "--ateng.job.remote.gzip-logs-enabled=false",
                    "--ateng.job.worker.poll-min-backoff=30ms",
                    "--ateng.job.worker.poll-max-backoff=80ms",
                    "--ateng.job.log.batch-size=1",
                    "--ateng.job.log.flush-interval=30ms"
            )) {
                assertThat(registeredRef.get()).isNotNull();
                assertThat(registeredRef.get().handlers()).hasSize(1);
                assertThat(registeredRef.get().handlers().get(0).workerGroup()).isEqualTo("inventory");
                assertThat(registeredRef.get().handlers().get(0).paramsSchema())
                        .contains("2020-12")
                        .contains("warehouseCode")
                        .contains("仓库编码")
                        .contains("\"required\"");

                assertThat(completedLatch.await(8, TimeUnit.SECONDS)).isTrue();
                assertThat(completedRef.get().terminalStatus()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(completedRef.get().resultSummary()).isEqualTo("synced:WH-01");
                assertThat(receivedLogs).anySatisfy(msg -> assertThat(msg).contains("warehouse=WH-01 batch=50"));

                JobClient client = ctx.getBean(JobClient.class);
                assertThat(client).isInstanceOf(HttpJobClient.class);
                assertThat(client.enqueue(EnqueueRequest.immediate("zero-db-inventory-sync",
                        new PureZeroDbParams("WH-02", 10)))).isEqualTo("exec-enqueued-1");
            }

            assertThat(deregisterLatch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(deregisteredRef.get().nodeId()).isEqualTo("zero-db-node-1");
        } finally {
            hub.stop(0);
        }
    }

    private static void assertClassAbsent(String className) {
        boolean loaded;
        try {
            Class.forName(className, false, WorkerStarterZeroDbHttpLoopTest.class.getClassLoader());
            loaded = true;
        } catch (ClassNotFoundException expected) {
            loaded = false;
        }
        assertThat(loaded).as("零 DB Worker Starter 类路径严禁出现 %s", className).isFalse();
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
