package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.DefinitionQuery;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionMetricsSummary;
import io.github.atengk.job.core.model.ExecutionQuery;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.Dm8Dialect;
import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
import io.github.atengk.job.storage.jdbc.dialect.KingbaseDialect;
import io.github.atengk.job.storage.jdbc.dialect.MariaDbDialect;
import io.github.atengk.job.storage.jdbc.dialect.MySqlDialect;
import io.github.atengk.job.storage.jdbc.dialect.OracleDialect;
import io.github.atengk.job.storage.jdbc.dialect.PostgresDialect;
import io.github.atengk.job.storage.jdbc.dialect.SqliteDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 1：控制面依赖的 JDBC 分页查询、CRUD、按 ID 取消、时间窗指标聚合与 8 方言分页子句测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class JdbcAdminStoreQueryTest {

    @Test
    void verifiesPaginationClauseAcrossAllEightDialects() {
        assertThat(new PostgresDialect().pageClause()).isEqualTo("LIMIT ? OFFSET ?");
        assertThat(new PostgresDialect().isLimitBeforeOffset()).isTrue();
        assertThat(new MySqlDialect().pageClause()).isEqualTo("LIMIT ? OFFSET ?");
        assertThat(new MySqlDialect().isLimitBeforeOffset()).isTrue();
        assertThat(new MariaDbDialect().pageClause()).isEqualTo("LIMIT ? OFFSET ?");
        assertThat(new MariaDbDialect().isLimitBeforeOffset()).isTrue();
        assertThat(new SqliteDialect().pageClause()).isEqualTo("LIMIT ? OFFSET ?");
        assertThat(new SqliteDialect().isLimitBeforeOffset()).isTrue();
        assertThat(new Dm8Dialect().pageClause()).isEqualTo("LIMIT ? OFFSET ?");
        assertThat(new Dm8Dialect().isLimitBeforeOffset()).isTrue();
        assertThat(new KingbaseDialect().pageClause()).isEqualTo("LIMIT ? OFFSET ?");
        assertThat(new KingbaseDialect().isLimitBeforeOffset()).isTrue();

        assertThat(new OracleDialect().pageClause()).isEqualTo("OFFSET ? ROWS FETCH NEXT ? ROWS ONLY");
        assertThat(new OracleDialect().isLimitBeforeOffset()).isFalse();
        assertThat(new H2Dialect().pageClause()).isEqualTo("OFFSET ? ROWS FETCH NEXT ? ROWS ONLY");
        assertThat(new H2Dialect().isLimitBeforeOffset()).isFalse();
    }

    @Test
    void supportsDefinitionCrudFilteringCancelByIdAndMetricsAggregation() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:admin_q_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        H2Dialect dialect = new H2Dialect();
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC);
        new JdbcSchemaMigrator(provider, dialect, clock).migrate();

        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect);
        UuidV7Generator ids = new UuidV7Generator(clock);

        JobDefinition d1 = newDef(ids.generate(), "t-a", "job-alpha", "orders", "h1", TriggerType.CRON, true, 1000L);
        JobDefinition d2 = newDef(ids.generate(), "t-a", "job-beta", "billing", "h2", TriggerType.MANUAL, false, 2000L);
        JobDefinition d3 = newDef(ids.generate(), "t-b", "job-gamma", "orders", "h3", TriggerType.FIXED_RATE, true, 3000L);
        assertThat(defStore.insertIfAbsent(d1)).isTrue();
        assertThat(defStore.insertIfAbsent(d2)).isTrue();
        assertThat(defStore.insertIfAbsent(d3)).isTrue();

        assertThat(defStore.findDistinctTenants()).containsExactly("t-a", "t-b");

        PageResult<JobDefinition> page = defStore.query(new DefinitionQuery(
                "t-a", Set.of("orders"), null, "ALPHA", TriggerType.CRON, true, 1, 10));
        assertThat(page.total()).isEqualTo(1L);
        assertThat(page.items()).extracting(JobDefinition::definitionKey).containsExactly("job-alpha");

        JobDefinition updated = new JobDefinition(
                d1.id(), d1.tenantId(), d1.definitionKey(), d1.workerGroup(), d1.handlerName(),
                "Alpha Updated", "desc", d1.triggerType(), d1.triggerConfig(),
                null, null, d1.overlappingPolicy(), d1.misfirePolicy(), d1.misfireThresholdMs(),
                2, 5, 0, 1, 1000L, 1, 3000L, true, 5000L, null,
                0, 1, 300_000L, null, 0, null, DefinitionSource.CONSOLE, "alice", 1L, 1000L, 4000L
        );
        assertThat(defStore.update(updated, 99L)).isFalse();
        assertThat(defStore.update(updated, 1L)).isTrue();
        assertThat(defStore.setEnabled("t-a", "job-alpha", false, null, "bob", 5000L)).isTrue();
        JobDefinition reloaded = defStore.findByKey("t-a", "job-alpha").orElseThrow();
        assertThat(reloaded.enabled()).isFalse();
        assertThat(reloaded.updatedBy()).isEqualTo("bob");
        assertThat(reloaded.version()).isEqualTo(3L);

        JobExecution e1 = newExec(ids.generate(), "t-a", d1.id(), "job-alpha", "orders", "h1", 10_000L, "biz-1");
        JobExecution e2 = newExec(ids.generate(), "t-a", d2.id(), "job-beta", "billing", "h2", 20_000L, "biz-2");
        execStore.enqueue(e1, BizKeyConflictPolicy.IGNORE_EXISTING);
        execStore.enqueue(e2, BizKeyConflictPolicy.IGNORE_EXISTING);

        assertThat(defStore.countActiveExecutions(d1.id())).isEqualTo(1L);
        assertThat(defStore.deleteByKeyIfNoActive("t-a", "job-alpha")).isFalse();

        // 验证包含 LIKE 通配符的关键词检索（ESCAPE '!' 跨 8 库无歧义）
        JobDefinition wildDef = newDef(ids.generate(), "t-a", "job_100%!x", "orders", "h1", TriggerType.MANUAL, true, 3500L);
        assertThat(defStore.insertIfAbsent(wildDef)).isTrue();
        PageResult<JobDefinition> wildPage = defStore.query(new DefinitionQuery(
                "t-a", Set.of("orders"), null, "100%!x", null, null, 1, 10));
        assertThat(wildPage.items()).extracting(JobDefinition::definitionKey).containsExactly("job_100%!x");
        assertThat(defStore.deleteByKeyIfNoActive("t-a", "job_100%!x")).isTrue();

        PageResult<JobExecution> execPage = execStore.query(new ExecutionQuery(
                "t-a", Set.of("orders"), null, null, null, null, null, null,
                9_000L, 15_000L, 1, 10));
        assertThat(execPage.total()).isEqualTo(1L);
        assertThat(execPage.items()).extracting(JobExecution::id).containsExactly(e1.id());
        assertThat(execStore.findActiveIds(List.of(e1.id(), "missing-id"))).containsExactly(e1.id());

        assertThat(execStore.cancelById(e1.id(), 12_000L)).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
        assertThat(execStore.cancelById(e1.id(), 12_500L)).isEqualTo(CancelResult.NOT_FOUND);
        assertThat(execStore.findById(e1.id()).orElseThrow().status()).isEqualTo(JobExecutionStatus.CANCELLED);
        assertThat(defStore.deleteByKeyIfNoActive("t-a", "job-alpha")).isTrue();

        ExecutionMetricsSummary metrics = execStore.aggregateMetrics("t-a", Set.of(), 0L, 30_000L, 3);
        assertThat(metrics.pendingActive()).isEqualTo(1L);
        assertThat(metrics.totalInWindow()).isEqualTo(2L);
        assertThat(metrics.cancelledInWindow()).isEqualTo(1L);
        assertThat(metrics.buckets()).hasSize(3);

        List<JobDefinition> remaining = defStore.findAllByTenant("t-a");
        assertThat(remaining).extracting(JobDefinition::definitionKey).containsExactly("job-beta");
    }

    private static JobDefinition newDef(String id, String tenantId, String key, String group, String handler,
                                        TriggerType triggerType, boolean enabled, long nowMs) {
        String cfg = triggerType == TriggerType.CRON
                ? "{\"cron\":\"0 */5 * * * *\",\"zoneId\":\"UTC\",\"intervalMs\":null,\"delayMs\":null}"
                : triggerType == TriggerType.FIXED_RATE
                ? "{\"cron\":null,\"zoneId\":null,\"intervalMs\":5000,\"delayMs\":null}"
                : "{\"cron\":null,\"zoneId\":null,\"intervalMs\":null,\"delayMs\":null}";
        return new JobDefinition(
                id, tenantId, key, group, handler, key, null,
                triggerType, cfg, null, null,
                OverlappingPolicy.SKIP, MisfirePolicy.IGNORE, 60_000L,
                0, 0, 0, 0, 1000L, 1, 0L,
                enabled, null, null, 0, 1, 300_000L, null, 0,
                null, DefinitionSource.CONSOLE, "system", 1L, nowMs, nowMs
        );
    }

    private static JobExecution newExec(String id, String tenantId, String defId, String defKey, String group,
                                        String handler, long createdAt, String bizKey) {
        return new JobExecution(
                id, tenantId, defId, defKey, group, handler,
                TriggerSource.MANUAL, "alice", JobExecutionStatus.PENDING,
                createdAt, null, null, 1, 0, 0, null, false,
                bizKey, null, null, null, null, null, null, null, null, null,
                createdAt, createdAt
        );
    }
}
