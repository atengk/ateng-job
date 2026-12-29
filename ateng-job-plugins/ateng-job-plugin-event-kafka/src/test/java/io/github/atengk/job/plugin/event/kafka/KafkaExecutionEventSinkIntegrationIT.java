package io.github.atengk.job.plugin.event.kafka;

import com.github.dockerjava.api.command.InspectContainerResponse;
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
import io.github.atengk.job.plugin.event.kafka.spring.AtengJobKafkaEventAutoConfiguration;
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
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝四（Apache Kafka 旁路事件插件）· 测试接缝 5（Testcontainers）真实 Kafka 4 KRaft 容器集成与混沌测试
 * （由 {@code -Ptestcontainers} 触发）。
 *
 * <p>完整覆盖真实 Kafka Broker 端到端验收标准：</p>
 * <ol>
 *   <li>{@link JobEngine} 执行成功/连续失败触发三阶防风暴告警（{@code ALERT_TRIGGERED}）与恢复（{@code ALERT_RECOVERED}），
 *       全部 8 条事件单向发布至目标 Kafka Topic，真实 {@link KafkaConsumer} 完整拉取并反序列化校验全部 13 字段、分区键与 5 个 Headers；</li>
 *   <li>故障混沌验证：运行中途强制停止 Kafka 容器后，主调度引擎继续正常受理并完成多轮任务执行（零异常、零阻塞），
 *       同时 {@link KafkaExecutionEventSink} 准确记录失败/降级计数且优雅关闭无挂起；</li>
 *   <li>Spring Boot 自动装配端到端：复用宿主 {@code spring.kafka.bootstrap-servers} 并通过 {@code AtengJobAutoConfiguration}
 *       的 {@code CompositeExecutionEventSink} 与默认告警日志 Sink 并存聚合，由真实 {@link JobEngine} 调度执行驱动投递并校验
 *       {@code Micrometer} 指标上报。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class KafkaExecutionEventSinkIntegrationIT {

    private static final DockerImageName KAFKA_IMAGE = DockerImageName.parse("apache/kafka:4.3.2");
    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
    private ApacheKafkaKraftContainer kafkaContainer;

    @AfterEach
    void cleanupContainer() {
        if (kafkaContainer != null) {
            kafkaContainer.stop();
            kafkaContainer = null;
        }
    }

    @Test
    void deliversTerminalAndThreeTierAlertEventsToRealKafkaAndSurvivesBrokerOutage() throws Exception {
        kafkaContainer = new ApacheKafkaKraftContainer(KAFKA_IMAGE);
        kafkaContainer.start();
        String bootstrapServers = kafkaContainer.bootstrapServers();
        String topic = "ateng.job.it.events." + UUID.randomUUID().toString().substring(0, 8);

        KafkaEventConfig kafkaConfig = KafkaEventConfig.builder(bootstrapServers)
                .topic(topic)
                .partitionKeyStrategy(KafkaPartitionKeyStrategy.DEFINITION_KEY)
                .acks("1")
                .sendTimeout(Duration.ofSeconds(3))
                .maxBlockMs(1_500L)
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .queueCapacity(32)
                        .maxRetries(1)
                        .retryInitialBackoff(Duration.ofMillis(100))
                        .retryMaxBackoff(Duration.ofMillis(300))
                        .shutdownTimeout(Duration.ofSeconds(2))
                        .errorLogInterval(Duration.ofSeconds(5))
                        .build())
                .build();

        DataSource ds = createH2DataSource();
        AtomicBoolean shouldFail = new AtomicBoolean(true);
        SimpleJobHandler alertDemoHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "kafka-alert-demo";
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
                    return JobResult.failed("ORDER_API_503", "下游订单服务超时");
                }
                return JobResult.ok("order-synced");
            }
        };

        try (KafkaExecutionEventSink kafkaSink = new KafkaExecutionEventSink(kafkaConfig);
             JobEngine engine = buildEngine(ds, kafkaSink, alertDemoHandler)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 连续两次失败触发三阶告警 ALERT_TRIGGERED，随后一次成功触发 ALERT_RECOVERED（共 8 条事件）
            String fail1 = client.enqueue(EnqueueRequest.immediate("kafka-alert-demo", null));
            assertThat(awaitTerminal(client, fail1).status()).isEqualTo(JobExecutionStatus.FAILED);

            String fail2 = client.enqueue(EnqueueRequest.immediate("kafka-alert-demo", null));
            assertThat(awaitTerminal(client, fail2).status()).isEqualTo(JobExecutionStatus.FAILED);

            shouldFail.set(false);
            String recover1 = client.enqueue(EnqueueRequest.immediate("kafka-alert-demo", null));
            assertThat(awaitTerminal(client, recover1).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

            // 2. 启动真实 KafkaConsumer 消费并反序列化校验全部 8 条事件、分区键与 5 个规范 Headers
            List<ConsumerRecord<String, String>> received = pollRecords(bootstrapServers, topic, 8, Duration.ofSeconds(25));
            assertThat(received).hasSize(8);

            List<ExecutionEvent> events = new ArrayList<>();
            for (ConsumerRecord<String, String> record : received) {
                assertThat(record.key()).isEqualTo("kafka-alert-demo");
                ExecutionEvent decoded = jsonCodec.fromJson(record.value(), ExecutionEvent.class);
                assertThat(decoded).isNotNull();
                assertThat(decoded.tenantId()).isEqualTo("default");
                assertThat(decoded.definitionKey()).isEqualTo("kafka-alert-demo");
                assertThat(decoded.workerGroup()).isEqualTo("default");
                assertThat(decoded.handlerName()).isEqualTo("kafka-alert-demo");
                assertThat(decoded.attempt()).isEqualTo(1);
                assertThat(decoded.occurredAt()).isPositive();
                assertThat(headerValue(record, KafkaExecutionEventSink.HEADER_EVENT_TYPE))
                        .isEqualTo(decoded.type().name());
                assertThat(headerValue(record, KafkaExecutionEventSink.HEADER_TENANT_ID))
                        .isEqualTo("default");
                assertThat(headerValue(record, KafkaExecutionEventSink.HEADER_WORKER_GROUP))
                        .isEqualTo("default");
                assertThat(headerValue(record, KafkaExecutionEventSink.HEADER_DEFINITION_KEY))
                        .isEqualTo("kafka-alert-demo");
                assertThat(headerValue(record, KafkaExecutionEventSink.HEADER_EXECUTION_ID))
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
            ExecutionEvent triggered = events.stream()
                    .filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED)
                    .findFirst()
                    .orElseThrow();
            assertThat(triggered.executionId()).isEqualTo(fail2);
            assertThat(triggered.consecutiveFailures()).isEqualTo(2);
            assertThat(triggered.suppressedAlertCount()).isZero();
            assertThat(triggered.errorCode()).isEqualTo("ORDER_API_503");
            assertThat(triggered.errorMessage()).isEqualTo("下游订单服务超时");

            ExecutionEvent succeeded = events.stream()
                    .filter(e -> e.type() == ExecutionEventType.EXECUTION_SUCCEEDED)
                    .findFirst()
                    .orElseThrow();
            assertThat(succeeded.executionId()).isEqualTo(recover1);
            assertThat(succeeded.summary()).isEqualTo("order-synced");

            ExecutionEvent recovered = events.stream()
                    .filter(e -> e.type() == ExecutionEventType.ALERT_RECOVERED)
                    .findFirst()
                    .orElseThrow();
            assertThat(recovered.executionId()).isEqualTo(recover1);
            assertThat(recovered.consecutiveFailures()).isEqualTo(2);
            assertThat(recovered.summary()).contains("恢复成功");

            // 3. 混沌场景：强制停掉 Kafka 容器，验证主调度引擎继续零影响完成任务且旁路通道优雅降级不阻塞
            kafkaContainer.stop();
            kafkaContainer = null;

            long chaosStartNanos = System.nanoTime();
            List<String> postOutageIds = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                postOutageIds.add(client.enqueue(EnqueueRequest.immediate("kafka-alert-demo", null)));
            }
            for (String execId : postOutageIds) {
                JobExecution done = awaitTerminal(client, execId);
                assertThat(done.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(done.resultSummary()).isEqualTo("order-synced");
            }
            long chaosElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - chaosStartNanos);
            assertThat(chaosElapsedMs).isLessThan(10_000L);

            long failDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (kafkaSink.stats().failedCount() == 0L && System.nanoTime() < failDeadline) {
                Thread.sleep(100L);
            }
            assertThat(kafkaSink.stats().failedCount()).isGreaterThanOrEqualTo(1L);
        }
    }

    @Test
    void springBootAutoConfigurationReusesHostKafkaPropertiesAndDeliversThroughJobEngineCompositeSink() throws Exception {
        kafkaContainer = new ApacheKafkaKraftContainer(KAFKA_IMAGE);
        kafkaContainer.start();
        String bootstrapServers = kafkaContainer.bootstrapServers();
        String topic = "ateng.job.it.spring." + UUID.randomUUID().toString().substring(0, 8);
        DataSource ds = createH2DataSource();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        AtengJobMicrometerAutoConfiguration.class,
                        AtengJobKafkaEventAutoConfiguration.class,
                        AtengJobAutoConfiguration.class
                ))
                .withBean(DataSource.class, () -> ds)
                .withBean(MeterRegistry.class, () -> meterRegistry)
                .withBean(SimpleJobHandler.class, () -> new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "spring-kafka-demo";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok("spring-ok");
                    }
                })
                .withPropertyValues(
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=true",
                        "ateng.job.console.enabled=false",
                        "ateng.job.worker.poll-min-backoff=20ms",
                        "ateng.job.worker.poll-max-backoff=50ms",
                        "ateng.job.event.kafka.enabled=true",
                        "ateng.job.event.kafka.topic=" + topic,
                        "ateng.job.event.kafka.included-events=EXECUTION_SUCCEEDED",
                        "spring.kafka.bootstrap-servers=" + bootstrapServers
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBeansOfType(ExecutionEventSink.class).values())
                            .anyMatch(LoggingAlertExecutionEventSink.class::isInstance)
                            .anyMatch(KafkaExecutionEventSink.class::isInstance);

                    // 通过真实 JobEngine 执行任务，验证 AtengJobAutoConfiguration 聚合装配端到端投递至 Kafka
                    JobEngine engine = ctx.getBean(JobEngine.class);
                    String execId = engine.client().enqueue(EnqueueRequest.immediate("spring-kafka-demo", null));
                    assertThat(awaitTerminal(engine.client(), execId).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

                    List<ConsumerRecord<String, String>> records =
                            pollRecords(bootstrapServers, topic, 1, Duration.ofSeconds(15));
                    assertThat(records).hasSize(1);
                    ExecutionEvent decoded = jsonCodec.fromJson(records.get(0).value(), ExecutionEvent.class);
                    assertThat(decoded.type()).isEqualTo(ExecutionEventType.EXECUTION_SUCCEEDED);
                    assertThat(decoded.executionId()).isEqualTo(execId);
                    assertThat(decoded.definitionKey()).isEqualTo("spring-kafka-demo");
                    assertThat(decoded.summary()).isEqualTo("spring-ok");
                    assertThat(meterRegistry.find("ateng.job.event.delivered")
                            .tag("channel", "kafka")
                            .tag("event_type", "EXECUTION_SUCCEEDED")
                            .counter().count()).isEqualTo(1.0d);
                });
    }

    private List<ConsumerRecord<String, String>> pollRecords(String bootstrapServers,
                                                             String topic,
                                                             int expectedMinCount,
                                                             Duration timeout) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "it-consumer-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "true");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());

        List<ConsumerRecord<String, String>> collected = new ArrayList<>();
        long deadline = System.nanoTime() + timeout.toNanos();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            while (collected.size() < expectedMinCount && System.nanoTime() < deadline) {
                ConsumerRecords<String, String> batch = consumer.poll(Duration.ofMillis(300));
                for (ConsumerRecord<String, String> record : batch) {
                    collected.add(record);
                }
            }
        }
        return collected;
    }

    private JobEngine buildEngine(DataSource ds, KafkaExecutionEventSink kafkaSink, SimpleJobHandler handler) {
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

        JobEngineConfig engineConfig = JobEngineConfig.builder()
                .nodeId("kafka-it-node")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .heartbeatInterval(Duration.ofMinutes(1))
                .build();

        return JobEngine.builder()
                .clock(clock)
                .config(engineConfig)
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(nodeStore)
                .retentionStore(retentionStore)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .transactionHookRegistry(cp)
                .logStore(logStore)
                .eventSink(kafkaSink)
                .jsonCodec(jsonCodec)
                .registerHandler(handler)
                .build();
    }

    private static DataSource createH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_kafka_it_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static JobExecution awaitTerminal(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            JobExecution exec = client.findExecution(executionId).orElse(null);
            if (exec != null && exec.status().isTerminal()) {
                return exec;
            }
            Thread.sleep(25L);
        }
        throw new AssertionError("等待执行实例终态超时: " + executionId);
    }

    private static String headerValue(ConsumerRecord<String, String> record, String key) {
        Header header = record.headers().lastHeader(key);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    /**
     * 基于官方 {@code apache/kafka} 4.x KRaft 镜像的轻量 Testcontainers 封装（零额外 {@code testcontainers:kafka} 依赖）。
     *
     * <p>通过两阶段启动脚本在拿到宿主机随机映射端口后动态注入 {@code KAFKA_ADVERTISED_LISTENERS}，
     * 避免硬编码宿主机端口冲突，兼容本地 Docker 与 GitHub Actions CI。</p>
     */
    private static final class ApacheKafkaKraftContainer extends GenericContainer<ApacheKafkaKraftContainer> {

        private static final int KAFKA_PORT = 9092;
        private static final String STARTUP_SCRIPT = "/tmp/ateng_kafka_start.sh";

        private ApacheKafkaKraftContainer(DockerImageName imageName) {
            super(imageName);
            withExposedPorts(KAFKA_PORT);
            withEnv("CLUSTER_ID", "4L6g3nShT-eMCtK--X86sw");
            withEnv("KAFKA_NODE_ID", "1");
            withEnv("KAFKA_PROCESS_ROLES", "broker,controller");
            withEnv("KAFKA_LISTENERS", "PLAINTEXT://0.0.0.0:9092,CONTROLLER://0.0.0.0:9094");
            withEnv("KAFKA_LISTENER_SECURITY_PROTOCOL_MAP", "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT");
            withEnv("KAFKA_CONTROLLER_QUORUM_VOTERS", "1@localhost:9094");
            withEnv("KAFKA_CONTROLLER_LISTENER_NAMES", "CONTROLLER");
            withEnv("KAFKA_INTER_BROKER_LISTENER_NAME", "PLAINTEXT");
            withEnv("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1");
            withEnv("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "1");
            withEnv("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "1");
            withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0");
            withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "true");
            withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint(
                    "sh", "-c", "while [ ! -f " + STARTUP_SCRIPT + " ]; do sleep 0.1; done; exec sh " + STARTUP_SCRIPT
            ));
            waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1)
                    .withStartupTimeout(Duration.ofSeconds(90)));
        }

        @Override
        protected void containerIsStarting(InspectContainerResponse containerInfo) {
            String advertised = "PLAINTEXT://" + getHost() + ":" + getMappedPort(KAFKA_PORT);
            String script = "#!/bin/sh\n"
                    + "export KAFKA_ADVERTISED_LISTENERS=" + advertised + "\n"
                    + "exec /etc/kafka/docker/run\n";
            copyFileToContainer(Transferable.of(script, 0777), STARTUP_SCRIPT);
        }

        String bootstrapServers() {
            return getHost() + ":" + getMappedPort(KAFKA_PORT);
        }
    }
}
