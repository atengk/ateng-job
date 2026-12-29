package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.DefinitionRevisionDraft;
import io.github.atengk.job.core.model.DefinitionRevisionQuery;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ThreadBoundConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JdbcDefinitionRevisionStore} 与 {@link JdbcJobDefinitionStore} 同事务原子审计写入集成测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class JdbcDefinitionRevisionStoreTest {

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @Test
    void appendsRevisionsAtomicallyWithDefinitionMutationsAndRespectsExternalTransactions() throws Exception {
        Instant now = Instant.parse("2026-12-29T10:00:00Z");
        long nowMs = now.toEpochMilli();
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        UuidV7Generator ids = new UuidV7Generator(clock);

        JdbcDataSource ds = createH2();
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        new JdbcSchemaMigrator(provider, dialect, clock).migrate();

        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock);
        JdbcDefinitionRevisionStore revStore = new JdbcDefinitionRevisionStore(provider, dialect);
        assertThat(defStore.supportsAtomicRevision()).isTrue();

        // 1. 首次建档同事务写入 revision_no = 1；重复 DB-Wins 插入跳过且不写多余修订
        JobDefinition v0 = sampleDef(ids.generate(), "daily-sync", 0, true, 0L, nowMs);
        DefinitionRevisionDraft createDraft = DefinitionRevisionDraft.of(
                ids.generate(), DefinitionRevisionAction.CREATE, null, "初始创建", "alice",
                null, v0, nowMs, jsonCodec);
        assertThat(defStore.insertIfAbsentWithRevision(v0, createDraft)).isTrue();
        assertThat(defStore.insertIfAbsentWithRevision(
                sampleDef(ids.generate(), "daily-sync", 5, true, 0L, nowMs),
                DefinitionRevisionDraft.of(ids.generate(), DefinitionRevisionAction.CREATE, null, "重复", "bob",
                        null, v0, nowMs, jsonCodec))).isFalse();

        List<DefinitionRevision> afterCreate = revStore.findAllByDefinitionId(v0.id());
        assertThat(afterCreate).hasSize(1);
        assertThat(afterCreate.get(0).revisionNo()).isEqualTo(1L);
        assertThat(afterCreate.get(0).action()).isEqualTo(DefinitionRevisionAction.CREATE);
        assertThat(afterCreate.get(0).reason()).isEqualTo("初始创建");
        assertThat(afterCreate.get(0).operator()).isEqualTo("alice");

        // 2. 乐观锁更新成功追加 revision_no = 2；旧版本冲突拒绝更新且不追加修订
        JobDefinition v1 = sampleDef(v0.id(), "daily-sync", 3, true, 1L, nowMs + 1_000L);
        DefinitionRevisionDraft updateDraft = DefinitionRevisionDraft.of(
                ids.generate(), DefinitionRevisionAction.UPDATE, null, "调大重试次数", "bob",
                v0, v1, nowMs + 1_000L, jsonCodec);
        assertThat(defStore.updateWithRevision(v1, 0L, updateDraft)).isTrue();
        assertThat(defStore.updateWithRevision(v1, 0L, DefinitionRevisionDraft.of(
                ids.generate(), DefinitionRevisionAction.UPDATE, null, "冲突", "charlie",
                v0, v1, nowMs + 2_000L, jsonCodec))).isFalse();

        // 3. 启停切换基于乐观锁同事务追加 DISABLE revision_no = 3
        JobDefinition v2Disabled = sampleDef(v0.id(), "daily-sync", 3, false, 2L, nowMs + 3_000L);
        DefinitionRevisionDraft disableDraft = DefinitionRevisionDraft.of(
                ids.generate(), DefinitionRevisionAction.DISABLE, null, "维护窗口暂停", "ops",
                v1, v2Disabled, nowMs + 3_000L, jsonCodec);
        assertThat(defStore.setEnabledWithRevision(
                TenantScope.DEFAULT_ID, "daily-sync", 1L, false, null, "ops", nowMs + 3_000L, disableDraft))
                .isTrue();

        // 4. 分页倒序查询与按 action 过滤
        PageResult<DefinitionRevision> page1 = revStore.query(new DefinitionRevisionQuery(
                TenantScope.DEFAULT_ID, v0.id(), "daily-sync", null, 1, 2));
        assertThat(page1.total()).isEqualTo(3L);
        assertThat(page1.items()).extracting(DefinitionRevision::revisionNo).containsExactly(3L, 2L);

        PageResult<DefinitionRevision> onlyUpdates = revStore.query(new DefinitionRevisionQuery(
                TenantScope.DEFAULT_ID, v0.id(), "daily-sync", DefinitionRevisionAction.UPDATE, 1, 10));
        assertThat(onlyUpdates.total()).isEqualTo(1L);
        assertThat(onlyUpdates.items().get(0).revisionNo()).isEqualTo(2L);
        assertThat(revStore.findLatest(v0.id())).isPresent()
                .get().extracting(DefinitionRevision::revisionNo).isEqualTo(3L);
        assertThat(revStore.findByRevisionNo(v0.id(), 2L)).isPresent()
                .get().extracting(DefinitionRevision::reason).isEqualTo("调大重试次数");

        // 5. 外部事务内回滚：定义更新与修订写入同时回滚；外部事务内唯一键冲突不污染外层事务
        try {
            provider.runInTransaction(() -> {
                // 唯一键冲突走 Savepoint 局部回滚，外层事务仍健康
                assertThat(defStore.insertIfAbsentWithRevision(
                        sampleDef(ids.generate(), "daily-sync", 9, true, 0L, nowMs + 4_000L),
                        createDraft)).isFalse();
                // 更新后再整体回滚，定义和修订数都不应改变
                JobDefinition v3 = sampleDef(v0.id(), "daily-sync", 9, false, 3L, nowMs + 4_000L);
                assertThat(defStore.updateWithRevision(v3, 2L, DefinitionRevisionDraft.of(
                        ids.generate(), DefinitionRevisionAction.UPDATE, null, "将回滚", "ops",
                        v2Disabled, v3, nowMs + 4_000L, jsonCodec))).isTrue();
                throw new IllegalStateException("mock rollback");
            });
        } catch (IllegalStateException expected) {
            assertThat(expected.getMessage()).isEqualTo("mock rollback");
        }
        assertThat(defStore.findByKey(TenantScope.DEFAULT_ID, "daily-sync").orElseThrow().maxRetries()).isEqualTo(3);
        assertThat(revStore.findAllByDefinitionId(v0.id())).hasSize(3);

        // 6. 删除定义后以同名重建，新定义历史从 revision_no = 1 起步且不混入已删旧定义历史
        assertThat(defStore.deleteByKeyIfNoActive(TenantScope.DEFAULT_ID, "daily-sync")).isTrue();
        JobDefinition recreated = sampleDef(ids.generate(), "daily-sync", 1, true, 0L, nowMs + 5_000L);
        assertThat(defStore.insertIfAbsentWithRevision(recreated, DefinitionRevisionDraft.of(
                ids.generate(), DefinitionRevisionAction.CREATE, null, "重建定义", "alice",
                null, recreated, nowMs + 5_000L, jsonCodec))).isTrue();
        List<DefinitionRevision> recreatedRevs = revStore.findAllByDefinitionId(recreated.id());
        assertThat(recreatedRevs).hasSize(1);
        assertThat(recreatedRevs.get(0).revisionNo()).isEqualTo(1L);
        assertThat(recreatedRevs.get(0).reason()).isEqualTo("重建定义");
    }

    private static JdbcDataSource createH2() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_rev_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static JobDefinition sampleDef(String id,
                                           String key,
                                           int maxRetries,
                                           boolean enabled,
                                           long version,
                                           long nowMs) {
        return new JobDefinition(
                id,
                TenantScope.DEFAULT_ID,
                key,
                "default",
                "demo-handler",
                "测试定义",
                "desc",
                TriggerType.CRON,
                "{\"cron\":\"0 0 9 * * *\",\"zoneId\":\"UTC\"}",
                null,
                null,
                OverlappingPolicy.SKIP,
                MisfirePolicy.IGNORE,
                60_000L,
                0,
                0,
                0,
                maxRetries,
                5_000L,
                1,
                0L,
                enabled,
                enabled ? nowMs + 60_000L : null,
                null,
                0,
                1,
                300_000L,
                null,
                0,
                null,
                DefinitionSource.API,
                "alice",
                version,
                nowMs,
                nowMs,
                ExecutionMode.CLUSTER
        );
    }
}
