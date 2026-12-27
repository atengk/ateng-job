package io.github.atengk.job.engine;

import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.wakeup.PostgresListenWakeupNotifier;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PostgreSQL 16 真实容器多库并发与混沌验证（含真实 pgjdbc {@code LISTEN/NOTIFY} 跨节点唤醒）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@Testcontainers
class PostgresChaosIT extends AbstractMultiDatabaseChaosIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Override
    protected String jdbcUrl() {
        return POSTGRES.getJdbcUrl();
    }

    @Override
    protected String username() {
        return POSTGRES.getUsername();
    }

    @Override
    protected String password() {
        return POSTGRES.getPassword();
    }

    @Override
    protected String expectedDialectName() {
        return "postgresql";
    }

    @Override
    protected SqlDialect.ClaimStrategy expectedClaimStrategy() {
        return SqlDialect.ClaimStrategy.POSTGRES_CTE_SKIP_LOCKED;
    }

    @Override
    protected SqlDialect.ActiveInsertConflictStrategy expectedConflictStrategy() {
        return SqlDialect.ActiveInsertConflictStrategy.ON_CONFLICT_DO_NOTHING;
    }

    @Test
    void deliversCrossNodePostgresListenNotifyWakeupWithRealPgJdbc() throws Exception {
        try (PostgresListenWakeupNotifier nodeA = PostgresListenWakeupNotifier.builder(dataSource)
                .channel("ateng_job_chaos_wakeup")
                .pollTimeout(Duration.ofMillis(100))
                .build();
             PostgresListenWakeupNotifier nodeB = PostgresListenWakeupNotifier.builder(dataSource)
                     .channel("ateng_job_chaos_wakeup")
                     .pollTimeout(Duration.ofMillis(100))
                     .build()) {
            CountDownLatch remoteWoken = new CountDownLatch(1);
            nodeB.subscribe("pg-orders", remoteWoken::countDown);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline
                    && nodeB.mode() != PostgresListenWakeupNotifier.ListenerMode.LISTENING) {
                Thread.sleep(20);
            }
            assertThat(nodeB.mode()).isEqualTo(PostgresListenWakeupNotifier.ListenerMode.LISTENING);

            nodeA.notifyDue("pg-orders");
            assertThat(remoteWoken.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
