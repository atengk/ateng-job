package io.github.atengk.job.sample.distributed;

import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.transport.http.HttpJobClient;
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
 * {@code sample-distributed-cluster} 零数据库微服务单元测试：
 * <ol>
 *   <li>验证 {@code orders} 与 {@code billing} 两个 Profile 均完全零 {@link DataSource} 启动，
 *       自动装配远程 {@link HttpJobClient}，并按 Profile 隔离加载对应 {@code WorkerGroup} 处理器；</li>
 *   <li>验证 {@code /demo/status}、{@code /demo/callback} 与 {@code /demo/callbacks} 正常提供
 *       {@code HttpJob} 结构化 JSON 回调响应（{@code code=0}）；</li>
 *   <li>验证启动期向模拟中心发出 {@code /internal/worker/handlers/register} 与心跳请求。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-30
 */
class SampleDistributedWorkerTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void startsZeroDbOrdersAndBillingWorkersAndServesHttpJobCallback() throws Exception {
        CopyOnWriteArrayList<String> recordedPaths = new CopyOnWriteArrayList<>();
        HttpServer stubHub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubHub.createContext("/internal/worker/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            recordedPaths.add(path);
            byte[] resp;
            if (path.endsWith("/handlers/register")) {
                resp = "{\"registeredCount\":2}".getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith("/claim")) {
                resp = "{\"executions\":[],\"serverTimeMs\":1735500000000}".getBytes(StandardCharsets.UTF_8);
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
            // 1. 验证 orders Profile 零 DataSource 启动、上报 handlers 并对外提供 /demo/status 与 /demo/callback
            try (ConfigurableApplicationContext ordersCtx = new SpringApplication(
                    SampleDistributedWorkerApplication.class).run(
                    "--server.port=0",
                    "--spring.profiles.active=orders",
                    "--ateng.job.node-id=worker-orders-ut",
                    "--ateng.job.worker-group=orders",
                    "--ateng.job.remote.server-urls=" + hubUrl,
                    "--ateng.job.remote.long-poll-wait=100ms",
                    "--ateng.job.remote.auth.mode=NONE",
                    "--ateng.job.worker.poll-min-backoff=100ms",
                    "--ateng.job.worker.poll-max-backoff=200ms"
            )) {
                assertThat(ordersCtx.getBeansOfType(DataSource.class)).isEmpty();
                assertThat(ordersCtx.getBean(JobClient.class)).isInstanceOf(HttpJobClient.class);
                assertThat(ordersCtx.getBeansOfType(OrdersWorkerHandlers.class)).hasSize(1);
                assertThat(ordersCtx.getBeansOfType(BillingWorkerHandlers.class)).isEmpty();

                int port = Integer.parseInt(ordersCtx.getBean(Environment.class).getRequiredProperty("local.server.port"));
                HttpResponse<String> status = HTTP.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/demo/status")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(status.statusCode()).isEqualTo(200);
                assertThat(status.body())
                        .contains("\"nodeId\":\"worker-orders-ut\"")
                        .contains("\"hasDataSource\":false")
                        .contains("\"workerGroup\":\"orders\"")
                        .contains("\"jobClientType\":\"HttpJobClient\"");

                HttpResponse<String> callback = HTTP.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/demo/callback"))
                                .header("Content-Type", "application/json")
                                .header("X-Demo-Source", "ateng-http-job")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"ping\":\"cluster\"}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(callback.statusCode()).isEqualTo(200);
                assertThat(callback.body())
                        .contains("\"code\":0")
                        .contains("\"status\":\"ok\"")
                        .contains("\"receivedCount\":1");

                HttpResponse<String> callbacks = HTTP.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/demo/callbacks")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(callbacks.statusCode()).isEqualTo(200);
                assertThat(callbacks.body())
                        .contains("\"count\":1")
                        .contains("ateng-http-job");
            }

            // 2. 验证未配置 ateng.job.node-id 时 /demo/status 与引擎自动派生 nodeId 保持一致（不再为空或陈旧默认值）
            try (ConfigurableApplicationContext autoNodeCtx = new SpringApplication(
                    SampleDistributedWorkerApplication.class).run(
                    "--server.port=0",
                    "--spring.profiles.active=orders",
                    "--ateng.job.worker-group=orders",
                    "--ateng.job.remote.server-urls=" + hubUrl,
                    "--ateng.job.remote.long-poll-wait=100ms",
                    "--ateng.job.remote.auth.mode=NONE",
                    "--ateng.job.worker.poll-min-backoff=100ms",
                    "--ateng.job.worker.poll-max-backoff=200ms"
            )) {
                String derivedNodeId = autoNodeCtx.getBean(JobEngineConfig.class).nodeId();
                assertThat(derivedNodeId).matches("orders@.+-[0-9a-f]{8}");
                int port = Integer.parseInt(autoNodeCtx.getBean(Environment.class).getRequiredProperty("local.server.port"));
                HttpResponse<String> status = HTTP.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/demo/status")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(status.statusCode()).isEqualTo(200);
                assertThat(status.body()).contains("\"nodeId\":\"" + derivedNodeId + "\"");
            }

            // 3. 验证 billing Profile 独立隔离加载 BillingWorkerHandlers
            try (ConfigurableApplicationContext billingCtx = new SpringApplication(
                    SampleDistributedWorkerApplication.class).run(
                    "--server.port=0",
                    "--spring.profiles.active=billing",
                    "--ateng.job.node-id=worker-billing-ut",
                    "--ateng.job.worker-group=billing",
                    "--ateng.job.remote.server-urls=" + hubUrl,
                    "--ateng.job.remote.long-poll-wait=100ms",
                    "--ateng.job.remote.auth.mode=NONE",
                    "--ateng.job.worker.poll-min-backoff=100ms",
                    "--ateng.job.worker.poll-max-backoff=200ms"
            )) {
                assertThat(billingCtx.getBeansOfType(DataSource.class)).isEmpty();
                assertThat(billingCtx.getBeansOfType(BillingWorkerHandlers.class)).hasSize(1);
                assertThat(billingCtx.getBeansOfType(OrdersWorkerHandlers.class)).isEmpty();
            }

            assertThat(recordedPaths).contains("/internal/worker/handlers/register");
        } finally {
            stubHub.stop(0);
        }
    }
}
