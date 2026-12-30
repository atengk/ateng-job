package io.github.atengk.job.server;

import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LoggingAlertExecutionEventSink;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.store.RetentionStore;
import io.github.atengk.job.plugin.event.kafka.KafkaExecutionEventSink;
import io.github.atengk.job.plugin.event.rabbitmq.RabbitMqExecutionEventSink;
import io.github.atengk.job.plugin.event.rocketmq.RocketMqExecutionEventSink;
import io.github.atengk.job.plugin.event.webhook.WebhookExecutionEventSink;
import io.github.atengk.job.plugin.log.loki.LokiJobLogStore;
import io.github.atengk.job.plugin.log.s3.S3ArchivingRetentionStore;
import io.github.atengk.job.plugin.log.s3.S3JobLogStore;
import io.github.atengk.job.plugin.wakeup.redis.RedisScheduleWakeupNotifier;
import io.github.atengk.job.server.worker.AuthenticatedWorker;
import io.github.atengk.job.server.worker.WorkerMachineAuthenticator;
import io.github.atengk.job.server.worker.WorkerRequestException;
import io.github.atengk.job.server.worker.WorkerTransportService;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.transport.http.protocol.WorkerHmacSigner;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.actuate.health.Health;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code ateng-job-server} 全量内置 M2 插件（接缝一跨库传输、接缝二 Redis 唤醒、接缝三 Loki/S3 日志、
 * 接缝四 4 类旁路事件与内置 {@code HttpJob}）按需装配、默认全关与冲突守卫集成测试：
 * <ol>
 *   <li>零外部中间件默认启动时，全部 M2 插件（含 {@code /internal/worker/*}）均处于关闭态且就绪探针为 {@code UP}；</li>
 *   <li>通过标准 {@code ATENG_JOB_*} 环境变量一键组合开启跨库传输 + Redis 唤醒 + Loki 日志 + 4 类旁路事件 + HttpJob，
 *       确认全部 Bean 零冲突同时装配并在就绪探针明细准确上报；</li>
 *   <li>切换 S3/MinIO 热缓冷归日志 + 旁路事件，确认 {@link S3JobLogStore}、{@link S3ArchivingRetentionStore}
 *       协同装配且健康明细准确标识 {@code s3-archive}（零 JVM Lambda 合成类名泄漏）；</li>
 *   <li>验证 RabbitMQ 仅配置内嵌凭据的 URI 时不被空串占位符静默覆盖；</li>
 *   <li>同时开启互斥的 Loki 与 S3 日志存储插件时启动期快速失败，杜绝依赖类路径顺序的静默覆盖。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class ServerBuiltInPluginsIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void allBuiltInMiddlewarePluginsIncludingWorkerTransportAreDisabledByDefault() throws Exception {
        String dbUrl = "jdbc:h2:mem:server_plugins_default_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.retention.enabled=false"
        )) {
            assertThat(ctx.getBean(ScheduleWakeupNotifier.class)).isInstanceOf(InMemoryScheduleWakeupNotifier.class);
            assertThat(ctx.getBean(JobLogStore.class)).isInstanceOf(JdbcJobLogStore.class);
            assertThat(ctx.getBean(RetentionStore.class)).isInstanceOf(JdbcRetentionStore.class);
            assertThat(ctx.getBeansOfType(HttpJobHandler.class)).isEmpty();
            assertThat(ctx.getBeansOfType(WorkerTransportService.class)).isEmpty();

            // 确认默认启动时未挂载 /internal/worker/*，防止 M1 零改动升级后裸露免鉴权机器端点
            int port = Integer.parseInt(ctx.getBean(Environment.class).getRequiredProperty("local.server.port"));
            HttpResponse<String> claimResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/internal/worker/claim"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(claimResp.statusCode()).isEqualTo(404);

            Map<String, ExecutionEventSink> sinks = ctx.getBeansOfType(ExecutionEventSink.class);
            assertThat(sinks.values())
                    .hasSize(1)
                    .allSatisfy(sink -> assertThat(sink).isInstanceOf(LoggingAlertExecutionEventSink.class));

            Map<String, Object> plugins = extractPlugins(ctx);
            assertThat(plugins.get("wakeup")).isEqualTo("in-memory");
            assertThat(plugins.get("logStore")).isEqualTo("jdbc");
            assertThat(plugins.get("workerTransport")).isEqualTo(false);
            assertThat(plugins.get("httpJob")).isEqualTo(false);
        }
    }

    @Test
    void activatesWorkerTransportRedisLokiAllFourEventPluginsAndHttpJobTogetherWithoutConflict() {
        String dbUrl = "jdbc:h2:mem:server_plugins_loki_combo_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.retention.enabled=false",
                // 接缝一：跨库 /internal/worker/* 长轮询传输与独立机器鉴权
                "--ATENG_JOB_SERVER_WORKER_TRANSPORT_ENABLED=true",
                "--ATENG_JOB_SERVER_WORKER_AUTH_MODE=HMAC_SHA256",
                "--ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GLOBAL_SECRET=YOUR_COMBO_WORKER_HMAC_SECRET_32",
                // 接缝二：Redis 无状态唤醒（不可达端口下静默退避降级，不阻断启动）
                "--ATENG_JOB_WAKEUP_REDIS_ENABLED=true",
                "--ATENG_JOB_WAKEUP_REDIS_URI=redis://127.0.0.1:1/0",
                "--ATENG_JOB_WAKEUP_REDIS_CONNECT_TIMEOUT=100ms",
                "--ATENG_JOB_WAKEUP_REDIS_SHUTDOWN_QUIET_PERIOD=0ms",
                "--ATENG_JOB_WAKEUP_REDIS_SHUTDOWN_TIMEOUT=200ms",
                // 接缝三：Grafana Loki 3.0+ 日志插件
                "--ATENG_JOB_LOG_LOKI_ENABLED=true",
                "--ATENG_JOB_LOG_LOKI_ENDPOINT=http://127.0.0.1:3100",
                "--ATENG_JOB_LOG_LOKI_SERVICE_LABEL=ateng-job-server-it",
                // 接缝四：全部 4 类旁路事件插件同时开启
                "--ATENG_JOB_EVENT_WEBHOOK_ENABLED=true",
                "--ATENG_JOB_EVENT_WEBHOOK_URL=https://hooks.example.com/ateng-job",
                "--ATENG_JOB_EVENT_WEBHOOK_SIGNING_SECRET=YOUR_WEBHOOK_TEST_SECRET_123456",
                "--ATENG_JOB_EVENT_KAFKA_ENABLED=true",
                "--ATENG_JOB_EVENT_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092",
                "--ATENG_JOB_EVENT_KAFKA_TOPIC=ateng.job.server.events",
                "--ATENG_JOB_EVENT_RABBITMQ_ENABLED=true",
                "--ateng.job.event.rabbitmq.uri=amqp://demo-user:YOUR_RABBIT_PASS@127.0.0.1:15672/demo-vhost",
                "--ATENG_JOB_EVENT_RABBITMQ_EXCHANGE=ateng.job.server.exchange",
                "--ATENG_JOB_EVENT_ROCKETMQ_ENABLED=true",
                "--ATENG_JOB_EVENT_ROCKETMQ_ENDPOINTS=127.0.0.1:18081",
                "--ATENG_JOB_EVENT_ROCKETMQ_TOPIC=ateng-job-server-events",
                // 内置零代码 HttpJob
                "--ATENG_JOB_HTTP_JOB_ENABLED=true",
                "--ATENG_JOB_HTTP_JOB_WORKER_GROUP=http-egress"
        )) {
            assertThat(ctx.getBeansOfType(WorkerTransportService.class)).hasSize(1);
            assertThat(ctx.getBean(ScheduleWakeupNotifier.class)).isInstanceOf(RedisScheduleWakeupNotifier.class);
            assertThat(ctx.getBean(JobLogStore.class)).isInstanceOf(LokiJobLogStore.class);
            assertThat(ctx.getBean(HttpJobHandler.class).workerGroup()).isEqualTo("http-egress");

            // 验证 RabbitMQ 仅配置 URI 内嵌凭据时未被空串覆盖
            RabbitMqExecutionEventSink rabbitSink = ctx.getBean(RabbitMqExecutionEventSink.class);
            var amqpFactory = rabbitSink.config().toConnectionFactory();
            assertThat(amqpFactory.getUsername()).isEqualTo("demo-user");
            assertThat(amqpFactory.getPassword()).isEqualTo("YOUR_RABBIT_PASS");
            assertThat(amqpFactory.getVirtualHost()).isEqualTo("demo-vhost");

            Map<String, ExecutionEventSink> sinks = ctx.getBeansOfType(ExecutionEventSink.class);
            assertThat(sinks.values()).anyMatch(LoggingAlertExecutionEventSink.class::isInstance);
            assertThat(sinks.values()).anyMatch(WebhookExecutionEventSink.class::isInstance);
            assertThat(sinks.values()).anyMatch(KafkaExecutionEventSink.class::isInstance);
            assertThat(sinks.values()).anyMatch(RabbitMqExecutionEventSink.class::isInstance);
            assertThat(sinks.values()).anyMatch(RocketMqExecutionEventSink.class::isInstance);
            assertThat(sinks).hasSize(5);

            Map<String, Object> plugins = extractPlugins(ctx);
            assertThat(plugins.get("wakeup")).isEqualTo("redis");
            assertThat(plugins.get("logStore")).isEqualTo("loki");
            assertThat(plugins.get("workerTransport")).isEqualTo(true);
            assertThat(plugins.get("httpJob")).isEqualTo(true);
            assertThat(extractEventSinks(plugins))
                    .contains("logging-alert", "webhook", "kafka", "rabbitmq", "rocketmq");
        }
    }

    @Test
    void activatesS3LogStoreWithArchivingRetentionAndReportsCleanEventSinkName() {
        String dbUrl = "jdbc:h2:mem:server_plugins_s3_combo_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.retention.enabled=false",
                "--ATENG_JOB_LOG_S3_ENABLED=true",
                "--ATENG_JOB_LOG_S3_ENDPOINT=http://127.0.0.1:9000",
                "--ATENG_JOB_LOG_S3_REGION=us-east-1",
                "--ATENG_JOB_LOG_S3_BUCKET=ateng-job-logs",
                "--ATENG_JOB_LOG_S3_ACCESS_KEY=YOUR_S3_ACCESS_KEY",
                "--ATENG_JOB_LOG_S3_SECRET_KEY=YOUR_S3_SECRET_KEY",
                "--ATENG_JOB_EVENT_WEBHOOK_ENABLED=true",
                "--ATENG_JOB_EVENT_WEBHOOK_URL=https://hooks.example.com/ateng-job",
                "--ATENG_JOB_EVENT_KAFKA_ENABLED=true",
                "--ATENG_JOB_EVENT_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092"
        )) {
            assertThat(ctx.getBean(JobLogStore.class)).isInstanceOf(S3JobLogStore.class);
            assertThat(ctx.getBean(RetentionStore.class)).isInstanceOf(S3ArchivingRetentionStore.class);
            // 告警日志 + S3 终态归档监听 + Webhook + Kafka = 4 个 ExecutionEventSink
            Map<String, ExecutionEventSink> sinks = ctx.getBeansOfType(ExecutionEventSink.class);
            assertThat(sinks).hasSize(4);
            assertThat(sinks).containsKey("atengJobS3ArchiveEventSink");

            Map<String, Object> plugins = extractPlugins(ctx);
            assertThat(plugins.get("logStore")).isEqualTo("s3");
            List<String> eventSinks = extractEventSinks(plugins);
            assertThat(eventSinks).contains("logging-alert", "s3-archive", "webhook", "kafka");
            assertThat(eventSinks).noneMatch(name -> name.contains("$$"));
        }
    }

    @Test
    void bindsWorkerHmacGroupSecretsFromStandardEnvironmentVariableNamesWithoutGlobalSecret() {
        String dbUrl = "jdbc:h2:mem:server_plugins_hmac_env_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String ordersSecret = "YOUR_ENV_ORDERS_HMAC_SECRET_32_CHARS";
        String billingSecret = "YOUR_ENV_BILLING_HMAC_SECRET_32_CHARS";
        String comboWorkersSecret = "YOUR_ENV_COMBO_WORKERS_SECRET_32_CH";
        String exactOverrideSecret = "YOUR_EXACT_OVERRIDE_HMAC_SECRET_32C";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.retention.enabled=false",
                "--ATENG_JOB_SERVER_WORKER_TRANSPORT_ENABLED=true",
                "--ATENG_JOB_SERVER_WORKER_AUTH_MODE=HMAC_SHA256",
                "--ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_ORDERS=" + ordersSecret,
                "--ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_BILLING=" + billingSecret,
                "--ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS=" + comboWorkersSecret,
                "--ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_EXACT_GROUP=" + comboWorkersSecret,
                "--ateng.job.server.worker-auth.hmac.group-secrets.exact-group=" + exactOverrideSecret
        )) {
            WorkerMachineAuthenticator authenticator = ctx.getBean(WorkerMachineAuthenticator.class);
            long nowMs = System.currentTimeMillis();
            byte[] body = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);

            // 验证通过标准 ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_<GROUP> 环境变量绑定的分组密钥生效
            String ordersSig = WorkerHmacSigner.sign(
                    ordersSecret, "POST", WorkerProtocolPaths.CLAIM, nowMs, "nonce-orders-1", "orders", body);
            AuthenticatedWorker ordersAuth = authenticator.authenticate(
                    "POST", WorkerProtocolPaths.CLAIM, null, String.valueOf(nowMs),
                    "nonce-orders-1", "orders", ordersSig, body);
            assertThat(ordersAuth.boundWorkerGroup()).isEqualTo("orders");

            String billingSig = WorkerHmacSigner.sign(
                    billingSecret, "POST", WorkerProtocolPaths.CLAIM, nowMs, "nonce-billing-1", "billing", body);
            AuthenticatedWorker billingAuth = authenticator.authenticate(
                    "POST", WorkerProtocolPaths.CLAIM, null, String.valueOf(nowMs),
                    "nonce-billing-1", "billing", billingSig, body);
            assertThat(billingAuth.boundWorkerGroup()).isEqualTo("billing");

            // 验证含连字符工作组（combo-workers）及其原下划线键（combo_workers）均可命中环境变量密钥
            String comboHyphenSig = WorkerHmacSigner.sign(
                    comboWorkersSecret, "POST", WorkerProtocolPaths.CLAIM, nowMs,
                    "nonce-combo-hyphen-1", "combo-workers", body);
            AuthenticatedWorker comboHyphenAuth = authenticator.authenticate(
                    "POST", WorkerProtocolPaths.CLAIM, null, String.valueOf(nowMs),
                    "nonce-combo-hyphen-1", "combo-workers", comboHyphenSig, body);
            assertThat(comboHyphenAuth.boundWorkerGroup()).isEqualTo("combo-workers");

            String comboUnderscoreSig = WorkerHmacSigner.sign(
                    comboWorkersSecret, "POST", WorkerProtocolPaths.CLAIM, nowMs,
                    "nonce-combo-underscore-1", "combo_workers", body);
            AuthenticatedWorker comboUnderscoreAuth = authenticator.authenticate(
                    "POST", WorkerProtocolPaths.CLAIM, null, String.valueOf(nowMs),
                    "nonce-combo-underscore-1", "combo_workers", comboUnderscoreSig, body);
            assertThat(comboUnderscoreAuth.boundWorkerGroup()).isEqualTo("combo_workers");

            // 验证显式规范属性 exact-group 优先于环境变量连字符别名，不被覆盖
            String exactGroupSig = WorkerHmacSigner.sign(
                    exactOverrideSecret, "POST", WorkerProtocolPaths.CLAIM, nowMs,
                    "nonce-exact-group-1", "exact-group", body);
            AuthenticatedWorker exactGroupAuth = authenticator.authenticate(
                    "POST", WorkerProtocolPaths.CLAIM, null, String.valueOf(nowMs),
                    "nonce-exact-group-1", "exact-group", exactGroupSig, body);
            assertThat(exactGroupAuth.boundWorkerGroup()).isEqualTo("exact-group");

            // 未配置密钥的分组依然拒绝（403 WORKER_GROUP_FORBIDDEN）
            String unknownSig = WorkerHmacSigner.sign(
                    ordersSecret, "POST", WorkerProtocolPaths.CLAIM, nowMs, "nonce-unknown-1", "unknown", body);
            assertThatThrownBy(() -> authenticator.authenticate(
                    "POST", WorkerProtocolPaths.CLAIM, null, String.valueOf(nowMs),
                    "nonce-unknown-1", "unknown", unknownSig, body))
                    .isInstanceOf(WorkerRequestException.class)
                    .satisfies(ex -> {
                        WorkerRequestException wre = (WorkerRequestException) ex;
                        assertThat(wre.status()).isEqualTo(403);
                        assertThat(wre.code()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                    });
        }
    }

    @Test
    void failsFastWhenBothLokiAndS3LogPluginsAreEnabledSimultaneously() {
        String dbUrl = "jdbc:h2:mem:server_plugins_log_conflict_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        assertThatThrownBy(() -> new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.retention.enabled=false",
                "--ATENG_JOB_LOG_LOKI_ENABLED=true",
                "--ATENG_JOB_LOG_LOKI_ENDPOINT=http://127.0.0.1:3100",
                "--ATENG_JOB_LOG_S3_ENABLED=true",
                "--ATENG_JOB_LOG_S3_ENDPOINT=http://127.0.0.1:9000",
                "--ATENG_JOB_LOG_S3_BUCKET=ateng-job-logs",
                "--ATENG_JOB_LOG_S3_ACCESS_KEY=YOUR_S3_ACCESS_KEY",
                "--ATENG_JOB_LOG_S3_SECRET_KEY=YOUR_S3_SECRET_KEY"
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Loki")
                .hasMessageContaining("S3");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractPlugins(ConfigurableApplicationContext ctx) {
        Health health = ctx.getBean(AtengJobEngineHealthIndicator.class).health();
        assertThat(health.getStatus().getCode()).isEqualTo("UP");
        Object plugins = health.getDetails().get("plugins");
        assertThat(plugins).isInstanceOf(Map.class);
        return (Map<String, Object>) plugins;
    }

    @SuppressWarnings("unchecked")
    private static List<String> extractEventSinks(Map<String, Object> plugins) {
        Object sinks = plugins.get("eventSinks");
        assertThat(sinks).isInstanceOf(List.class);
        return (List<String>) sinks;
    }
}
