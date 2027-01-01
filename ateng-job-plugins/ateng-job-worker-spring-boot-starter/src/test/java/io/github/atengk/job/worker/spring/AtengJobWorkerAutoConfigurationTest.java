package io.github.atengk.job.worker.spring;

import ch.qos.logback.classic.LoggerContext;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.http.HttpSecretProtector;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.security.SsrfGuard;
import io.github.atengk.job.core.security.SsrfPolicy;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobSchemaGenerator;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.transport.http.HttpJobClient;
import io.github.atengk.job.transport.http.HttpPullTransport;
import io.github.atengk.job.transport.http.HttpPullTransportConfig;
import io.github.atengk.job.transport.http.HttpWorkflowClient;
import io.github.atengk.job.transport.http.WorkerHttpClient;
import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerLifecycle;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerLogbackMdcAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerMicrometerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerMicrometerTracingAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerProperties;
import io.github.atengk.job.worker.spring.handler.WorkerJobHandlerRegistrar;
import io.github.atengk.job.worker.spring.logging.WorkerLogbackMdcBridge;
import io.github.atengk.job.worker.spring.observability.WorkerMicrometerObservationListener;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AtengJobWorkerAutoConfiguration} 全量自动装配单元测试：验证零 {@link DataSource} 启动、
 * 共享连接池/熔断器、纯远程客户端模式、Relaxed Binding 环境变量绑定、软依赖隔离、
 * Micrometer Gauge 强引用、输入安全校验与凭据零泄露。
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ExtendWith(OutputCaptureExtension.class)
class AtengJobWorkerAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JacksonAutoConfiguration.class,
                    AtengJobWorkerMicrometerAutoConfiguration.class,
                    AtengJobWorkerMicrometerTracingAutoConfiguration.class,
                    AtengJobWorkerLogbackMdcAutoConfiguration.class,
                    AtengJobWorkerAutoConfiguration.class
            ));

    @Test
    void autoConfiguresZeroDbWorkerAndSharesHttpClientBetweenTransportAndJobClient(CapturedOutput output) {
        contextRunner
                .withPropertyValues(
                        "ateng.job.node-id=worker-unit-1",
                        "ateng.job.worker-group=orders",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080,http://127.0.0.1:18081",
                        "ateng.job.remote.long-poll-wait=15s",
                        "ateng.job.remote.auth.mode=NONE"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(DataSource.class);
                    assertThat(context).hasSingleBean(JobEngine.class);
                    assertThat(context).hasSingleBean(HttpPullTransport.class);
                    assertThat(context).hasSingleBean(HttpJobClient.class);
                    assertThat(context).hasSingleBean(HttpWorkflowClient.class);
                    assertThat(context).hasSingleBean(JobJsonCodec.class);
                    assertThat(context).hasSingleBean(JobSchemaGenerator.class);
                    assertThat(context).hasSingleBean(AtengJobWorkerLifecycle.class);
                    assertThat(context).doesNotHaveBean(WorkerLogbackMdcBridge.class);

                    JobEngine engine = context.getBean(JobEngine.class);
                    HttpPullTransport transport = context.getBean(HttpPullTransport.class);
                    HttpJobClient jobClient = context.getBean(HttpJobClient.class);
                    HttpWorkflowClient workflowClient = context.getBean(HttpWorkflowClient.class);
                    WorkerHttpClient sharedClient = context.getBean(WorkerHttpClient.class);

                    assertThat(engine.isPureRemoteWorkerMode()).isTrue();
                    assertThat(engine.config().schedulerEnabled()).isFalse();
                    assertThat(engine.config().consoleEnabled()).isFalse();
                    assertThat(engine.config().workerEnabled()).isTrue();
                    assertThat(engine.config().claimLongPollWait()).isEqualTo(Duration.ofSeconds(15));
                    assertThat(engine.client()).isSameAs(jobClient);
                    assertThat(engine.workflowClient()).isSameAs(workflowClient);
                    assertThat(transport.httpClient()).isSameAs(sharedClient);
                    assertThat(jobClient.httpClient()).isSameAs(sharedClient);
                    assertThat(jobClient.router()).isSameAs(transport.router());
                    assertThat(workflowClient.httpClient()).isSameAs(sharedClient);
                    assertThat(workflowClient.router()).isSameAs(transport.router());
                    assertThat(transport.config().serverUrls()).hasSize(2);
                    assertThat(output.getOut()).contains("[SECURITY WARNING]");
                });
    }

    @Test
    void supportsRemoteClientOnlyModeWhenWorkerLoopDisabled(CapturedOutput output) {
        contextRunner
                .withPropertyValues(
                        "ateng.job.worker-group=gateway",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080",
                        "ateng.job.remote.auth.mode=STATIC_TOKEN",
                        "ateng.job.remote.auth.static-token=YOUR_CLIENT_ONLY_SECRET_TOKEN"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(JobEngine.class);
                    assertThat(context).hasSingleBean(JobClient.class);
                    assertThat(context.getBean(JobClient.class)).isInstanceOf(HttpJobClient.class);
                    assertThat(context).hasSingleBean(WorkflowClient.class);
                    assertThat(context.getBean(WorkflowClient.class)).isInstanceOf(HttpWorkflowClient.class);
                    assertThat(output.getOut())
                            .contains("REMOTE_CLIENT_ONLY")
                            .doesNotContain("YOUR_CLIENT_ONLY_SECRET_TOKEN");
                    assertThat(context.getBean(AtengJobWorkerProperties.class).getRemote().toString())
                            .doesNotContain("YOUR_CLIENT_ONLY_SECRET_TOKEN");
                });
    }

    @Test
    void disablesEntireAutoConfigurationWhenGlobalSwitchIsFalse() {
        contextRunner
                .withPropertyValues("ateng.job.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(ExecutionTransport.class);
                    assertThat(context).doesNotHaveBean(JobClient.class);
                    assertThat(context).doesNotHaveBean(WorkflowClient.class);
                    assertThat(context).doesNotHaveBean(JobEngine.class);
                });
    }

    @Test
    void bindsContainerEnvironmentVariablesViaRelaxedBindingAndMasksSecrets() {
        String envSecret = "YOUR_ENV_HMAC_SECRET_9988776655";
        contextRunner
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of(
                                "ATENG_JOB_VIRTUAL_THREADS", "true",
                                "ATENG_JOB_WORKER_GROUP", "env-orders",
                                "ATENG_JOB_REMOTE_SERVER_URLS", "http://hub1.internal:8080,http://hub2.internal:8080",
                                "ATENG_JOB_REMOTE_AUTH_MODE", "HMAC_SHA256",
                                "ATENG_JOB_REMOTE_AUTH_HMAC_SECRET", envSecret
                        ))))
                .withPropertyValues("ateng.job.worker.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AtengJobWorkerProperties props = context.getBean(AtengJobWorkerProperties.class);
                    HttpPullTransportConfig config = context.getBean(HttpPullTransportConfig.class);

                    assertThat(props.isVirtualThreads()).isTrue();
                    assertThat(props.getWorkerGroup()).isEqualTo("env-orders");
                    assertThat(config.serverUrls()).hasSize(2);
                    assertThat(config.authConfig().mode()).isEqualTo(WorkerAuthMode.HMAC_SHA256);
                    assertThat(config.authConfig().toString()).doesNotContain(envSecret);
                    assertThat(props.getRemote().toString()).doesNotContain(envSecret);
                });
    }

    @Test
    void failsFastOnMissingServerUrlsExcessiveLongPollControlCharsOrConflictingSecrets() {
        contextRunner.run(context -> assertThat(context)
                .hasFailed()
                .getFailure()
                .hasStackTraceContaining("ateng.job.remote.server-urls"));

        contextRunner
                .withPropertyValues(
                        "ateng.job.remote.server-urls=http://127.0.0.1:8080",
                        "ateng.job.remote.long-poll-wait=45s"
                )
                .run(context -> assertThat(context)
                        .hasFailed()
                        .getFailure()
                        .hasStackTraceContaining("[0s, 30s]"));

        contextRunner
                .withPropertyValues(
                        "ateng.job.remote.server-urls=http://127.0.0.1:8080\r\nX-Injected: bad"
                )
                .run(context -> assertThat(context)
                        .hasFailed()
                        .getFailure()
                        .hasStackTraceContaining("控制字符"));

        contextRunner
                .withPropertyValues(
                        "ateng.job.remote.server-urls=http://127.0.0.1:8080",
                        "ateng.job.remote.auth.mode=HMAC_SHA256",
                        "ateng.job.remote.auth.hmac.secret=YOUR_SECRET_ONE_123456",
                        "ateng.job.remote.auth.hmac.global-secret=YOUR_SECRET_TWO_654321"
                )
                .run(context -> assertThat(context)
                        .hasFailed()
                        .getFailure()
                        .hasStackTraceContaining("不能同时配置为不同值"));

        // nodeId / workerGroup 含尾随或中间控制字符必须在 trim 前拒绝（模拟真实环境变量/Secret 末尾换行）
        contextRunner
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("control-char-worker-group", Map.of(
                                "ateng.job.worker-group", "orders\n",
                                "ateng.job.remote.server-urls", "http://127.0.0.1:8080"
                        ))))
                .run(context -> assertThat(context)
                        .hasFailed()
                        .getFailure()
                        .hasStackTraceContaining("控制字符"));

        contextRunner
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("control-char-node-id", Map.of(
                                "ateng.job.node-id", "worker-node\r",
                                "ateng.job.remote.server-urls", "http://127.0.0.1:8080"
                        ))))
                .run(context -> assertThat(context)
                        .hasFailed()
                        .getFailure()
                        .hasStackTraceContaining("控制字符"));

        // HMAC_SHA256 仅配其他组密钥但缺省 worker-group 无对应密钥时启动期 fail-fast
        contextRunner
                .withPropertyValues(
                        "ateng.job.worker-group=orders",
                        "ateng.job.remote.server-urls=http://127.0.0.1:8080",
                        "ateng.job.remote.auth.mode=HMAC_SHA256",
                        "ateng.job.remote.auth.hmac.group-secrets.billing=YOUR_BILLING_ONLY_SECRET_123456"
                )
                .run(context -> assertThat(context)
                        .hasFailed()
                        .getFailure()
                        .hasStackTraceContaining("未为工作组 [orders] 配置 HMAC 密钥"));
    }

    @Test
    void keepsZeroDbWorkerEngineWiredWhenHostSuppliesCustomExecutionTransportWithoutServerUrls() {
        ExecutionTransport customTransport = new ExecutionTransport() {
            @Override
            public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup,
                                                     Collection<String> handlerNames,
                                                     long nowMs, long leaseUntilMs, int maxBatch) {
                return List.of();
            }

            @Override
            public HeartbeatResponse heartbeat(HeartbeatRequest request) {
                return HeartbeatResponse.empty();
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
        };

        contextRunner
                .withBean(ExecutionTransport.class, () -> customTransport)
                .withPropertyValues("ateng.job.worker-group=custom-group")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(JobEngine.class);
                    assertThat(context).hasSingleBean(WorkerJobHandlerRegistrar.class);
                    assertThat(context).hasSingleBean(AtengJobWorkerLifecycle.class);
                    assertThat(context).doesNotHaveBean(HttpPullTransportConfig.class);
                    assertThat(context).doesNotHaveBean(HttpJobClient.class);
                    assertThat(context).doesNotHaveBean(HttpWorkflowClient.class);
                });
    }

    @Test
    void startsCleanlyWithoutOptionalMicrometerTracingAndLogbackOnClasspath() {
        contextRunner
                .withClassLoader(new FilteredClassLoader(MeterRegistry.class, Tracer.class, LoggerContext.class))
                .withPropertyValues(
                        "ateng.job.worker.enabled=false",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080",
                        "ateng.job.log.mdc-bridge-enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(HttpJobClient.class);
                    assertThat(context).doesNotHaveBean(WorkerMicrometerObservationListener.class);
                    assertThat(context).doesNotHaveBean(WorkerLogbackMdcBridge.class);
                });
    }

    @Test
    void bindsMicrometerGaugesWithStrongReferenceAndEnablesOptionalLogbackMdcBridge() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        contextRunner
                .withBean(MeterRegistry.class, () -> registry)
                .withPropertyValues(
                        "ateng.job.node-id=worker-obs-1",
                        "ateng.job.worker-group=obs-group",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080",
                        "ateng.job.log.mdc-bridge-enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(WorkerMicrometerObservationListener.class);
                    assertThat(context).hasSingleBean(WorkerLogbackMdcBridge.class);
                    assertThat(WorkerLogbackMdcBridge.isAppenderAttached()).isTrue();

                    JobEngineConfig cfg = context.getBean(JobEngineConfig.class);
                    System.gc();
                    Gauge activeGauge = registry.find("ateng.job.worker.active")
                            .tag("node_id", "worker-obs-1")
                            .tag("worker_group", "obs-group")
                            .gauge();
                    Gauge slotsGauge = registry.find("ateng.job.worker.slots.available")
                            .tag("node_id", "worker-obs-1")
                            .tag("worker_group", "obs-group")
                            .gauge();
                    assertThat(activeGauge).isNotNull();
                    assertThat(slotsGauge).isNotNull();
                    assertThat(activeGauge.value()).isEqualTo(0.0d);
                    assertThat(slotsGauge.value()).isEqualTo((double) cfg.maxConcurrency());
                });
        // 上下文关闭后 Appender 自动卸载干净
        assertThat(WorkerLogbackMdcBridge.isAppenderAttached()).isFalse();
    }

    @Test
    void autoConfiguresOptionalHttpJobWithAllowlistAndSsrfGuardInZeroDbRemoteWorker(CapturedOutput output) {
        // 1. 默认关闭 HttpJob，仅保留 SsrfGuard 供复用
        contextRunner
                .withPropertyValues(
                        "ateng.job.worker-group=http-egress",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(SsrfGuard.class);
                    assertThat(context).doesNotHaveBean(HttpJobHandler.class);
                });

        // 2. 按需开启后自动装配 HttpJobHandler、注入白名单前缀/SSRF 配置并自动注册到零 DB JobEngine
        contextRunner
                .withPropertyValues(
                        "ateng.job.node-id=http-worker-1",
                        "ateng.job.worker-group=http-egress",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080",
                        "ateng.job.http-job.enabled=true",
                        "ateng.job.http-job.worker-group=http-egress",
                        "ateng.job.http-job.max-redirects=3",
                        "ateng.job.http-job.ssrf.allow-cidrs[0]=10.30.0.0/16",
                        "ateng.job.http-job.ssrf.allow-hosts[0]=api.internal.local",
                        "ateng.job.http-job.env.allowed-prefixes=ATENG_JOB_HTTP_SECRET_,PARTNER_API_"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(DataSource.class);
                    assertThat(context).hasSingleBean(HttpJobHandler.class);

                    HttpJobHandler handler = context.getBean(HttpJobHandler.class);
                    assertThat(handler.workerGroup()).isEqualTo("http-egress");
                    assertThat(handler.config().maxRedirects()).isEqualTo(3);
                    assertThat(handler.config().ssrfGuard().policy().blockCloudMetadata()).isTrue();
                    assertThat(handler.config().ssrfGuard().policy().allowHosts()).containsExactly("api.internal.local");
                    assertThat(handler.config().allowedEnvPrefixes())
                            .containsExactly("ATENG_JOB_HTTP_SECRET_", "PARTNER_API_");

                    JobEngine engine = context.getBean(JobEngine.class);
                    assertThat(engine.handlerRegistry().find(HttpJobHandler.HANDLER_NAME)).isPresent();
                    assertThat(output.getOut())
                            .contains("httpJobEnvAllowedPrefixes=[ATENG_JOB_HTTP_SECRET_, PARTNER_API_]");
                });

        // 3. 缺省白名单默认仅放行 ATENG_JOB_HTTP_SECRET_，非法通配符 * 启动快速失败
        contextRunner
                .withPropertyValues(
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080",
                        "ateng.job.http-job.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(HttpJobHandler.class).config().allowedEnvPrefixes())
                            .containsExactly(HttpSecretProtector.DEFAULT_ALLOWED_ENV_PREFIX);
                });

        contextRunner
                .withPropertyValues(
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080",
                        "ateng.job.http-job.enabled=true",
                        "ateng.job.http-job.env.allowed-prefixes=*"
                )
                .run(context -> assertThat(context).hasFailed());

        // 4. 纯客户端模式（worker.enabled=false）下即使配置 http-job.enabled=true 也不装配执行器
        contextRunner
                .withPropertyValues(
                        "ateng.job.worker.enabled=false",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080",
                        "ateng.job.http-job.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(HttpJobHandler.class);
                    assertThat(context).doesNotHaveBean(SsrfPolicy.class);
                    assertThat(context).doesNotHaveBean(SsrfGuard.class);
                });
    }

    @Test
    void enforcesModeSwitchValidationAndFailsFastWhenEmbeddedStarterMissing(CapturedOutput output) {
        // 1. 显式 mode=remote 正常装配并回显 runMode=REMOTE(configured=remote)
        contextRunner
                .withPropertyValues(
                        "ateng.job.mode=REMOTE",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(JobEngine.class);
                    assertThat(context.getBean(AtengJobWorkerProperties.class).getMode())
                            .isEqualTo(io.github.atengk.job.spring.AtengJobMode.REMOTE);
                });
        assertThat(output.getAll()).contains("runMode=REMOTE(configured=remote)");

        // 2. 单引 Worker Starter 却显式配置 mode=embedded -> 立即快速失败
        contextRunner
                .withPropertyValues(
                        "ateng.job.mode=embedded",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .rootCause()
                            .hasMessageContaining("ateng.job.mode=embedded")
                            .hasMessageContaining("ateng-job-spring-boot-starter");
                });

        // 3. 非法 mode 立即快速失败；总开关关闭时短路跳过 mode 校验
        contextRunner
                .withPropertyValues(
                        "ateng.job.mode=invalid",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class)
                            .rootCause()
                            .hasMessageContaining("invalid");
                });

        contextRunner
                .withPropertyValues(
                        "ateng.job.enabled=false",
                        "ateng.job.mode=invalid"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(JobEngine.class);
                    assertThat(context).doesNotHaveBean(AtengJobWorkerProperties.class);
                });
    }
}
