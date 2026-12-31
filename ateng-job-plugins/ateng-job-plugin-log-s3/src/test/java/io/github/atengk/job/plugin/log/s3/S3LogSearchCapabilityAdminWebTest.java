package io.github.atengk.job.plugin.log.s3;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.engine.JobEngine;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 2 + 接缝 3 集成测试：验证装配 S3/MinIO 日志插件时控制面 {@code /bootstrap}
 * 下发 {@code capabilities.logSearch=false}，且调用 {@code GET /api/v1/logs/search}
 * 优雅返回 HTTP 501 ({@code LOG_SEARCH_UNAVAILABLE})。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class S3LogSearchCapabilityAdminWebTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @SpringBootApplication
    static class S3AdminWebApp {
    }

    @Test
    void s3ModeExposesLogSearchFalseAndReturns501LogSearchUnavailable() throws Exception {
        String dbUrl = "jdbc:h2:mem:s3_admin_web_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        try (ConfigurableApplicationContext ctx = new SpringApplication(S3AdminWebApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.log.s3.enabled=true",
                "--ateng.job.log.s3.endpoint=http://127.0.0.1:19000",
                "--ateng.job.log.s3.bucket=ateng-test-logs",
                "--ateng.job.log.s3.access-key=YOUR_S3_ACCESS_KEY",
                "--ateng.job.log.s3.secret-key=YOUR_S3_SECRET_KEY"
        )) {
            JobEngine engine = ctx.getBean(JobEngine.class);
            assertThat(engine.logStore()).isInstanceOf(S3JobLogStore.class);
            assertThat(engine.supportsLogSearch()).isFalse();

            String baseUrl = "http://127.0.0.1:" + ctx.getEnvironment().getProperty("local.server.port")
                    + "/ateng-job/api/v1";

            HttpResponse<String> bootResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/bootstrap")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(bootResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(bootResp.body()).path("capabilities").path("logSearch").asBoolean()).isFalse();

            HttpResponse<String> searchResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/logs/search?keyword=err")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(searchResp.statusCode()).isEqualTo(501);
            JsonNode problem = MAPPER.readTree(searchResp.body());
            assertThat(problem.path("code").asText()).isEqualTo("LOG_SEARCH_UNAVAILABLE");
        }
    }
}
