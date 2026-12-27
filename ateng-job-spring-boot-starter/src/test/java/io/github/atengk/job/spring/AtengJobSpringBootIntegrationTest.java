package io.github.atengk.job.spring;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.annotation.AtengJob;
import io.github.atengk.job.spring.logging.AtengJobLogbackMdcBridge;
import io.github.atengk.job.spring.observability.W3cTraceContextSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 2 真实 Spring Boot 3.5 全链路集成测试：
 * <ul>
 *   <li>{@code @AtengJob} 四种方法签名与 {@code victools} Draft 2020-12 Schema 自动落库；</li>
 *   <li>应用重启 DB-Wins 保护（不覆写控制台 Cron 与启停状态）与移除处理器后的孤儿定义告警；</li>
 *   <li>宿主 {@code @Transactional} 同提交 / 同回滚与提交后才发出唤醒通知；</li>
 *   <li>{@code Micrometer} 核心指标与 W3C {@code trace_parent} 跨线程透传；</li>
 *   <li>可选 Logback MDC 桥接捕获业务 SLF4J 日志并在销毁时干净卸载 Appender。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-27
 */
class AtengJobSpringBootIntegrationTest {

    private static final Logger bizLog = LoggerFactory.getLogger("com.example.biz.OrderJobService");

    record OrderItem(
            @NotBlank @JsonPropertyDescription("商品编码") String sku,
            @Min(1) int qty
    ) {
    }

    record BatchPayload<T>(
            @NotBlank @JsonPropertyDescription("订单号") String orderNo,
            @NotNull List<T> items
    ) {
    }

