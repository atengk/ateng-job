package io.github.atengk.job.sample.orchestration;

import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.handler.ShardingJobHandler;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.transport.http.HttpJobClient;
import io.github.atengk.job.transport.http.HttpWorkflowClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code sample-m3-orchestration} 零数据库三组微服务单元测试：
 * <ol>
 *   <li>验证 {@code etl} / {@code risk} / {@code settlement} 三个 Profile 均完全零 {@link DataSource} 启动，
 *       自动装配远程 {@link HttpJobClient} 与 {@link HttpWorkflowClient}，且严格按 Profile 隔离处理器；</li>
 *   <li>验证 {@code /demo/status}、{@code /demo/faults/sharding}、{@code /demo/faults/settlement} 与
 *       {@code /demo/counters/reset} 控制面接口响应准确；</li>
 *   <li>验证节点启动时向调度中心发出 {@code /internal/worker/handlers/register} 元数据上报。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-31
 */
class SampleM3OrchestrationWorkerTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void startsZeroDbEtlRiskAndSettlementWorkersWithProfileIsolationAndFaultControls() throws Exception {
        CopyOnWriteArrayList<String> recordedPaths = new CopyOnWriteArrayList<>();
        HttpServer stubHub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubHub.createContext("/internal/worker/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            recordedPaths.add(path);
            byte[] resp;
            if (path.endsWith("/handlers/register")) {
                resp = "{\"registeredCount\":2}".getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith("/claim")) {
                resp = "{\"executions\":[],\"serverTimeMs\":1735600000000}".getBytes(StandardCharsets.UTF_8);
            } else {
                resp = "{}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        stubHub.start();

        String hubUrl = "http://127.0.0.1:" + stubHub.getAddress().getPort();
        try {
            // 1. etl Profile：装配 ShardingJobHandler 与 EtlWorkerHandlers，零 DataSource
            try (ConfigurableApplicationContext etlCtx = runProfile("etl", "worker-etl-ut", hubUrl)) {
                assertThat(etlCtx.getBeansOfType(DataSource.class)).isEmpty();
                assertThat(etlCtx.getBean(JobClient.class)).isInstanceOf(HttpJobClient.class);
                assertThat(etlCtx.getBean(WorkflowClient.class)).isInstanceOf(HttpWorkflowClient.class);
                assertThat(etlCtx.getBeansOfType(ShardingJobHandler.class)).hasSize(1);
                assertThat(etlCtx.getBeansOfType(EtlWorkerHandlers.class)).hasSize(1);
                assertThat(etlCtx.getBeansOfType(RiskWorkerHandlers.class)).isEmpty();
                assertThat(etlCtx.getBeansOfType(SettlementWorkerHandlers.class)).isEmpty();

                int port = localPort(etlCtx);
                HttpResponse<String> status = get(port, "/demo/status");
                assertThat(status.statusCode()).isEqualTo(200);
                assertThat(status.body())
                        .contains("\"nodeId\":\"worker-etl-ut\"")
                        .contains("\"hasDataSource\":false")
                        .contains("\"workerGroup\":\"etl\"")
                        .contains("\"jobClientType\":\"HttpJobClient\"")
                        .contains("\"workflowClientType\":\"HttpWorkflowClient\"");

                HttpResponse<String> faultOn = post(port, "/demo/faults/sharding?failShards=2,5");
                assertThat(faultOn.statusCode()).isEqualTo(200);
                assertThat(faultOn.body()).contains("[2,5]");

                HttpResponse<String> faultOff = post(port, "/demo/faults/sharding?failShards=");
                assertThat(faultOff.statusCode()).isEqualTo(200);
                assertThat(faultOff.body()).contains("[]");
            }

            // 2. risk Profile：仅装配 RiskWorkerHandlers
            try (ConfigurableApplicationContext riskCtx = runProfile("risk", "worker-risk-ut", hubUrl)) {
                assertThat(riskCtx.getBeansOfType(DataSource.class)).isEmpty();
                assertThat(riskCtx.getBeansOfType(RiskWorkerHandlers.class)).hasSize(1);
                assertThat(riskCtx.getBeansOfType(EtlWorkerHandlers.class)).isEmpty();
                assertThat(riskCtx.getBeansOfType(SettlementWorkerHandlers.class)).isEmpty();
            }

            // 3. settlement Profile：仅装配 SettlementWorkerHandlers，并验证拨付故障开关
            try (ConfigurableApplicationContext settlementCtx = runProfile("settlement", "worker-settlement-ut", hubUrl)) {
                assertThat(settlementCtx.getBeansOfType(DataSource.class)).isEmpty();
                assertThat(settlementCtx.getBeansOfType(SettlementWorkerHandlers.class)).hasSize(1);
                assertThat(settlementCtx.getBeansOfType(EtlWorkerHandlers.class)).isEmpty();
                assertThat(settlementCtx.getBeansOfType(RiskWorkerHandlers.class)).isEmpty();

                int port = localPort(settlementCtx);
                HttpResponse<String> failOn = post(port, "/demo/faults/settlement?fail=true");
                assertThat(failOn.statusCode()).isEqualTo(200);
                assertThat(failOn.body()).contains("\"settlementPayoutFail\":true");

                HttpResponse<String> reset = post(port, "/demo/counters/reset");
                assertThat(reset.statusCode()).isEqualTo(200);
                assertThat(reset.body()).contains("\"reset\":true");
            }

            // 4. 验证未配置 node-id 时 /demo/status 与引擎自动派生 nodeId 一致（不再为空或陈旧默认值）
            try (ConfigurableApplicationContext autoEtlCtx = new SpringApplication(
                    SampleM3OrchestrationApplication.class).run(
                    "--server.port=0",
                    "--spring.profiles.active=etl",
                    "--ateng.job.worker-group=etl",
                    "--ateng.job.remote.server-urls=" + hubUrl,
                    "--ateng.job.remote.long-poll-wait=100ms",
                    "--ateng.job.remote.auth.mode=NONE",
                    "--ateng.job.worker.poll-min-backoff=100ms",
                    "--ateng.job.worker.poll-max-backoff=200ms"
            )) {
                String derivedNodeId = autoEtlCtx.getBean(JobEngineConfig.class).nodeId();
                assertThat(derivedNodeId).matches("etl@.+-[0-9a-f]{8}");
                HttpResponse<String> status = get(localPort(autoEtlCtx), "/demo/status");
                assertThat(status.statusCode()).isEqualTo(200);
                assertThat(status.body()).contains("\"nodeId\":\"" + derivedNodeId + "\"");
            }

            assertThat(recordedPaths).contains("/internal/worker/handlers/register");
        } finally {
            stubHub.stop(0);
        }
    }

    private static ConfigurableApplicationContext runProfile(String profile, String nodeId, String hubUrl) {
        return new SpringApplication(SampleM3OrchestrationApplication.class).run(
                "--server.port=0",
                "--spring.profiles.active=" + profile,
                "--ateng.job.node-id=" + nodeId,
                "--ateng.job.worker-group=" + profile,
                "--ateng.job.remote.server-urls=" + hubUrl,
                "--ateng.job.remote.long-poll-wait=100ms",
                "--ateng.job.remote.auth.mode=NONE",
                "--ateng.job.worker.poll-min-backoff=100ms",
                "--ateng.job.worker.poll-max-backoff=200ms"
        );
    }

    private static int localPort(ConfigurableApplicationContext ctx) {
        return Integer.parseInt(ctx.getBean(Environment.class).getRequiredProperty("local.server.port"));
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(int port, String path) throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
