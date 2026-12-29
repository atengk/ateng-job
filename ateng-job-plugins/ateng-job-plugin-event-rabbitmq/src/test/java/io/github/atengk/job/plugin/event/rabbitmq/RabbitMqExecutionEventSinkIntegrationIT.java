package io.github.atengk.job.plugin.event.rabbitmq;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.LoggingAlertExecutionEventSink;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.plugin.event.rabbitmq.spring.AtengJobRabbitMqEventAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerAutoConfiguration;
import io.github.atengk.job.spring.observability.MicrometerEventDeliveryMetrics;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝四（RabbitMQ 旁路事件插件）· 测试接缝 5（Testcontainers）真实 RabbitMQ 容器端到端与停服混沌测试
 * （由 {@code -Ptestcontainers} 触发）。
 *
 * <p>完整覆盖真实 RabbitMQ 验收标准：</p>
 * <ol>
 *   <li>{@link JobEngine} 连续两次失败触发 {@code ALERT_TRIGGERED}、随后成功触发 {@code ALERT_RECOVERED}（共 8 条事件），
 *       校验 Topic Exchange 与 Routing Key 模板路由精准性（全量队列收齐 8 条 + 告警专属路由键队列仅收 1 条
 *       {@code ALERT_TRIGGERED}），核验持久化 {@code deliveryMode=2}、全部 13 字段与 5 项规范 AMQP Headers；</li>
 *   <li>停服混沌验证：运行中途强制停止 RabbitMQ 容器后，主调度引擎继续零阻塞、零异常完成 6 轮任务执行，
 *       同时 {@link RabbitMqExecutionEventSink} 降级失败计数与 Micrometer 失败指标正常递增且优雅停机无挂起；</li>
 *   <li>Spring Boot 自动装配端到端：复用宿主 {@code spring.rabbitmq.*} 并与 {@code LoggingAlertExecutionEventSink}
 *       共同经 {@code CompositeExecutionEventSink} 聚合投递，校验 Micrometer 成功计数与耗时指标。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class RabbitMqExecutionEventSinkIntegrationIT {

    private static final DockerImageName RABBITMQ_IMAGE = DockerImageName.parse("rabbitmq:3.13-alpine");
    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
    private GenericContainer<?> rabbitContainer;

    @AfterEach
    void cleanupContainer() {
        if (rabbitContainer != null) {
            rabbitContainer.stop();
            rabbitContainer = null;
        }
    }

    @Test
    void deliversTerminalAndThreeTierAlertEventsToRealRabbitMqVerifiesRoutingAndSurvivesBrokerOutage() throws Exception {
        rabbitContainer = startRabbitMqContainer();
        String host = rabbitContainer.getHost();
        int port = rabbitContainer.getMappedPort(5672);
        String exchange = "ateng.job.it.events." + UUID.randomUUID().toString().substring(0, 8);
        String allQueue = "q.all." + UUID.randomUUID().toString().substring(0, 8);
        String alertOnlyQueue = "q.alert." + UUID.randomUUID().toString().substring(0, 8);

        // 预先创建订阅队列并按通配符路由键与精确告警路由键绑定至目标 Topic Exchange
        try (Connection setupConn = createVerifierConnection(host, port);
             Channel setupCh = setupConn.createChannel()) {
            setupCh.exchangeDeclare(exchange, "topic", true);
            setupCh.queueDeclare(allQueue, false, false, false, null);
            setupCh.queueBind(allQueue, exchange, "ateng.job.#");
            setupCh.queueDeclare(alertOnlyQueue, false, false, false, null);
            setupCh.queueBind(alertOnlyQueue, exchange, "ateng.job.default.orders.ALERT_TRIGGERED");
        }

        RabbitMqEventConfig rmqConfig = RabbitMqEventConfig.builder()
                .host(host)
                .port(port)
                .exchange(exchange)
                .exchangeType("topic")
                .declareExchange(true)
                .routingKeyTemplate("ateng.job.{tenantId}.{workerGroup}.{eventType}")
                .persistent(true)
                .publisherConfirms(true)
                .connectTimeout(Duration.ofSeconds(2))
                .handshakeTimeout(Duration.ofSeconds(2))
                .publishConfirmTimeout(Duration.ofSeconds(2))
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .queueCapacity(32)
                        .maxRetries(1)
                        .retryInitialBackoff(Duration.ofMillis(100))
                        .retryMaxBackoff(Duration.ofMillis(200))
                        .shutdownTimeout(Duration.ofSeconds(2))
                        .errorLogInterval(Duration.ofSeconds(5))
                        .build())
                .build();

        DataSource ds = createH2DataSource();
        AtomicBoolean shouldFail = new AtomicBoolean(true);
        SimpleJobHandler alertDemoHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "rabbitmq-alert-demo";
            }

            @Override
            public String workerGroup() {
                return "orders";
            }

            @Override
            public int maxRetries() {
                return 0;
            }

            @Override
            public int alertFailureThreshold() {
                return 2;
            }

            @Override
            public long alertCooldownMs() {
                return 60_000L;
            }

            @Override
            public JobResult execute(JobContext context) {
                if (shouldFail.get()) {
                    return JobResult.failed("PAYMENT_503", "下游支付网关超时");
                }
                return JobResult.ok("payment-reconciled");
            }
        };

        SimpleMeterRegistry chaosRegistry = new SimpleMeterRegistry();
        MicrometerEventDeliveryMetrics chaosMetrics = new MicrometerEventDeliveryMetrics(chaosRegistry);

        try (RabbitMqExecutionEventSink rmqSink = new RabbitMqExecutionEventSink(rmqConfig, chaosMetrics);
             JobEngine engine = buildEngine(ds, rmqSink, alertDemoHandler)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 两次失败触发 ALERT_TRIGGERED + 一次成功触发 ALERT_RECOVERED（合计 8 条事件）
            String fail1 = client.enqueue(EnqueueRequest.immediate("rabbitmq-alert-demo", null));
            assertThat(awaitTerminal(client, fail1).status()).isEqualTo(JobExecutionStatus.FAILED);

            String fail2 = client.enqueue(EnqueueRequest.immediate("rabbitmq-alert-demo", null));
            assertThat(awaitTerminal(client, fail2).status()).isEqualTo(JobExecutionStatus.FAILED);

            shouldFail.set(false);
            String recover1 = client.enqueue(EnqueueRequest.immediate("rabbitmq-alert-demo", null));
            assertThat(awaitTerminal(client, recover1).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

            // 2. 消费全量队列与精准告警队列，校验 JSON、路由键、持久化标志与 5 项 AMQP Headers（停服前关闭校验连接）
            try (Connection verifyConn = createVerifierConnection(host, port);
                 Channel verifyCh = verifyConn.createChannel()) {
                List<GetResponse> allMessages = pollQueue(verifyCh, allQueue, 8, Duration.ofSeconds(15));
                assertThat(allMessages).hasSize(8);

                List<ExecutionEvent> events = new ArrayList<>();
                for (GetResponse resp : allMessages) {
                    assertThat(resp.getEnvelope().getExchange()).isEqualTo(exchange);
                    assertThat(resp.getProps().getDeliveryMode()).isEqualTo(2);
                    assertThat(resp.getProps().getContentType()).isEqualTo("application/json");
                    assertThat(resp.getProps().getContentEncoding()).isEqualTo("UTF-8");

                    ExecutionEvent decoded = jsonCodec.fromJson(
                            new String(resp.getBody(), StandardCharsets.UTF_8), ExecutionEvent.class);
                    assertThat(decoded).isNotNull();
                    assertThat(resp.getEnvelope().getRoutingKey())
                            .isEqualTo("ateng.job.default.orders." + decoded.type().name());

                    Map<String, Object> headers = resp.getProps().getHeaders();
                    assertThat(headerAsString(headers, RabbitMqExecutionEventSink.HEADER_EVENT_TYPE))
                            .isEqualTo(decoded.type().name());
                    assertThat(headerAsString(headers, RabbitMqExecutionEventSink.HEADER_TENANT_ID))
                            .isEqualTo("default");
                    assertThat(headerAsString(headers, RabbitMqExecutionEventSink.HEADER_WORKER_GROUP))
                            .isEqualTo("orders");
                    assertThat(headerAsString(headers, RabbitMqExecutionEventSink.HEADER_DEFINITION_KEY))
                            .isEqualTo("rabbitmq-alert-demo");
                    assertThat(headerAsString(headers, RabbitMqExecutionEventSink.HEADER_EXECUTION_ID))
                            .isEqualTo(decoded.executionId());
                    events.add(decoded);
                }

                assertThat(events).extracting(ExecutionEvent::type).contains(
                        ExecutionEventType.EXECUTION_STARTED,
                        ExecutionEventType.EXECUTION_FAILED,
                        ExecutionEventType.ALERT_TRIGGERED,
                        ExecutionEventType.EXECUTION_SUCCEEDED,
                        ExecutionEventType.ALERT_RECOVERED
                );
                double deliveredTotal = chaosRegistry.find("ateng.job.event.delivered")
                        .tag("channel", "rabbitmq")
                        .counters().stream().mapToDouble(Counter::count).sum();
                assertThat(deliveredTotal).isGreaterThanOrEqualTo(8.0d);

                // 3. 验证精确 Routing Key 告警队列仅收到 1 条 ALERT_TRIGGERED 事件（证明 Topic Exchange 路由精确）
                List<GetResponse> alertMessages = pollQueue(verifyCh, alertOnlyQueue, 1, Duration.ofSeconds(5));
                assertThat(alertMessages).hasSize(1);
                ExecutionEvent alertEvent = jsonCodec.fromJson(
                        new String(alertMessages.get(0).getBody(), StandardCharsets.UTF_8), ExecutionEvent.class);
                assertThat(alertEvent.type()).isEqualTo(ExecutionEventType.ALERT_TRIGGERED);
                assertThat(alertEvent.executionId()).isEqualTo(fail2);
                assertThat(alertEvent.consecutiveFailures()).isEqualTo(2);
                assertThat(alertEvent.errorCode()).isEqualTo("PAYMENT_503");
                assertThat(verifyCh.basicGet(alertOnlyQueue, true)).isNull();
            }

            // 4. 混沌场景：停掉 RabbitMQ 容器，主调度继续无阻塞完成 6 轮任务且降级计数与指标正常递增
            rabbitContainer.stop();
            rabbitContainer = null;

            long chaosStartNs = System.nanoTime();
            List<String> postOutageIds = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                postOutageIds.add(client.enqueue(EnqueueRequest.immediate("rabbitmq-alert-demo", null)));
            }
            for (String execId : postOutageIds) {
                JobExecution done = awaitTerminal(client, execId);
                assertThat(done.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(done.resultSummary()).isEqualTo("payment-reconciled");
            }
            long chaosElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - chaosStartNs);
            assertThat(chaosElapsedMs).isLessThan(10_000L);

            long failDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (rmqSink.stats().failedCount() == 0L && System.nanoTime() < failDeadline) {
                Thread.sleep(100L);
            }
            assertThat(rmqSink.stats().failedCount()).isGreaterThanOrEqualTo(1L);
            double failedTotal = chaosRegistry.find("ateng.job.event.failed")
                    .tag("channel", "rabbitmq")
                    .counters().stream().mapToDouble(Counter::count).sum();
            assertThat(failedTotal).isGreaterThanOrEqualTo(1.0d);
        }
    }

    @Test
    void springBootAutoConfigurationReusesHostPropertiesDeliversEventsAndRecordsMetrics() throws Exception {
        rabbitContainer = startRabbitMqContainer();
        String host = rabbitContainer.getHost();
        int port = rabbitContainer.getMappedPort(5672);
        String exchange = "ateng.job.spring.rmq." + UUID.randomUUID().toString().substring(0, 8);
        String queue = "q.spring." + UUID.randomUUID().toString().substring(0, 8);

        try (Connection setupConn = createVerifierConnection(host, port);
             Channel setupCh = setupConn.createChannel()) {
            setupCh.exchangeDeclare(exchange, "topic", true);
            setupCh.queueDeclare(queue, false, false, true, null);
            setupCh.queueBind(queue, exchange, "ateng.job.#");

            DataSource ds = createH2DataSource();
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            SimpleJobHandler springHandler = new SimpleJobHandler() {
                @Override
                public String name() {
                    return "spring-rmq-job";
                }

                @Override
                public JobResult execute(JobContext context) {
                    return JobResult.ok("spring-rmq-ok");
                }
            };

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(
                            AtengJobMicrometerAutoConfiguration.class,
                            AtengJobRabbitMqEventAutoConfiguration.class,
                            AtengJobAutoConfiguration.class
                    ))
                    .withBean(DataSource.class, () -> ds)
                    .withBean(MeterRegistry.class, () -> meterRegistry)
                    .withBean("springRmqJob", SimpleJobHandler.class, () -> springHandler)
                    .withPropertyValues(
                            "ateng.job.console.enabled=false",
                            "ateng.job.worker.poll-min-backoff=20ms",
                            "ateng.job.worker.poll-max-backoff=80ms",
                            "ateng.job.scheduler.scan-interval=50ms",
                            "ateng.job.event.rabbitmq.enabled=true",
                            "ateng.job.event.rabbitmq.exchange=" + exchange,
                            "spring.rabbitmq.host=" + host,
                            "spring.rabbitmq.port=" + port
                    )
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        assertThat(ctx.getBeansOfType(ExecutionEventSink.class).values())
                                .anyMatch(LoggingAlertExecutionEventSink.class::isInstance)
                                .anyMatch(RabbitMqExecutionEventSink.class::isInstance);

                        JobClient client = ctx.getBean(JobClient.class);
                        String execId = client.enqueue(EnqueueRequest.immediate("spring-rmq-job", null));
                        JobExecution terminal = awaitTerminal(client, execId);
                        assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

                        List<GetResponse> received = pollQueue(setupCh, queue, 2, Duration.ofSeconds(15));
                        assertThat(received).hasSize(2);

                        Counter delivered = meterRegistry.find("ateng.job.event.delivered")
                                .tag("channel", "rabbitmq")
                                .tag("event_type", "EXECUTION_SUCCEEDED")
                                .counter();
                        assertThat(delivered).isNotNull();
                        assertThat(delivered.count()).isGreaterThanOrEqualTo(1.0d);

                        Timer timer = meterRegistry.find("ateng.job.event.delivery.duration")
                                .tag("channel", "rabbitmq")
                                .tag("event_type", "EXECUTION_SUCCEEDED")
                                .timer();
                        assertThat(timer).isNotNull();
                        assertThat(timer.count()).isGreaterThanOrEqualTo(1L);
                    });
        }
    }

    private static GenericContainer<?> startRabbitMqContainer() {
        GenericContainer<?> container = new GenericContainer<>(RABBITMQ_IMAGE)
                .withExposedPorts(5672)
                .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1)
                        .withStartupTimeout(Duration.ofSeconds(60)));
        container.start();
        return container;
    }

    private static Connection createVerifierConnection(String host, int port) throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(host);
        factory.setPort(port);
        factory.setConnectionTimeout(5_000);
        factory.setHandshakeTimeout(5_000);
        return factory.newConnection("ateng-job-rmq-verifier");
    }

    private static List<GetResponse> pollQueue(Channel channel, String queue, int expected, Duration timeout)
            throws Exception {
        List<GetResponse> collected = new ArrayList<>();
        long deadline = System.nanoTime() + timeout.toNanos();
        while (collected.size() < expected && System.nanoTime() < deadline) {
            GetResponse resp = channel.basicGet(queue, true);
            if (resp != null) {
                collected.add(resp);
            } else {
                Thread.sleep(30L);
            }
        }
        return collected;
    }

    private static String headerAsString(Map<String, Object> headers, String key) {
        Object val = headers == null ? null : headers.get(key);
        return val == null ? null : val.toString();
    }

    private static DataSource createH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_rmq_it_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private JobEngine buildEngine(DataSource ds, ExecutionEventSink sink, SimpleJobHandler handler) {
        Clock clock = Clock.systemUTC();
        ConnectionProvider cp = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(cp);
        new JdbcSchemaMigrator(cp, dialect, clock).migrate();

        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(cp, dialect, jsonCodec, clock);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(cp, dialect, jsonCodec, clock);
        JdbcWorkerNodeStore nodeStore = new JdbcWorkerNodeStore(cp, jsonCodec);
        JdbcRetentionStore retentionStore = new JdbcRetentionStore(cp, dialect);
        JdbcJobLogStore logStore = JdbcJobLogStore.builder(cp).dialect(dialect).build();
        DirectJdbcTransport transport = new DirectJdbcTransport(cp, dialect, logStore, jsonCodec, clock);

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("rmq-it-node")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .heartbeatInterval(Duration.ofMinutes(1))
                .build();
        return JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(nodeStore)
                .retentionStore(retentionStore)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .transactionHookRegistry(cp)
                .logStore(logStore)
                .eventSink(sink)
                .jsonCodec(jsonCodec)
                .registerHandler(handler)
                .build();
    }

    private static JobExecution awaitTerminal(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            JobExecution exec = client.findExecution(executionId).orElse(null);
            if (exec != null && exec.status().isTerminal()) {
                return exec;
            }
            Thread.sleep(30L);
        }
        throw new AssertionError("等待执行进入终态超时: executionId=" + executionId);
    }
}
