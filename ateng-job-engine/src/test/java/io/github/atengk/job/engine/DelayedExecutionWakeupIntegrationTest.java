package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 延迟可执行热表实例到期唤醒与防风暴节流集成单测（Issue #155）：
 * <ul>
 *   <li>延迟 {@code ONE_SHOT} 未到期时不触发调度扫描唤醒，跨过 {@code scheduled_at} 后立即按组触发 1 次唤醒；</li>
 *   <li>持续滞留（无在线 Worker 或满载排队）时连续扫描不会反复惊群唤醒，同时不饿死其他工作组的新到期任务；</li>
 *   <li>改期、新增同组到期任务或滞留超过慢速兜底周期（10s）后恢复唤醒；清空后重入再次立即唤醒。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-31
 */
class DelayedExecutionWakeupIntegrationTest {

    private static final JobJsonCodec JSON = new DefaultJobJsonCodec();

    @Test
    void wakesDueDelayedExecutionsWithoutStormOrCrossGroupStarvation() {
        Instant base = Instant.parse("2026-12-31T14:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        DataSourceConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        JdbcJobExecutionStore executionStore = new JdbcJobExecutionStore(provider, dialect, JSON, clock);

        CopyOnWriteArrayList<String> wakeupCalls = new CopyOnWriteArrayList<>();
        InMemoryScheduleWakeupNotifier delegate = new InMemoryScheduleWakeupNotifier();
        ScheduleWakeupNotifier recordingNotifier = new ScheduleWakeupNotifier() {
            @Override
            public void notifyDue(String workerGroup) {
                wakeupCalls.add(workerGroup);
                delegate.notifyDue(workerGroup);
            }

            @Override
            public AutoCloseable subscribe(String workerGroup, Runnable listener) {
                return delegate.subscribe(workerGroup, listener);
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("scheduler-only-wake-test")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(false)
                .consoleEnabled(false)
                .retentionEnabled(false)
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, JSON))
                .executionStore(executionStore)
                .workerNodeStore(new JdbcWorkerNodeStore(provider, JSON))
                .executionTransport(new DirectJdbcTransport(provider, dialect, logStore, JSON))
                .wakeupNotifier(recordingNotifier)
                .logStore(logStore)
                .jsonCodec(JSON)
                .registerHandler(handlerFor("order-close", "orders"))
                .registerHandler(handlerFor("billing-settle", "billing"))
                .build()) {
            engine.start();
            JobClient client = engine.client();

            // 1. 投递 3 秒后到期的延迟 ONE_SHOT，清空入队期回调记录后校验未到期不触发扫描唤醒
            String orderExec1 = client.enqueue(EnqueueRequest.builder("order-close")
                    .delay(Duration.ofSeconds(3))
                    .bizKey("ord-1")
                    .build());
            wakeupCalls.clear();

            clock.set(base.plusSeconds(2));
            engine.scanDueDefinitionsOnce();
            assertThat(wakeupCalls).isEmpty();

            // 2. 跨过 3 秒到期时刻：立即触发 1 次 orders 组唤醒
            clock.set(base.plusSeconds(3));
            engine.scanDueDefinitionsOnce();
            assertThat(wakeupCalls).containsExactly("orders");

            // 3. 持续滞留未被认领：短时间内反复扫描（+500ms、+1s、+5s）必须抑制唤醒风暴
            clock.set(base.plusMillis(3_500));
            engine.scanDueDefinitionsOnce();
            clock.set(base.plusSeconds(4));
            engine.scanDueDefinitionsOnce();
            clock.set(base.plusSeconds(8));
            engine.scanDueDefinitionsOnce();
            assertThat(wakeupCalls).containsExactly("orders");

            // 4. 跨工作组防队头饥饿：orders 组仍滞留时，billing 组新到期延迟任务必须立即唤醒
            client.enqueue(EnqueueRequest.builder("billing-settle")
                    .delay(Duration.ofSeconds(1))
                    .bizKey("bill-1")
                    .build());
            wakeupCalls.clear();
            clock.set(base.plusSeconds(9));
            engine.scanDueDefinitionsOnce();
            assertThat(wakeupCalls).containsExactly("billing");

            // 5. 同组发生改期（version 递增）后仍处于到期态：指纹变化必须立即重唤
            client.enqueue(EnqueueRequest.builder("order-close")
                    .scheduledAt(base.plusSeconds(3).toEpochMilli())
                    .bizKey("ord-1")
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .build());
            wakeupCalls.clear();
            engine.scanDueDefinitionsOnce();
            assertThat(wakeupCalls).containsExactly("orders");

            // 6. 滞留超过 10s 慢速兜底间隔后，应补发 1 次兜底唤醒（覆盖 orders 与 billing）
            wakeupCalls.clear();
            clock.set(base.plusSeconds(19));
            engine.scanDueDefinitionsOnce();
            assertThat(wakeupCalls).containsExactlyInAnyOrder("orders", "billing");

            // 7. 取消清空 orders 组滞留实例后，下轮扫描清理缓存；再投递新延迟任务到期应立刻唤醒
            client.cancelById(orderExec1);
            wakeupCalls.clear();
            engine.scanDueDefinitionsOnce();
            assertThat(wakeupCalls).isEmpty();

            client.enqueue(EnqueueRequest.builder("order-close")
                    .delay(Duration.ofSeconds(1))
                    .bizKey("ord-2")
                    .build());
            wakeupCalls.clear();
            clock.set(base.plusSeconds(20));
            engine.scanDueDefinitionsOnce();
            assertThat(wakeupCalls).containsExactly("orders");
        }
    }

    private static SimpleJobHandler handlerFor(String name, String workerGroup) {
        return new SimpleJobHandler() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String workerGroup() {
                return workerGroup;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok();
            }
        };
    }

    private static JdbcDataSource createMigratedH2(Clock clock) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:delayed_wake_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        new JdbcSchemaMigrator(new DataSourceConnectionProvider(ds), clock).migrate();
        return ds;
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void set(Instant instant) {
            this.current.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
