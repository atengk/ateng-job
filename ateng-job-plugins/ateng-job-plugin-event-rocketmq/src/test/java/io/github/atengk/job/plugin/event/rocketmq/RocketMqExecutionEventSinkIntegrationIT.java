package io.github.atengk.job.plugin.event.rocketmq;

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
import io.github.atengk.job.plugin.event.rocketmq.spring.AtengJobRocketMqEventAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerAutoConfiguration;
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
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.FilterExpressionType;
import org.apache.rocketmq.client.apis.consumer.SimpleConsumer;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝四（Apache RocketMQ 5.x 官方 Shaded 旁路事件插件）· 测试接缝 5（Testcontainers）
 * 真实 RocketMQ 5.x（NameServer + Broker + 嵌入式 Proxy）端到端与停服混沌测试（由 {@code -Ptestcontainers} 触发）。
 *
 * <p>完整覆盖真实 RocketMQ 5.x Proxy 验收标准：</p>
 * <ol>
 *   <li>单容器启动 NameServer + Broker + 5.x Proxy（{@code mqbroker --enable-proxy}），预建 {@code NORMAL} 主题，
 *       驱动 {@link JobEngine} 连续两次失败触发 {@code ALERT_TRIGGERED}、随后成功触发 {@code ALERT_RECOVERED}（共 8 条事件），
 *       通过真实 {@link SimpleConsumer} 消费校验全部 JSON 载荷、Tag 映射、消息 Key（{@code executionId}）与 5 项标准属性；</li>
 *   <li>停服混沌验证：运行中途强制停止 RocketMQ 容器后，主调度引擎继续零阻塞完成 6 轮任务执行，
 *       同时 {@link RocketMqExecutionEventSink} 准确记录失败计数且优雅关闭无挂起；</li>
 *   <li>Spring Boot 自动装配端到端：通过 {@code AtengJobRocketMqEventAutoConfiguration} 接入真实 5.x Proxy，
 *       验证与 {@code LoggingAlertExecutionEventSink} 并存聚合及 Micrometer 指标上报。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class RocketMqExecutionEventSinkIntegrationIT {

    private static final DockerImageName ROCKETMQ_IMAGE = DockerImageName.parse("apache/rocketmq:5.5.0");
    private static final int PROXY_GRPC_PORT = 8081;

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
    private GenericContainer<?> rocketMqContainer;

    @AfterEach
    void cleanupContainer() {
        if (rocketMqContainer != null) {
            rocketMqContainer.stop();
            rocketMqContainer = null;
        }
    }

    @Test
    void deliversTerminalAndThreeTierAlertEventsToRealRocketMq5ProxyAndSurvivesOutage() throws Exception {
        rocketMqContainer = startRocketMq5AllInOneContainer();
        String proxyEndpoints = rocketMqContainer.getHost() + ":" + rocketMqContainer.getMappedPort(PROXY_GRPC_PORT);
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String topic = "ateng-job-it-" + suffix;
        String consumerGroup = "ateng-job-it-cg-" + suffix;

        createNormalTopicAndConsumerGroup(rocketMqContainer, topic, consumerGroup);

        RocketMqEventConfig rmqConfig = RocketMqEventConfig.builder(proxyEndpoints)
                .topic(topic)
                .sslEnabled(false)
                .tagPrefix("ateng_")
                .tagMapping(ExecutionEventType.ALERT_TRIGGERED, "ateng_alert_fire")
                .requestTimeout(Duration.ofSeconds(4))
                .sendTimeout(Duration.ofSeconds(4))
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .queueCapacity(32)
                        .maxRetries(1)
                        .retryInitialBackoff(Duration.ofMillis(100))
                        .retryMaxBackoff(Duration.ofMillis(250))
                        .shutdownTimeout(Duration.ofSeconds(2))
                        .errorLogInterval(Duration.ofSeconds(5))
                        .build())
                .build();

        DataSource ds = createH2DataSource();
        AtomicBoolean shouldFail = new AtomicBoolean(true);
        SimpleJobHandler alertDemoHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "rocketmq-alert-demo";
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
                    return JobResult.failed("STOCK_503", "库存服务不可用");
                }
                return JobResult.ok("stock-synced");
            }
        };

        var failedMetricCounter = new java.util.concurrent.atomic.AtomicLong();
        var deliveredMetricCounter = new java.util.concurrent.atomic.AtomicLong();
        io.github.atengk.job.core.event.EventDeliveryMetrics recordingMetrics =
                new io.github.atengk.job.core.event.EventDeliveryMetrics() {
                    @Override
                    public void onDelivered(String channel, ExecutionEventType eventType, long durationMs) {
                        deliveredMetricCounter.incrementAndGet();
                    }

                    @Override
                    public void onFailed(String channel, ExecutionEventType eventType, String reason) {
                        failedMetricCounter.incrementAndGet();
                    }
                };

        try (RocketMqExecutionEventSink rmqSink = new RocketMqExecutionEventSink(rmqConfig, recordingMetrics);
             JobEngine engine = buildEngine(ds, rmqSink, alertDemoHandler)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 两次失败触发 ALERT_TRIGGERED + 一次成功触发 ALERT_RECOVERED（合计 8 条事件）
            try (SimpleConsumer consumer = createSimpleConsumer(proxyEndpoints, topic, consumerGroup)) {
                String fail1 = client.enqueue(EnqueueRequest.immediate("rocketmq-alert-demo", null));
                assertThat(awaitTerminal(client, fail1).status()).isEqualTo(JobExecutionStatus.FAILED);

                String fail2 = client.enqueue(EnqueueRequest.immediate("rocketmq-alert-demo", null));
                assertThat(awaitTerminal(client, fail2).status()).isEqualTo(JobExecutionStatus.FAILED);

                shouldFail.set(false);
                String recover1 = client.enqueue(EnqueueRequest.immediate("rocketmq-alert-demo", null));
                assertThat(awaitTerminal(client, recover1).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

                // 2. 使用官方 5.x SimpleConsumer 拉取并校验全部 8 条事件、Tag 映射、Key 与 5 项标准属性
                List<MessageView> received = receiveMessages(consumer, 8, Duration.ofSeconds(30));
                assertThat(received).hasSize(8);

                List<ExecutionEvent> events = new ArrayList<>();
                for (MessageView view : received) {
                    assertThat(view.getTopic()).isEqualTo(topic);
                    ExecutionEvent decoded = jsonCodec.fromJson(readBodyUtf8(view.getBody()), ExecutionEvent.class);
                    assertThat(decoded).isNotNull();
                    assertThat(view.getKeys()).contains(decoded.executionId());

                    String expectedTag = decoded.type() == ExecutionEventType.ALERT_TRIGGERED
                            ? "ateng_alert_fire"
                            : "ateng_" + decoded.type().name();
                    assertThat(view.getTag()).contains(expectedTag);

                    assertThat(view.getProperties())
                            .containsEntry(RocketMqExecutionEventSink.PROPERTY_EVENT_TYPE, decoded.type().name())
                            .containsEntry(RocketMqExecutionEventSink.PROPERTY_TENANT_ID, "default")
                            .containsEntry(RocketMqExecutionEventSink.PROPERTY_WORKER_GROUP, "default")
                            .containsEntry(RocketMqExecutionEventSink.PROPERTY_DEFINITION_KEY, "rocketmq-alert-demo")
                            .containsEntry(RocketMqExecutionEventSink.PROPERTY_EXECUTION_ID, decoded.executionId());
                    events.add(decoded);
                }

                assertThat(events).extracting(ExecutionEvent::type).contains(
                        ExecutionEventType.EXECUTION_STARTED,
                        ExecutionEventType.EXECUTION_FAILED,
                        ExecutionEventType.ALERT_TRIGGERED,
                        ExecutionEventType.EXECUTION_SUCCEEDED,
                        ExecutionEventType.ALERT_RECOVERED
                );
                assertThat(deliveredMetricCounter.get()).isGreaterThanOrEqualTo(8L);

                ExecutionEvent triggered = events.stream()
                        .filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED)
                        .findFirst()
                        .orElseThrow();
                assertThat(triggered.executionId()).isEqualTo(fail2);
                assertThat(triggered.consecutiveFailures()).isEqualTo(2);
                assertThat(triggered.errorCode()).isEqualTo("STOCK_503");
            }

            // 3. 混沌场景：强制停掉 RocketMQ 5.x 容器，验证主调度零阻塞完成任务且降级计数与指标正常递增
            rocketMqContainer.stop();
            rocketMqContainer = null;

            long chaosStartNs = System.nanoTime();
            List<String> postOutageIds = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                postOutageIds.add(client.enqueue(EnqueueRequest.immediate("rocketmq-alert-demo", null)));
            }
            for (String execId : postOutageIds) {
                JobExecution done = awaitTerminal(client, execId);
                assertThat(done.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(done.resultSummary()).isEqualTo("stock-synced");
            }
            long chaosElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - chaosStartNs);
            assertThat(chaosElapsedMs).isLessThan(10_000L);

            long failDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (rmqSink.stats().failedCount() == 0L && System.nanoTime() < failDeadline) {
                Thread.sleep(100L);
            }
            assertThat(rmqSink.stats().failedCount()).isGreaterThanOrEqualTo(1L);
            assertThat(failedMetricCounter.get()).isGreaterThanOrEqualTo(1L);
        }
    }

    @Test
    void springBootAutoConfigurationDeliversToRealRocketMq5ProxyAndRecordsMetrics() throws Exception {
        rocketMqContainer = startRocketMq5AllInOneContainer();
        String proxyEndpoints = rocketMqContainer.getHost() + ":" + rocketMqContainer.getMappedPort(PROXY_GRPC_PORT);
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String topic = "ateng-job-sp-" + suffix;
        String consumerGroup = "ateng-job-sp-cg-" + suffix;

        createNormalTopicAndConsumerGroup(rocketMqContainer, topic, consumerGroup);

        DataSource ds = createH2DataSource();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        SimpleJobHandler springHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "spring-rmq5-job";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok("spring-rmq5-ok");
            }
        };

        try (SimpleConsumer consumer = createSimpleConsumer(proxyEndpoints, topic, consumerGroup)) {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(
                            AtengJobMicrometerAutoConfiguration.class,
                            AtengJobRocketMqEventAutoConfiguration.class,
                            AtengJobAutoConfiguration.class
                    ))
                    .withBean(DataSource.class, () -> ds)
                    .withBean(MeterRegistry.class, () -> meterRegistry)
                    .withBean("springRmq5Job", SimpleJobHandler.class, () -> springHandler)
                    .withPropertyValues(
                            "ateng.job.console.enabled=false",
                            "ateng.job.worker.poll-min-backoff=20ms",
                            "ateng.job.worker.poll-max-backoff=80ms",
                            "ateng.job.scheduler.scan-interval=50ms",
                            "ateng.job.event.rocketmq.enabled=true",
                            "ateng.job.event.rocketmq.endpoints=" + proxyEndpoints,
                            "ateng.job.event.rocketmq.topic=" + topic
                    )
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        assertThat(ctx.getBeansOfType(ExecutionEventSink.class).values())
                                .anyMatch(LoggingAlertExecutionEventSink.class::isInstance)
                                .anyMatch(RocketMqExecutionEventSink.class::isInstance);

                        JobClient client = ctx.getBean(JobClient.class);
                        String execId = client.enqueue(EnqueueRequest.immediate("spring-rmq5-job", null));
                        JobExecution terminal = awaitTerminal(client, execId);
                        assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

                        List<MessageView> received = receiveMessages(consumer, 2, Duration.ofSeconds(25));
                        assertThat(received).hasSize(2);

                        Counter delivered = meterRegistry.find("ateng.job.event.delivered")
                                .tag("channel", "rocketmq")
                                .tag("event_type", "EXECUTION_SUCCEEDED")
                                .counter();
                        assertThat(delivered).isNotNull();
                        assertThat(delivered.count()).isGreaterThanOrEqualTo(1.0d);

                        Timer timer = meterRegistry.find("ateng.job.event.delivery.duration")
                                .tag("channel", "rocketmq")
                                .tag("event_type", "EXECUTION_SUCCEEDED")
                                .timer();
                        assertThat(timer).isNotNull();
                        assertThat(timer.count()).isGreaterThanOrEqualTo(1L);
                    });
        }
    }

    /**
     * 在单容器内顺序拉起 RocketMQ 5.x NameServer + Broker + 独立 Proxy（Cluster 模式），
     * 开启 {@code useEndpointPortFromRequest=true} 使 Proxy 在随机 Docker 端口映射下向客户端准确回传宿主机映射地址，
     * 并通过 {@code HEAP_OPTS} 与小尺寸 CommitLog 严格收敛内存/磁盘占用以适配本地与 CI 运行器。
     */
    private static GenericContainer<?> startRocketMq5AllInOneContainer() {
        String bootScript = """
                set -eu
                cat > /tmp/broker.conf <<'EOF'
                brokerClusterName = DefaultCluster
                brokerName = broker-a
                brokerId = 0
                deleteWhen = 04
                fileReservedTime = 48
                brokerRole = ASYNC_MASTER
                flushDiskType = ASYNC_FLUSH
                namesrvAddr = 127.0.0.1:9876
                brokerIP1 = 127.0.0.1
                registerNameServerPeriod = 1000
                mappedFileSizeCommitLog = 67108864
                mappedFileSizeConsumeQueue = 600000
                autoCreateTopicEnable = true
                autoCreateSubscriptionGroup = true
                EOF
                cat > /tmp/rmq-proxy.json <<'EOF'
                {
                  "rocketMQClusterName": "DefaultCluster",
                  "namesrvAddr": "127.0.0.1:9876",
                  "grpcServerPort": 8081,
                  "useEndpointPortFromRequest": true
                }
                EOF
                HEAP_OPTS="-Xms128m -Xmx256m -Xmn64m" ./mqnamesrv > /tmp/namesrv.log 2>&1 &
                for i in $(seq 1 60); do
                  if grep -q "The Name Server boot success" /tmp/namesrv.log 2>/dev/null; then
                    break
                  fi
                  sleep 0.5
                done
                HEAP_OPTS="-Xms256m -Xmx512m -Xmn128m -XX:MaxDirectMemorySize=256m" ./mqbroker -n 127.0.0.1:9876 -c /tmp/broker.conf > /tmp/broker.log 2>&1 &
                for i in $(seq 1 90); do
                  if grep -q "boot success" /tmp/broker.log 2>/dev/null; then
                    break
                  fi
                  sleep 0.5
                done
                for i in $(seq 1 60); do
                  if JAVA_OPT_EXT="-Xms64m -Xmx128m" ./mqadmin clusterList -n 127.0.0.1:9876 2>/dev/null | grep -q "broker-a"; then
                    break
                  fi
                  sleep 0.5
                done
                export HEAP_OPTS="-Xms128m -Xmx256m -Xmn64m"
                exec ./mqproxy -n 127.0.0.1:9876 -pc /tmp/rmq-proxy.json
                """;

        GenericContainer<?> container = new GenericContainer<>(ROCKETMQ_IMAGE)
                .withExposedPorts(PROXY_GRPC_PORT)
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sh", "-c", bootScript))
                .waitingFor(Wait.forLogMessage(".*rocketmq-proxy startup successfully.*", 1)
                        .withStartupTimeout(Duration.ofSeconds(120)));
        container.start();
        return container;
    }

    private static void createNormalTopicAndConsumerGroup(GenericContainer<?> container,
                                                          String topic,
                                                          String consumerGroup) throws Exception {
        // 等待 Broker 完成向 NameServer 注册后再建主题与消费组，避免 8081 端口先于 Broker 注册就绪
        long brokerReadyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        boolean brokerRegistered = false;
        while (System.nanoTime() < brokerReadyDeadline) {
            Container.ExecResult clusterRes = container.execInContainer(
                    "sh", "-c",
                    "JAVA_OPT_EXT='-Xms64m -Xmx128m' ./mqadmin clusterList -n 127.0.0.1:9876");
            if (clusterRes.getExitCode() == 0 && clusterRes.getStdout().contains("broker-a")) {
                brokerRegistered = true;
                break;
            }
            Thread.sleep(500L);
        }
        assertThat(brokerRegistered).as("等待 RocketMQ 5.x Broker 注册至 NameServer 超时").isTrue();

        Container.ExecResult topicRes = container.execInContainer(
                "sh", "-c",
                "JAVA_OPT_EXT='-Xms64m -Xmx128m' ./mqadmin updateTopic -n 127.0.0.1:9876 -c DefaultCluster -t "
                        + topic + " -a +message.type=NORMAL");
        assertThat(topicRes.getExitCode())
                .as("创建 RocketMQ 5.x NORMAL Topic 失败: stdout=%s stderr=%s",
                        topicRes.getStdout(), topicRes.getStderr())
                .isZero();

        Container.ExecResult groupRes = container.execInContainer(
                "sh", "-c",
                "JAVA_OPT_EXT='-Xms64m -Xmx128m' ./mqadmin updateSubGroup -n 127.0.0.1:9876 -c DefaultCluster -g "
                        + consumerGroup);
        assertThat(groupRes.getExitCode())
                .as("创建 RocketMQ 5.x 消费组失败: stdout=%s stderr=%s",
                        groupRes.getStdout(), groupRes.getStderr())
                .isZero();

        // 确认 NameServer 已发布该主题路由后再返回，消除 Proxy 首次 QueryRoute 瞬时 40402 竞态
        long routeReadyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        boolean routeReady = false;
        while (System.nanoTime() < routeReadyDeadline) {
            Container.ExecResult routeRes = container.execInContainer(
                    "sh", "-c",
                    "JAVA_OPT_EXT='-Xms64m -Xmx128m' ./mqadmin topicRoute -n 127.0.0.1:9876 -t " + topic);
            if (routeRes.getExitCode() == 0 && routeRes.getStdout().contains("broker-a")) {
                routeReady = true;
                break;
            }
            Thread.sleep(500L);
        }
        assertThat(routeReady).as("等待 RocketMQ 5.x Topic 路由传播至 NameServer 超时: %s", topic).isTrue();
    }

    private static SimpleConsumer createSimpleConsumer(String endpoints, String topic, String consumerGroup)
            throws Exception {
        ClientServiceProvider provider = ClientServiceProvider.loadService();
        ClientConfiguration config = ClientConfiguration.newBuilder()
                .setEndpoints(endpoints)
                .enableSsl(false)
                .setRequestTimeout(Duration.ofSeconds(5))
                .build();
        FilterExpression subAll = new FilterExpression("*", FilterExpressionType.TAG);
        return provider.newSimpleConsumerBuilder()
                .setClientConfiguration(config)
                .setConsumerGroup(consumerGroup)
                .setAwaitDuration(Duration.ofSeconds(3))
                .setSubscriptionExpressions(Collections.singletonMap(topic, subAll))
                .build();
    }

    private static List<MessageView> receiveMessages(SimpleConsumer consumer, int expected, Duration timeout)
            throws Exception {
        List<MessageView> collected = new ArrayList<>();
        long deadline = System.nanoTime() + timeout.toNanos();
        while (collected.size() < expected && System.nanoTime() < deadline) {
            List<MessageView> batch = consumer.receive(expected - collected.size(), Duration.ofSeconds(10));
            for (MessageView view : batch) {
                consumer.ack(view);
                collected.add(view);
            }
        }
        return collected;
    }

    private static String readBodyUtf8(ByteBuffer buffer) {
        ByteBuffer slice = buffer.asReadOnlyBuffer();
        byte[] bytes = new byte[slice.remaining()];
        slice.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static DataSource createH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_rmq5_it_" + UUID.randomUUID().toString().replace("-", "")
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
                .nodeId("rmq5-it-node")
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
