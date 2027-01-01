package io.github.atengk.job.server;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.http.HttpSecretProtector;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.engine.JobEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 2 {@code ateng-job-server} 集成测试：覆盖 {@code NONE}/{@code STATIC_TOKEN}/{@code TRUSTED_HEADER}
 * 三态无表鉴权、安全启动警告、健康/就绪探针、Prometheus 指标、根路径重定向与优雅停机在途任务排空。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@ExtendWith(OutputCaptureExtension.class)
class AtengJobServerIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Test
    void noneModeLogsProminentSecurityWarningAndExposesProbesAndRedirect(CapturedOutput output) throws Exception {
        String dbUrl = "jdbc:h2:mem:server_none_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.server.auth.mode=NONE"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            assertThat(output.getAll()).contains("[SECURITY WARNING]").contains("NONE 免鉴权模式");

            HttpResponse<String> rootResp = sendGet(port, "/");
            assertThat(rootResp.statusCode()).isEqualTo(302);
            assertThat(rootResp.headers().firstValue("Location")).contains("/ateng-job/");

            HttpResponse<String> liveness = sendGet(port, "/actuator/health/liveness");
            assertThat(liveness.statusCode()).isEqualTo(200);
            assertThat(liveness.body()).contains("\"status\":\"UP\"");

            HttpResponse<String> readiness = sendGet(port, "/actuator/health/readiness");
            assertThat(readiness.statusCode()).isEqualTo(200);
            assertThat(readiness.body()).contains("\"status\":\"UP\"");
            // 默认独立服务端未开启 worker 角色，探针与集群节点槽位均应报 0，不虚增 Worker 总容量
            assertThat(ctx.getBean(AtengJobEngineHealthIndicator.class).health().getDetails().get("maxConcurrency"))
                    .isEqualTo(0);

            HttpResponse<String> nodesResp = sendGet(port, "/ateng-job/api/v1/nodes");
            assertThat(nodesResp.statusCode()).isEqualTo(200);
            assertThat(nodesResp.body()).contains("\"maxConcurrency\":0");

            HttpResponse<String> metricsResp = sendGet(port, "/ateng-job/api/v1/overview/metrics");
            assertThat(metricsResp.statusCode()).isEqualTo(200);
            assertThat(metricsResp.body()).contains("\"totalNodeCapacity\":0");

            HttpResponse<String> bootstrap = sendGet(port, "/ateng-job/api/v1/bootstrap");
            assertThat(bootstrap.statusCode()).isEqualTo(200);
            assertThat(bootstrap.body()).contains("\"authMode\":\"server-none\"");
        }
    }

    @Test
    void staticTokenModeFailsFastWhenBlankAndProtectsEndpointsAndPrometheus() throws Exception {
        String dbUrl = "jdbc:h2:mem:server_tok_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        assertThatThrownBy(() -> new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.server.auth.mode=STATIC_TOKEN",
                "--ateng.job.server.auth.static-token="
        )).hasRootCauseInstanceOf(IllegalStateException.class);

        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.server.auth.mode=STATIC_TOKEN",
                "--ateng.job.server.auth.static-token=YOUR_SERVER_TEST_TOKEN_12345"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            assertThat(sendGet(port, "/ateng-job/api/v1/bootstrap").statusCode()).isEqualTo(401);
            assertThat(sendGet(port, "/ateng-job/api/v1/bootstrap", "Authorization", "Bearer WRONG").statusCode())
                    .isEqualTo(401);

            HttpResponse<String> okResp = sendGet(
                    port, "/ateng-job/api/v1/bootstrap", "Authorization", "Bearer YOUR_SERVER_TEST_TOKEN_12345");
            assertThat(okResp.statusCode()).isEqualTo(200);
            assertThat(okResp.body()).contains("\"authMode\":\"server-static-token\"");

            HttpResponse<String> prom = sendGet(port, "/actuator/prometheus");
            assertThat(prom.statusCode()).isEqualTo(200);
            assertThat(prom.body()).contains("ateng_job_");
        }
    }

    @Test
    void trustedHeaderModeEnforcesSecretPermissionsWorkerGroupsAndMultiTenant() throws Exception {
        String dbUrl = "jdbc:h2:mem:server_hdr_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.server.auth.mode=TRUSTED_HEADER",
                "--ateng.job.server.auth.trusted-header.shared-secret=YOUR_PROXY_SECRET_12345",
                "--ateng.job.server.multi-tenant.enabled=true",
                "--ateng.job.server.multi-tenant.available-tenants[0]=tenant-a",
                "--ateng.job.server.multi-tenant.available-tenants[1]=tenant-b"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));

            // 缺共享密钥 -> 401
            assertThat(sendGet(port, "/ateng-job/api/v1/bootstrap", "X-Forwarded-User", "alice").statusCode())
                    .isEqualTo(401);

            // 最小权限用户可读但禁止创建定义与跨组查询
            HttpResponse<String> deniedCreate = HTTP.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ateng-job/api/v1/definitions"))
                            .header("Content-Type", "application/json")
                            .header("X-Ateng-Job-Proxy-Secret", "YOUR_PROXY_SECRET_12345")
                            .header("X-Forwarded-User", "alice")
                            .header("X-Forwarded-Worker-Groups", "orders")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"definitionKey\":\"d1\",\"handlerName\":\"h1\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(deniedCreate.statusCode()).isEqualTo(403);
            assertThat(deniedCreate.body()).contains("PERMISSION_DENIED");

            HttpResponse<String> deniedGroup = HTTP.send(
                    HttpRequest.newBuilder(URI.create(
                                    "http://127.0.0.1:" + port + "/ateng-job/api/v1/definitions?workerGroup=billing"))
                            .header("X-Ateng-Job-Proxy-Secret", "YOUR_PROXY_SECRET_12345")
                            .header("X-Forwarded-User", "alice")
                            .header("X-Forwarded-Worker-Groups", "orders")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(deniedGroup.statusCode()).isEqualTo(403);
            assertThat(deniedGroup.body()).contains("WORKER_GROUP_FORBIDDEN");

            // 持 * 权限与租户头正常解析多租户上下文
            HttpResponse<String> adminBoot = HTTP.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ateng-job/api/v1/bootstrap"))
                            .header("X-Ateng-Job-Proxy-Secret", "YOUR_PROXY_SECRET_12345")
                            .header("X-Forwarded-User", "platform-ops")
                            .header("X-Forwarded-Permissions", "*")
                            .header("X-Forwarded-Tenant", "tenant-a")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(adminBoot.statusCode()).isEqualTo(200);
            assertThat(adminBoot.body())
                    .contains("\"authMode\":\"server-trusted-header\"")
                    .contains("\"multiTenantEnabled\":true")
                    .contains("\"current\":\"tenant-a\"");
        }
    }

    @Test
    void bindsStorageDialectAndMultiTenantAvailableTenantsEnvVars() throws Exception {
        String dbUrl = "jdbc:h2:mem:server_env_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ATENG_JOB_STORAGE_DIALECT=ansi",
                "--ATENG_JOB_CONSOLE_SSE_MAX_ACTIVE_STREAMS=25",
                "--ATENG_JOB_SERVER_AUTH_MODE=TRUSTED_HEADER",
                "--ATENG_JOB_SERVER_TRUSTED_SECRET=YOUR_ENV_SECRET_12345",
                "--ATENG_JOB_SERVER_MULTI_TENANT_ENABLED=true",
                "--ATENG_JOB_SERVER_MULTI_TENANT_AVAILABLE_TENANTS=tenant-alpha,tenant-beta"
        )) {
            assertThat(ctx.getBean(io.github.atengk.job.storage.jdbc.dialect.SqlDialect.class).name())
                    .isEqualTo("ansi");
            assertThat(ctx.getBean(io.github.atengk.job.admin.sse.ExecutionLogStreamService.class).maxActiveStreams())
                    .isEqualTo(25);

            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            HttpResponse<String> bootResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ateng-job/api/v1/bootstrap"))
                            .header("X-Ateng-Job-Proxy-Secret", "YOUR_ENV_SECRET_12345")
                            .header("X-Forwarded-User", "ops-admin")
                            .header("X-Forwarded-Permissions", "*")
                            .header("X-Forwarded-Tenant", "tenant-alpha")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(bootResp.statusCode()).isEqualTo(200);
            assertThat(bootResp.body())
                    .contains("\"tenant-alpha\"")
                    .contains("\"tenant-beta\"");
        }
    }

    @TestConfiguration
    static class GracefulDrainTestConfig {

        static CountDownLatch entered = new CountDownLatch(1);
        static CountDownLatch release = new CountDownLatch(1);

        @Bean
        SimpleJobHandler blockingDrainJob() {
            return new SimpleJobHandler() {
                @Override
                public String name() {
                    return "drain-check-job";
                }

                @Override
                public JobResult execute(JobContext context) throws Exception {
                    entered.countDown();
                    boolean released = release.await(5, TimeUnit.SECONDS);
                    return released ? JobResult.ok("drained-ok") : JobResult.failed("TIMEOUT", "not released");
                }
            };
        }
    }

    @Test
    void drainsInFlightExecutionGracefullyOnShutdown() throws Exception {
        GracefulDrainTestConfig.entered = new CountDownLatch(1);
        GracefulDrainTestConfig.release = new CountDownLatch(1);
        String dbUrl = "jdbc:h2:mem:server_drain_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        ConfigurableApplicationContext ctx = new SpringApplication(
                AtengJobServerApplication.class, GracefulDrainTestConfig.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker.poll-min-backoff=40ms",
                "--ateng.job.worker.poll-max-backoff=80ms",
                "--ateng.job.worker.shutdown-timeout=5s",
                "--ateng.job.retention.enabled=false"
        );
        JobEngine engine = ctx.getBean(JobEngine.class);
        JobClient client = ctx.getBean(JobClient.class);

        String execId = client.enqueue(EnqueueRequest.immediate("drain-check-job", null));
        assertThat(GracefulDrainTestConfig.entered.await(5, TimeUnit.SECONDS)).isTrue();

        ExecutorService closer = Executors.newSingleThreadExecutor();
        try {
            Future<?> closeFuture = closer.submit(ctx::close);
            // 停机信号发出后延迟放行，验证优雅停机确实等待在途任务收尾而非强杀中断
            Thread.sleep(250);
            assertThat(closeFuture.isDone()).isFalse();

            GracefulDrainTestConfig.release.countDown();
            closeFuture.get(10, TimeUnit.SECONDS);

            // 容器关闭后 Hikari 连接池已销毁，直连保留在内存中的 H2 实例复核终态落库结果
            try (Connection conn = DriverManager.getConnection(dbUrl, "sa", "");
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT status, result_summary FROM ateng_job_execution WHERE id = ?")) {
                ps.setString(1, execId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("status")).isEqualTo("SUCCEEDED");
                    assertThat(rs.getString("result_summary")).isEqualTo("drained-ok");
                }
            }
            assertThat(engine.isRunning()).isFalse();
            assertThat(engine.activeExecutionCount()).isZero();
        } finally {
            GracefulDrainTestConfig.release.countDown();
            closer.shutdownNow();
            if (ctx.isActive()) {
                ctx.close();
            }
        }
    }

    @Test
    void httpJobIsDisabledByDefaultAndSupportsOptInViaServerConfig(CapturedOutput output) throws Exception {
        String dbUrl1 = "jdbc:h2:mem:server_http_off_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl1,
                "--ateng.job.retention.enabled=false"
        )) {
            assertThat(ctx.getBeansOfType(HttpJobHandler.class)).isEmpty();
        }

        String dbUrl2 = "jdbc:h2:mem:server_http_on_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl2,
                "--ateng.job.retention.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.http-job.enabled=true",
                "--ateng.job.http-job.worker-group=http-egress",
                "--ateng.job.http-job.ssrf.allow-hosts=127.0.0.1"
        )) {
            HttpJobHandler handler = ctx.getBean(HttpJobHandler.class);
            assertThat(handler.workerGroup()).isEqualTo("http-egress");
            assertThat(handler.config().allowedEnvPrefixes())
                    .containsExactly(HttpSecretProtector.DEFAULT_ALLOWED_ENV_PREFIX);
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            HttpResponse<String> handlersResp = sendGet(port, "/ateng-job/api/v1/handlers");
            assertThat(handlersResp.statusCode()).isEqualTo(200);
            assertThat(handlersResp.body())
                    .contains("\"handlerName\":\"ateng.http\"")
                    .contains("\"workerGroup\":\"http-egress\"");
            assertThat(output.getOut())
                    .contains("[SECURITY WARNING]")
                    .contains("ateng.job.http-job.env.allowed-prefixes")
                    .contains("httpJobEnvAllowedPrefixes=[ATENG_JOB_HTTP_SECRET_]");
        }
    }

    private static HttpResponse<String> sendGet(int port, String path, String... headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
