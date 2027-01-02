package io.github.atengk.job.worker.spring.autoconfigure;

import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.engine.JobEngineConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.boot.web.server.WebServer;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证跨库远程 Worker Starter 下默认 {@code node-id} 端口防撞派生、运行环境元数据与优雅停机移除配置开关
 * （兼容零 {@code spring-web} 类路径与内嵌 {@link WebServerApplicationContext} 宿主）。
 *
 * @author Ateng
 * @since 2027-01-02
 */
class DefaultWorkerNodeIdentityTest {

    /**
     * 轻量测试桩：不依赖 {@code spring-web} 即可模拟真实 Spring Boot Web 容器上下文。
     */
    private static final class StubWebServerApplicationContext
            extends AnnotationConfigApplicationContext
            implements WebServerApplicationContext {

        @Override
        public WebServer getWebServer() {
            return null;
        }

        @Override
        public String getServerNamespace() {
            return "server";
        }
    }

    /**
     * 无网络副作用的占位 {@link ExecutionTransport}，避免测试期间向外发起真实 HTTP 请求。
     */
    private static final class NoOpTransport implements ExecutionTransport {

        @Override
        public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup, Collection<String> handlerNames,
                                                 long nowMs, long leaseUntilMs, int maxBatch) {
            return List.of();
        }

        @Override
        public HeartbeatResponse heartbeat(HeartbeatRequest request) {
            return new HeartbeatResponse(Set.of(), Set.of());
        }

        @Override
        public void appendLogs(List<ExecutionLogEntry> entries) {
        }

        @Override
        public boolean complete(ExecutionCompletion completion) {
            return true;
        }

        @Override
        public boolean retry(ExecutionRetryRequest request) {
            return true;
        }

        @Override
        public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
        }

        @Override
        public void deregisterNode(String nodeId, long offlineAtMs) {
        }
    }

    @Test
    void webWorkerWithFixedPortDerivesDeterministicNodeIdAndCapturesRuntimeMetadata() {
        new ApplicationContextRunner(StubWebServerApplicationContext::new)
                .withConfiguration(AutoConfigurations.of(AtengJobWorkerAutoConfiguration.class))
                .withBean(ExecutionTransport.class, NoOpTransport::new)
                .withPropertyValues(
                        "spring.application.name=solid-worker",
                        "server.port=8092",
                        "ateng.job.worker-group=solid-server"
                )
                .run(ctx -> {
                    JobEngineConfig cfg = ctx.getBean(JobEngineConfig.class);
                    assertThat(cfg.nodeId()).startsWith("solid-server@").endsWith(":8092");
                    assertThat(cfg.removeNodeOnGracefulShutdown()).isFalse();
                    assertThat(cfg.runtimeMetadata())
                            .contains("\"appName\":\"solid-worker\"")
                            .contains("\"port\":8092")
                            .contains("\"bootId\"");
                });
    }

    @Test
    void webWorkerWithRandomPortZeroFallsBackToShortRandomNodeId() {
        new ApplicationContextRunner(StubWebServerApplicationContext::new)
                .withConfiguration(AutoConfigurations.of(AtengJobWorkerAutoConfiguration.class))
                .withBean(ExecutionTransport.class, NoOpTransport::new)
                .withPropertyValues(
                        "server.port=0",
                        "ateng.job.worker-group=solid-server"
                )
                .run(ctx -> {
                    JobEngineConfig cfg = ctx.getBean(JobEngineConfig.class);
                    assertThat(cfg.nodeId()).matches("solid-server@.+-[0-9a-f]{8}");
                });
    }

    @Test
    void nonWebWorkerFallsBackToShortRandomNodeIdAndRespectsGracefulRemovalFlag() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobWorkerAutoConfiguration.class))
                .withBean(ExecutionTransport.class, NoOpTransport::new)
                .withPropertyValues(
                        "server.port=8080",
                        "ateng.job.worker-group=batch-worker",
                        "ateng.job.worker.remove-node-on-graceful-shutdown=true"
                )
                .run(ctx -> {
                    JobEngineConfig cfg = ctx.getBean(JobEngineConfig.class);
                    assertThat(cfg.nodeId()).matches("batch-worker@.+-[0-9a-f]{8}");
                    assertThat(cfg.removeNodeOnGracefulShutdown()).isTrue();
                    assertThat(cfg.runtimeMetadata()).contains("\"bootId\"");
                });
    }

    @Test
    void explicitNodeIdAlwaysWinsOnRemoteWorker() {
        new ApplicationContextRunner(StubWebServerApplicationContext::new)
                .withConfiguration(AutoConfigurations.of(AtengJobWorkerAutoConfiguration.class))
                .withBean(ExecutionTransport.class, NoOpTransport::new)
                .withPropertyValues(
                        "server.port=8080",
                        "ateng.job.node-id=remote-pod-7",
                        "ateng.job.worker-group=solid-server"
                )
                .run(ctx -> {
                    JobEngineConfig cfg = ctx.getBean(JobEngineConfig.class);
                    assertThat(cfg.nodeId()).isEqualTo("remote-pod-7");
                });
    }

    @Test
    void failsFastWhenExplicitNodeIdExceedsMaxLengthOnRemoteWorker() {
        String overlong = "w".repeat(129);
        new ApplicationContextRunner(StubWebServerApplicationContext::new)
                .withConfiguration(AutoConfigurations.of(AtengJobWorkerAutoConfiguration.class))
                .withBean(ExecutionTransport.class, NoOpTransport::new)
                .withPropertyValues(
                        "server.port=8080",
                        "ateng.job.node-id=" + overlong,
                        "ateng.job.worker-group=solid-server"
                )
                .run(ctx -> assertThat(ctx)
                        .hasFailed()
                        .getFailure()
                        .hasStackTraceContaining("128"));

        // 纯客户端模式（worker.enabled=false）也须在启动期校验显式 node-id 长度上限
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobWorkerAutoConfiguration.class))
                .withPropertyValues(
                        "ateng.job.worker.enabled=false",
                        "ateng.job.node-id=" + overlong,
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(ctx -> assertThat(ctx)
                        .hasFailed()
                        .getFailure()
                        .hasStackTraceContaining("128"));
    }
}
