package io.github.atengk.job.plugin.event.webhook.spring;

import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.LoggingAlertExecutionEventSink;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.plugin.event.webhook.WebhookExecutionEventSink;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerAutoConfiguration;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AtengJobWebhookEventAutoConfiguration} 自动装配、Starter 聚合联调与 Micrometer 软桥接单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AtengJobWebhookEventAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AtengJobWebhookEventAutoConfiguration.class));

    @Test
    void disabledByDefaultAndWhenGlobalJobDisabled() {
        contextRunner.run(ctx -> assertThat(ctx).doesNotHaveBean(WebhookExecutionEventSink.class));

        contextRunner
                .withPropertyValues(
                        "ateng.job.enabled=false",
                        "ateng.job.event.webhook.enabled=true",
                        "ateng.job.event.webhook.url=https://hooks.example.com/events"
                )
                .run(ctx -> assertThat(ctx).doesNotHaveBean(WebhookExecutionEventSink.class));
    }

    @Test
    void registersWebhookSinkBridgesMicrometerAndKeepsGaugeAliveAfterGc() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch delivered = new CountDownLatch(1);
        server.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            delivered.countDown();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";

        try {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            contextRunner
                    .withBean(MeterRegistry.class, () -> registry)
                    .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                            new SystemEnvironmentPropertySource("test-env", Map.of("ATENG_JOB_VIRTUAL_THREADS", "true"))))
                    .withPropertyValues(
                            "ateng.job.event.webhook.enabled=true",
                            "ateng.job.event.webhook.url=" + url,
                            "ateng.job.event.webhook.signing-secret=test-secret",
                            "ateng.job.event.webhook.ssrf.allow-cidrs[0]=127.0.0.0/8",
                            "ateng.job.event.webhook.included-events=ALERT_TRIGGERED,ALERT_RECOVERED",
                            "ateng.job.event.webhook.queue-capacity=64"
                    )
                    .run(ctx -> {
                        assertThat(ctx).hasSingleBean(WebhookExecutionEventSink.class);
                        assertThat(ctx).hasSingleBean(ExecutionEventSink.class);

                        WebhookExecutionEventSink sink = ctx.getBean(WebhookExecutionEventSink.class);
                        // 验证 Relaxed Binding 正确继承全局环境变量 ATENG_JOB_VIRTUAL_THREADS=true
                        assertThat(sink.dispatchConfig().virtualThreads()).isTrue();

                        // 验证 GC 后 Gauge 因强引用保活绝不退化为 NaN
                        System.gc();
                        Gauge queueGauge = registry.find("ateng.job.event.queue.size").tag("channel", "webhook").gauge();
                        assertThat(queueGauge).isNotNull();
                        assertThat(Double.isFinite(queueGauge.value())).isTrue();

                        sink.onEvent(new ExecutionEvent(
                                ExecutionEventType.EXECUTION_STARTED, "e-skip", "default", "def-1", "default", "h",
                                1, 1735459200000L, null, null, null));
                        sink.onEvent(new ExecutionEvent(
                                ExecutionEventType.ALERT_TRIGGERED, "e-hit", "default", "def-1", "default", "h",
                                3, 1735459200100L, "alert", "ERR", "msg", 3, 0));

                        assertThat(delivered.await(5, TimeUnit.SECONDS)).isTrue();
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        while (sink.stats().deliveredCount() < 1L && System.nanoTime() < deadline) {
                            Thread.sleep(15L);
                        }

                        assertThat(registry.find("ateng.job.event.delivered")
                                .tag("channel", "webhook")
                                .tag("event_type", "ALERT_TRIGGERED")
                                .counter().count()).isEqualTo(1.0d);
                        assertThat(registry.find("ateng.job.event.dropped")
                                .tag("channel", "webhook")
                                .tag("reason", "filtered")
                                .counter().count()).isEqualTo(1.0d);
                    });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void integratesWithAtengJobAutoConfigurationAndRespectsCustomHostMetricsBean() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch delivered = new CountDownLatch(1);
        server.createContext("/engine-hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            delivered.countDown();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/engine-hook";

        AtomicInteger customDeliveredCount = new AtomicInteger(0);
        EventDeliveryMetrics customMetrics = new EventDeliveryMetrics() {
            @Override
            public void onDelivered(String channel, ExecutionEventType eventType, long durationMs) {
                if ("webhook".equals(channel) && eventType == ExecutionEventType.EXECUTION_SUCCEEDED) {
                    customDeliveredCount.incrementAndGet();
                }
            }
        };

        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_wh_spring_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        try {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(
                            AtengJobMicrometerAutoConfiguration.class,
                            AtengJobWebhookEventAutoConfiguration.class,
                            AtengJobAutoConfiguration.class
                    ))
                    .withBean(DataSource.class, () -> ds)
                    .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                    .withBean(EventDeliveryMetrics.class, () -> customMetrics)
                    .withBean(SimpleJobHandler.class, () -> new SimpleJobHandler() {
                        @Override
                        public String name() {
                            return "wh-engine-demo";
                        }

                        @Override
                        public JobResult execute(JobContext context) {
                            return JobResult.ok("done");
                        }
                    })
                    .withPropertyValues(
                            "ateng.job.scheduler.enabled=false",
                            "ateng.job.worker.enabled=true",
                            "ateng.job.console.enabled=false",
                            "ateng.job.worker.poll-min-backoff=20ms",
                            "ateng.job.worker.poll-max-backoff=50ms",
                            "ateng.job.event.webhook.enabled=true",
                            "ateng.job.event.webhook.url=" + url,
                            "ateng.job.event.webhook.ssrf.allow-cidrs[0]=127.0.0.0/8",
                            "ateng.job.event.webhook.included-events=EXECUTION_SUCCEEDED"
                    )
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        // 同时存在默认告警日志 Sink 与 Webhook Sink，由 JobEngine 经 CompositeExecutionEventSink 聚合
                        assertThat(ctx.getBeansOfType(ExecutionEventSink.class).values())
                                .anyMatch(LoggingAlertExecutionEventSink.class::isInstance)
                                .anyMatch(WebhookExecutionEventSink.class::isInstance);

                        JobEngine engine = ctx.getBean(JobEngine.class);
                        String execId = engine.client().enqueue(EnqueueRequest.immediate("wh-engine-demo", null));
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        while (System.nanoTime() < deadline) {
                            JobExecution ex = engine.client().findExecution(execId).orElse(null);
                            if (ex != null && ex.status().isTerminal()) {
                                break;
                            }
                            Thread.sleep(25L);
                        }
                        assertThat(delivered.await(5, TimeUnit.SECONDS)).isTrue();
                        long metricDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        while (customDeliveredCount.get() < 1 && System.nanoTime() < metricDeadline) {
                            Thread.sleep(15L);
                        }
                        assertThat(customDeliveredCount.get()).isEqualTo(1);
                    });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void startsCleanlyWhenMicrometerIsAbsentFromClasspath() {
        contextRunner
                .withClassLoader(new FilteredClassLoader(MeterRegistry.class))
                .withPropertyValues(
                        "ateng.job.event.webhook.enabled=true",
                        "ateng.job.event.webhook.url=https://hooks.example.com/events"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(WebhookExecutionEventSink.class);
                });
    }
}