    @SpringBootApplication
    static class TestHostApp {
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class FullJobsConfig {
        static final AtomicReference<String> LAST_TRACE = new AtomicReference<>();
        static final AtomicReference<String> LAST_ORDER_NO = new AtomicReference<>();
        static final AtomicReference<String> LAST_FIRST_SKU = new AtomicReference<>();
        static final AtomicInteger VOID_NO_PARAM_RUNS = new AtomicInteger();
        static final AtomicInteger RESULT_NO_PARAM_RUNS = new AtomicInteger();
        static final AtomicInteger VOID_PARAM_RUNS = new AtomicInteger();
        static final CopyOnWriteArrayList<String> WAKEUP_EVENTS = new CopyOnWriteArrayList<>();

        @Bean
        ScheduleWakeupNotifier recordingWakeupNotifier() {
            ScheduleWakeupNotifier delegate = new io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier();
            return new ScheduleWakeupNotifier() {
                @Override
                public void notifyDue(String workerGroup) {
                    WAKEUP_EVENTS.add(workerGroup);
                    delegate.notifyDue(workerGroup);
                }

                @Override
                public AutoCloseable subscribe(String workerGroup, Runnable listener) {
                    return delegate.subscribe(workerGroup, listener);
                }
            };
        }

        @Bean
        SampleJobs sampleJobs() {
            return new SampleJobs();
        }

        @Bean
        OrderTxService orderTxService(JdbcTemplate jdbcTemplate, JobClient jobClient) {
            return new OrderTxService(jdbcTemplate, jobClient);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ReducedJobsConfig {
        @Bean
        RemovedHandlerPlaceholder placeholder() {
            return new RemovedHandlerPlaceholder();
        }
    }

    static class RemovedHandlerPlaceholder {
    }

    static class SampleJobs {
        @AtengJob(name = "void-no-param", cron = "0 */5 * * * *", zoneId = "Asia/Shanghai", description = "无参无返回")
        public void voidNoParam(JobContext ctx) {
            FullJobsConfig.VOID_NO_PARAM_RUNS.incrementAndGet();
            bizLog.info("void-no-param 执行完成: executionId={}", ctx.executionId());
        }

        @AtengJob(name = "result-no-param", description = "无参有返回")
        public JobResult resultNoParam(JobContext ctx) {
            FullJobsConfig.RESULT_NO_PARAM_RUNS.incrementAndGet();
            return JobResult.ok("res-ok");
        }

        @AtengJob(name = "void-with-param", description = "带泛型 DTO 无返回")
        public void voidWithParam(JobContext ctx, BatchPayload<OrderItem> payload) {
            FullJobsConfig.VOID_PARAM_RUNS.incrementAndGet();
            FullJobsConfig.LAST_ORDER_NO.set(payload.orderNo());
        }

        @AtengJob(name = "result-with-dto", description = "带泛型 DTO 有返回")
        public JobResult resultWithDto(JobContext ctx, BatchPayload<OrderItem> payload) {
            FullJobsConfig.LAST_TRACE.set(ctx.traceParent());
            FullJobsConfig.LAST_ORDER_NO.set(payload.orderNo());
            FullJobsConfig.LAST_FIRST_SKU.set(payload.items().get(0).sku());
            bizLog.info("业务 SLF4J 日志桥接测试: orderNo={}, mdcTrace={}",
                    payload.orderNo(), MDC.get(W3cTraceContextSupport.MDC_TRACEPARENT));
            return JobResult.ok("processed:" + payload.orderNo());
        }
    }

    @Service
    static class OrderTxService {
        private final JdbcTemplate jdbcTemplate;
        private final JobClient jobClient;

        OrderTxService(JdbcTemplate jdbcTemplate, JobClient jobClient) {
            this.jdbcTemplate = jdbcTemplate;
            this.jobClient = jobClient;
        }

        @Transactional
        public String createOrderAndEnqueue(String orderId,
                                            BatchPayload<OrderItem> payload,
                                            boolean shouldRollback,
                                            Runnable beforeCommitCheck) {
            jdbcTemplate.update("INSERT INTO demo_orders (id, state) VALUES (?, 'CREATED')", orderId);
            String execId = jobClient.enqueue(EnqueueRequest.builder("result-with-dto")
                    .params(payload)
                    .bizKey(orderId)
                    .build());
            if (beforeCommitCheck != null) {
                beforeCommitCheck.run();
            }
            if (shouldRollback) {
                throw new IllegalStateException("模拟业务异常触发整体回滚");
            }
            return execId;
        }
    }

    @Test
    void verifiesSignaturesSchemaDbWinsTransactionalEnqueueMetricsTraceAndMdcBridge() throws Exception {
        String dbUrl = "jdbc:h2:mem:sb_it_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        FullJobsConfig.WAKEUP_EVENTS.clear();
        FullJobsConfig.LAST_TRACE.set(null);
        FullJobsConfig.LAST_ORDER_NO.set(null);
        FullJobsConfig.LAST_FIRST_SKU.set(null);

        // 阶段 1：首次启动容器（开启 MDC 桥接与 Micrometer）
        try (ConfigurableApplicationContext ctx = startContext(dbUrl, FullJobsConfig.class, true)) {
            assertThat(AtengJobLogbackMdcBridge.isAppenderAttached()).isTrue();
            JdbcTemplate jdbc = new JdbcTemplate(ctx.getBean(DataSource.class));
            jdbc.execute("CREATE TABLE demo_orders (id VARCHAR(64) PRIMARY KEY, state VARCHAR(32) NOT NULL)");

            JobClient client = ctx.getBean(JobClient.class);
            ObjectMapper mapper = ctx.getBean(ObjectMapper.class);

            // 验证 victools Draft 2020-12 Schema 已自动生成并落库
            JobDefinition dtoDef = client.findDefinition(TenantScope.DEFAULT_ID, "result-with-dto").orElseThrow();
            JsonNode schema = mapper.readTree(dtoDef.paramsSchema());
            assertThat(schema.path("$schema").asText()).isEqualTo("https://json-schema.org/draft/2020-12/schema");
            assertThat(schema.path("properties").path("orderNo").path("description").asText()).isEqualTo("订单号");
            assertThat(schema.path("properties").path("items").path("items").path("properties")
                    .path("sku").path("description").asText()).isEqualTo("商品编码");

            OrderTxService txService = ctx.getBean(OrderTxService.class);
            BatchPayload<OrderItem> payload = new BatchPayload<>("ORD-1001", List.of(new OrderItem("SKU-01", 2)));

            // 验证 @Transactional 回滚：业务表与任务表双回滚且零唤醒
            int wakeupsBeforeRollback = FullJobsConfig.WAKEUP_EVENTS.size();
            assertThatThrownBy(() -> txService.createOrderAndEnqueue("ORD-RB", payload, true, null))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM demo_orders WHERE id = 'ORD-RB'", Integer.class))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ateng_job_execution WHERE biz_key = 'ORD-RB'",
                    Integer.class)).isZero();
            assertThat(FullJobsConfig.WAKEUP_EVENTS).hasSize(wakeupsBeforeRollback);

            // 验证 @Transactional 提交：入队后提交前零唤醒，提交后精确唤醒且 W3C traceparent 透传
            String traceParent = "00-1234567890abcdef1234567890abcdef-1234567890abcdef-01";
            String execId;
            MDC.put(W3cTraceContextSupport.MDC_TRACEPARENT, traceParent);
            try {
                execId = txService.createOrderAndEnqueue("ORD-1001", payload, false, () ->
                        assertThat(FullJobsConfig.WAKEUP_EVENTS)
                                .as("事务尚未提交前不得发出唤醒通知")
                                .hasSize(wakeupsBeforeRollback));
            } finally {
                MDC.remove(W3cTraceContextSupport.MDC_TRACEPARENT);
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM demo_orders WHERE id = 'ORD-1001'", Integer.class))
                    .isEqualTo(1);
            assertThat(FullJobsConfig.WAKEUP_EVENTS.size()).isGreaterThanOrEqualTo(wakeupsBeforeRollback + 1);

            // 验证其余 3 种方法签名全部可执行
            String execVoidNo = client.enqueue(EnqueueRequest.oneShot("void-no-param", null));
            String execResultNo = client.enqueue(EnqueueRequest.oneShot("result-no-param", null));
            String execVoidParam = client.enqueue(EnqueueRequest.oneShot("void-with-param", payload));

            assertThat(awaitTerminal(client, execId).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(awaitTerminal(client, execVoidNo).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(awaitTerminal(client, execResultNo).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(awaitTerminal(client, execVoidParam).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

            assertThat(FullJobsConfig.LAST_ORDER_NO.get()).isEqualTo("ORD-1001");
            assertThat(FullJobsConfig.LAST_FIRST_SKU.get()).isEqualTo("SKU-01");
            assertThat(FullJobsConfig.LAST_TRACE.get()).isEqualTo(traceParent);
            assertThat(client.findExecution(execId).orElseThrow().traceParent()).isEqualTo(traceParent);

            // 验证可选 Logback MDC 桥接已捕获业务 SLF4J 日志
            List<ExecutionLogEntry> logs = awaitLogs(client, execId);
            assertThat(logs).anyMatch(entry -> entry.message().contains("业务 SLF4J 日志桥接测试: orderNo=ORD-1001")
                    && entry.message().contains(traceParent));

            // 验证 Micrometer 核心指标已记录（终态落库早于观察回调且批量认领期间瞬时借走全部许可，故短轮询等待稳定）
            MeterRegistry registry = ctx.getBean(MeterRegistry.class);
            awaitMetrics(registry);
            double enqueuedFinal = registry.find("ateng.job.enqueued").counters().stream()
                    .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
            assertThat(enqueuedFinal).isEqualTo(4.0);

            // 模拟运维在控制台修改 Cron 并停用定义（为下一阶段 DB-Wins 验证准备）
            jdbc.update(
                    "UPDATE ateng_job_definition SET trigger_config = ?, enabled = 0 WHERE definition_key = 'void-no-param'",
                    "{\"cron\":\"0 0 3 * * *\",\"zoneId\":\"UTC\",\"intervalMs\":null,\"delayMs\":null}"
            );
        }
        // 容器销毁后 Logback Appender 必须干净卸载
        assertThat(AtengJobLogbackMdcBridge.isAppenderAttached()).isFalse();

        // 阶段 2：同库重启并携带原注解 -> DB-Wins 绝不覆盖控制台修改
        try (ConfigurableApplicationContext restarted = startContext(dbUrl, FullJobsConfig.class, false)) {
            JobClient client = restarted.getBean(JobClient.class);
            JobDefinition def = client.findDefinition(TenantScope.DEFAULT_ID, "void-no-param").orElseThrow();
            assertThat(def.enabled()).isFalse();
            assertThat(def.triggerConfig()).contains("0 0 3 * * *").contains("UTC");
        }

        // 阶段 3：移除代码侧全部处理器后重启 -> DB 既有定义保留不报错且标记为未注册
        try (ConfigurableApplicationContext withoutHandlers = startContext(dbUrl, ReducedJobsConfig.class, false)) {
            JobEngine engine = withoutHandlers.getBean(JobEngine.class);
            List<JobDefinition> unregistered = engine.findUnregisteredDefinitions();
            assertThat(unregistered).hasSize(4)
                    .extracting(JobDefinition::definitionKey)
                    .containsExactlyInAnyOrder("void-no-param", "result-no-param", "void-with-param", "result-with-dto");
        }
    }

    private ConfigurableApplicationContext startContext(String dbUrl, Class<?> extraConfig, boolean mdcBridge) {
        return new SpringApplication(TestHostApp.class, extraConfig).run(
                "--spring.main.web-application-type=none",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker.poll-min-backoff=20ms",
                "--ateng.job.worker.poll-max-backoff=60ms",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.log.flush-interval=50ms",
                "--ateng.job.log.mdc-bridge-enabled=" + mdcBridge
        );
    }

    private JobExecution awaitTerminal(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution snap = client.findExecution(executionId).orElseThrow();
            if (snap.status().isTerminal()) {
                return snap;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待执行进入终态超时: " + executionId);
    }

    private void awaitMetrics(MeterRegistry registry) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        double enqueuedTotal = 0.0;
        double claimedTotal = 0.0;
        double completedTotal = 0.0;
        long durationCount = 0L;
        double availableSlots = 0.0;
        while (System.nanoTime() < deadline) {
            enqueuedTotal = registry.find("ateng.job.enqueued").counters().stream()
                    .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
            claimedTotal = registry.find("ateng.job.claimed").counters().stream()
                    .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
            completedTotal = registry.find("ateng.job.completed").counters().stream()
                    .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
            durationCount = registry.find("ateng.job.execution.duration").timers().stream()
                    .mapToLong(io.micrometer.core.instrument.Timer::count).sum();
            availableSlots = registry.get("ateng.job.worker.slots.available").gauge().value();
            if (enqueuedTotal >= 4.0 && claimedTotal >= 4.0 && completedTotal >= 4.0
                    && durationCount >= 4L && availableSlots > 0.0) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(enqueuedTotal).isEqualTo(4.0);
        assertThat(claimedTotal).isGreaterThanOrEqualTo(4.0);
        assertThat(completedTotal).isGreaterThanOrEqualTo(4.0);
        assertThat(durationCount).isGreaterThanOrEqualTo(4L);
        assertThat(availableSlots).isGreaterThan(0.0);
    }

    private List<ExecutionLogEntry> awaitLogs(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            List<ExecutionLogEntry> logs = client.queryLogs(executionId, 1, 0L, 50);
            if (!logs.isEmpty()) {
                return logs;
            }
            Thread.sleep(30);
        }
        return client.queryLogs(executionId, 1, 0L, 50);
    }
}
