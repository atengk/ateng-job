package io.github.atengk.job.storage.jdbc.clock;

import io.github.atengk.job.core.clock.DatabaseSyncedClock;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JdbcDatabaseTimeSource} 集成测试：验证真实 H2 数据库服务端 UTC 毫秒读取无时区偏移。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class JdbcDatabaseTimeSourceTest {

    @Test
    void readsUtcEpochMillisFromH2AlignedWithSystemClock() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_clock_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        DataSourceConnectionProvider provider = new DataSourceConnectionProvider(ds);
        JdbcDatabaseTimeSource source = new JdbcDatabaseTimeSource(provider, DialectDetector.detect(provider));

        long before = System.currentTimeMillis();
        long dbMs = source.currentTimeMillis();
        long after = System.currentTimeMillis();

        // 允许极小毫秒级采样误差，同时确保未发生小时级本地时区偏移
        assertThat(dbMs).isBetween(before - 2_000L, after + 2_000L);

        try (DatabaseSyncedClock clock = DatabaseSyncedClock.builder(source).build()) {
            assertThat(clock.isCalibrated()).isTrue();
            assertThat(Math.abs(clock.currentOffsetMillis())).isLessThan(2_000L);
        }
    }
}
