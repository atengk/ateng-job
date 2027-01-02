package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.engine.JobEngineConfig;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import org.springframework.core.env.MapPropertySource;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 Spring Boot 自动配置下默认 {@code node-id} 的端口防撞派生、运行环境元数据与离线节点保留策略默认值。
 *
 * @author Ateng
 * @since 2027-01-02
 */
class DefaultNodeIdentityAutoConfigurationTest {

    @Configuration(proxyBeanMethods = false)
    static class TestDataSourceConfig {
        @Bean
        DataSource dataSource() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:node_id_test_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            return ds;
        }
    }

    @Test
    void webContextWithFixedPortDerivesDeterministicNodeIdAndCapturesRuntimeMetadata() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobAutoConfiguration.class))
                .withUserConfiguration(TestDataSourceConfig.class)
                .withPropertyValues(
                        "spring.application.name=order-service",
                        "server.port=8091",
                        "ateng.job.worker-group=order",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false"
                )
                .run(ctx -> {
                    JobEngineConfig cfg = ctx.getBean(JobEngineConfig.class);
                    assertThat(cfg.nodeId()).startsWith("order@").endsWith(":8091");
                    assertThat(cfg.offlineNodeRetention()).isEqualTo(Duration.ofHours(1));
                    assertThat(cfg.removeNodeOnGracefulShutdown()).isFalse();
                    assertThat(cfg.runtimeMetadata())
                            .contains("\"appName\":\"order-service\"")
                            .contains("\"port\":8091")
                            .contains("\"pid\"");
                });
    }

    @Test
    void webContextWithRandomPortZeroFallsBackToShortRandomNodeId() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobAutoConfiguration.class))
                .withUserConfiguration(TestDataSourceConfig.class)
                .withPropertyValues(
                        "server.port=0",
                        "ateng.job.worker-group=order",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false"
                )
                .run(ctx -> {
                    JobEngineConfig cfg = ctx.getBean(JobEngineConfig.class);
                    assertThat(cfg.nodeId()).matches("order@.+-[0-9a-f]{8}");
                });
    }

    @Test
    void nonWebContextFallsBackToShortRandomNodeIdAndRespectsGracefulRemovalFlag() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobAutoConfiguration.class))
                .withUserConfiguration(TestDataSourceConfig.class)
                .withPropertyValues(
                        "server.port=8080",
                        "ateng.job.worker-group=batch",
                        "ateng.job.worker.remove-node-on-graceful-shutdown=true",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false"
                )
                .run(ctx -> {
                    JobEngineConfig cfg = ctx.getBean(JobEngineConfig.class);
                    assertThat(cfg.nodeId()).matches("batch@.+-[0-9a-f]{8}");
                    assertThat(cfg.removeNodeOnGracefulShutdown()).isTrue();
                });
    }

    @Test
    void explicitNodeIdAlwaysWins() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobAutoConfiguration.class))
                .withUserConfiguration(TestDataSourceConfig.class)
                .withPropertyValues(
                        "server.port=8080",
                        "ateng.job.node-id=k8s-pod-abc",
                        "ateng.job.worker-group=order",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false"
                )
                .run(ctx -> {
                    JobEngineConfig cfg = ctx.getBean(JobEngineConfig.class);
                    assertThat(cfg.nodeId()).isEqualTo("k8s-pod-abc");
                });
    }

    @Test
    void failsFastWhenExplicitNodeIdExceedsMaxLengthOrContainsControlChars() {
        String overlong = "p".repeat(129);
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobAutoConfiguration.class))
                .withUserConfiguration(TestDataSourceConfig.class)
                .withPropertyValues(
                        "server.port=8080",
                        "ateng.job.node-id=" + overlong,
                        "ateng.job.worker-group=order",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false"
                )
                .run(ctx -> assertThat(ctx)
                        .hasFailed()
                        .getFailure()
                        .hasStackTraceContaining("128"));

        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobAutoConfiguration.class))
                .withUserConfiguration(TestDataSourceConfig.class)
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("ctrl-node-id", Map.of("ateng.job.node-id", "embedded-node\n"))))
                .withPropertyValues(
                        "server.port=8080",
                        "ateng.job.worker-group=order",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false"
                )
                .run(ctx -> assertThat(ctx)
                        .hasFailed()
                        .getFailure()
                        .hasStackTraceContaining("控制字符"));
    }
}
