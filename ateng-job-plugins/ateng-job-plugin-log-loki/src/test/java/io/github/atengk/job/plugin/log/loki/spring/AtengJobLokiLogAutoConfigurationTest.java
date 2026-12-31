package io.github.atengk.job.plugin.log.loki.spring;

import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.plugin.log.loki.LokiJobLogStore;
import io.github.atengk.job.plugin.log.loki.LokiLogStoreConfig;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AtengJobLokiLogAutoConfiguration} 条件装配、优先级覆盖、总开关联动与属性绑定单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AtengJobLokiLogAutoConfigurationTest {

    private final ApplicationContextRunner baseRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtengJobLokiLogAutoConfiguration.class,
                    AtengJobAutoConfiguration.class))
            .withUserConfiguration(TestDataSourceConfig.class)
            .withPropertyValues(
                    "ateng.job.console.enabled=false",
                    "ateng.job.scheduler.enabled=false",
                    "ateng.job.worker.enabled=false");

    @Test
    void staysDisabledByDefaultAndWhenGlobalAtengJobDisabled() {
        baseRunner.run(context -> {
            assertThat(context).hasSingleBean(JobLogStore.class);
            assertThat(context.getBean(JobLogStore.class)).isInstanceOf(JdbcJobLogStore.class);
            assertThat(context).doesNotHaveBean(LokiJobLogStore.class);
        });

        baseRunner.withPropertyValues(
                "ateng.job.enabled=false",
                "ateng.job.log.loki.enabled=true"
        ).run(context -> {
            assertThat(context).doesNotHaveBean(LokiJobLogStore.class);
            assertThat(context).doesNotHaveBean(JobLogStore.class);
        });
    }

    @Test
    void replacesJdbcJobLogStoreWithLokiWhenEnabledAndBindsAllProperties() {
        baseRunner.withPropertyValues(
                "ateng.job.log.loki.enabled=true",
                "ateng.job.log.loki.endpoint=https://loki.internal:3100/gw",
                "ateng.job.log.loki.scope-org-id=tenant-prod",
                "ateng.job.log.loki.auth-mode=BEARER",
                "ateng.job.log.loki.bearer-token=test-bearer-token",
                "ateng.job.log.loki.service-label=ateng-job-prod",
                "ateng.job.log.loki.default-worker-group=orders",
                "ateng.job.log.loki.gzip-enabled=false",
                "ateng.job.log.loki.websocket-tail-enabled=false",
                "ateng.job.log.loki.max-push-retries=2",
                "ateng.job.log.loki.max-lines-per-execution=10000",
                "ateng.job.log.loki.tail-poll-interval=250ms"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(JobLogStore.class);
            assertThat(context).hasSingleBean(LokiJobLogStore.class);
            assertThat(context).doesNotHaveBean(JdbcJobLogStore.class);

            LokiLogStoreConfig cfg = context.getBean(LokiJobLogStore.class).config();
            assertThat(cfg.endpoint()).isEqualTo("https://loki.internal:3100/gw");
            assertThat(cfg.scopeOrgId()).isEqualTo("tenant-prod");
            assertThat(cfg.authMode()).isEqualTo(LokiLogStoreConfig.AuthMode.BEARER);
            assertThat(cfg.serviceLabel()).isEqualTo("ateng-job-prod");
            assertThat(cfg.defaultWorkerGroup()).isEqualTo("orders");
            assertThat(cfg.gzipEnabled()).isFalse();
            assertThat(cfg.websocketTailEnabled()).isFalse();
            assertThat(cfg.maxPushRetries()).isEqualTo(2);
            assertThat(cfg.maxLinesPerExecution()).isEqualTo(10_000);
            assertThat(cfg.tailPollInterval()).isEqualTo(Duration.ofMillis(250));
        });
    }

    @Test
    void backsOffWhenUserProvidesCustomJobLogStoreBean() {
        JobLogStore custom = new JobLogStore() {
            @Override
            public void appendBatch(List<io.github.atengk.job.core.model.ExecutionLogEntry> entries) {
            }

            @Override
            public List<io.github.atengk.job.core.model.ExecutionLogEntry> query(
                    String executionId, int attempt, long afterSeq, int limit) {
                return List.of();
            }
        };
        baseRunner.withBean(JobLogStore.class, () -> custom)
                .withPropertyValues("ateng.job.log.loki.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(JobLogStore.class);
                    assertThat(context.getBean(JobLogStore.class)).isSameAs(custom);
                    assertThat(context).doesNotHaveBean(LokiJobLogStore.class);
                });
    }

    @Test
    void failsFastWithIllegalStateExceptionWhenLokiConflictsWithAnyOtherExternalLogBackend() {
        for (String[] pair : new String[][]{
                {"ateng.job.log.s3.enabled=true", "ATENG_JOB_LOG_S3_ENABLED"},
                {"ateng.job.log.es.enabled=true", "ATENG_JOB_LOG_ES_ENABLED"},
                {"ateng.job.log.clickhouse.enabled=true", "ATENG_JOB_LOG_CLICKHOUSE_ENABLED"}
        }) {
            baseRunner.withPropertyValues(
                    "ateng.job.log.loki.enabled=true",
                    pair[0]
            ).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("不能同时启用多个外置日志存储插件")
                        .hasMessageContaining("ateng.job.log.loki.enabled=true")
                        .hasMessageContaining("ATENG_JOB_LOG_LOKI_ENABLED")
                        .hasMessageContaining(pair[0])
                        .hasMessageContaining(pair[1]);
            });
        }
    }

    @Test
    void failsFastWhenBothLokiAndS3AreEnabledEvenWithCustomJobLogStoreBean() {
        JobLogStore custom = new JobLogStore() {
            @Override
            public void appendBatch(List<io.github.atengk.job.core.model.ExecutionLogEntry> entries) {
            }

            @Override
            public List<io.github.atengk.job.core.model.ExecutionLogEntry> query(
                    String executionId, int attempt, long afterSeq, int limit) {
                return List.of();
            }
        };
        baseRunner.withBean(JobLogStore.class, () -> custom)
                .withPropertyValues(
                        "ateng.job.log.loki.enabled=true",
                        "ateng.job.log.s3.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("Loki")
                            .hasMessageContaining("S3");
                });
    }

    @Test
    void skipsConflictGuardWhenGlobalAtengJobIsDisabled() {
        baseRunner.withPropertyValues(
                "ateng.job.enabled=false",
                "ateng.job.log.loki.enabled=true",
                "ateng.job.log.s3.enabled=true"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(JobLogStore.class);
            assertThat(context).doesNotHaveBean(LokiJobLogStore.class);
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class TestDataSourceConfig {
        @Bean
        DataSource dataSource() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:ateng_job_loki_auto_" + UUID.randomUUID().toString().replace("-", "")
                    + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            return ds;
        }
    }
}
