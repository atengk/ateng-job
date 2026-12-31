package io.github.atengk.job.plugin.log.s3.spring;

import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.RetentionStore;
import io.github.atengk.job.plugin.log.s3.S3ArchivingRetentionStore;
import io.github.atengk.job.plugin.log.s3.S3JobLogStore;
import io.github.atengk.job.plugin.log.s3.S3LogStoreConfig;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AtengJobS3LogAutoConfiguration} Spring Boot 自动装配开关、优先级覆盖与零循环依赖单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AtengJobS3LogAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtengJobS3LogAutoConfiguration.class,
                    AtengJobAutoConfiguration.class))
            .withBean(DataSource.class, AtengJobS3LogAutoConfigurationTest::createH2DataSource);

    @Test
    void staysDisabledByDefaultAndKeepsJdbcJobLogStoreAndJdbcRetentionStore() {
        contextRunner
                .withPropertyValues(
                        "ateng.job.console.enabled=false",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(JobLogStore.class);
                    assertThat(context.getBean(JobLogStore.class)).isInstanceOf(JdbcJobLogStore.class);
                    assertThat(context).hasSingleBean(RetentionStore.class);
                    assertThat(context.getBean(RetentionStore.class)).isInstanceOf(JdbcRetentionStore.class);
                    assertThat(context).doesNotHaveBean("atengJobS3ArchiveEventSink");
                });
    }

    @Test
    void staysDisabledWhenGlobalAtengJobIsDisabled() {
        contextRunner
                .withPropertyValues(
                        "ateng.job.enabled=false",
                        "ateng.job.log.s3.enabled=true",
                        "ateng.job.log.s3.bucket=ateng-logs",
                        "ateng.job.log.s3.access-key=ak",
                        "ateng.job.log.s3.secret-key=sk"
                )
                .run(context -> {
                    assertThat(context).doesNotHaveBean(JobLogStore.class);
                    assertThat(context).doesNotHaveBean(RetentionStore.class);
                    assertThat(context).doesNotHaveBean("atengJobS3ArchiveEventSink");
                });
    }

    @Test
    void overridesJobLogStoreAndRetentionStoreAndRegistersArchiveEventSinkWhenEnabled() {
        contextRunner
                .withPropertyValues(
                        "ateng.job.console.enabled=false",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.log.s3.enabled=true",
                        "ateng.job.log.s3.endpoint=https://s3.us-east-1.amazonaws.com",
                        "ateng.job.log.s3.region=us-east-1",
                        "ateng.job.log.s3.bucket=ateng-prod-logs",
                        "ateng.job.log.s3.key-prefix=prod",
                        "ateng.job.log.s3.access-key=ak-demo",
                        "ateng.job.log.s3.secret-key=sk-demo",
                        "ateng.job.log.s3.addressing-style=VIRTUAL_HOSTED_STYLE",
                        "ateng.job.log.s3.segment-archive-threshold=5000"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(JobLogStore.class);
                    assertThat(context.getBean(JobLogStore.class)).isInstanceOf(S3JobLogStore.class);
                    assertThat(context).hasSingleBean(RetentionStore.class);
                    assertThat(context.getBean(RetentionStore.class)).isInstanceOf(S3ArchivingRetentionStore.class);
                    assertThat(context).hasBean("atengJobS3ArchiveEventSink");
                    // 原有默认告警日志 ExecutionEventSink 仍与归档监听器并存，由 CompositeExecutionEventSink 聚合
                    assertThat(context.getBeansOfType(ExecutionEventSink.class)).hasSizeGreaterThanOrEqualTo(2);

                    S3LogStoreConfig cfg = context.getBean(S3JobLogStore.class).config();
                    assertThat(cfg.bucket()).isEqualTo("ateng-prod-logs");
                    assertThat(cfg.keyPrefix()).isEqualTo("prod");
                    assertThat(cfg.addressingStyle()).isEqualTo(S3LogStoreConfig.AddressingStyle.VIRTUAL_HOSTED_STYLE);
                    assertThat(cfg.segmentArchiveThreshold()).isEqualTo(5000);
                });
    }

    @Test
    void failsFastWithIllegalStateExceptionWhenS3ConflictsWithAnyOtherExternalLogBackend() {
        for (String[] pair : new String[][]{
                {"ateng.job.log.loki.enabled=true", "ATENG_JOB_LOG_LOKI_ENABLED"},
                {"ateng.job.log.es.enabled=true", "ATENG_JOB_LOG_ES_ENABLED"},
                {"ateng.job.log.clickhouse.enabled=true", "ATENG_JOB_LOG_CLICKHOUSE_ENABLED"}
        }) {
            contextRunner
                    .withPropertyValues(
                            "ateng.job.console.enabled=false",
                            "ateng.job.scheduler.enabled=false",
                            "ateng.job.worker.enabled=false",
                            "ateng.job.log.s3.enabled=true",
                            pair[0]
                    )
                    .run(context -> {
                        assertThat(context).hasFailed();
                        assertThat(context.getStartupFailure())
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("不能同时启用多个外置日志存储插件")
                                .hasMessageContaining("ateng.job.log.s3.enabled=true")
                                .hasMessageContaining("ATENG_JOB_LOG_S3_ENABLED")
                                .hasMessageContaining(pair[0])
                                .hasMessageContaining(pair[1]);
                    });
        }
    }

    @Test
    void failsFastWhenBothS3AndLokiAreEnabledEvenWithCustomJobLogStoreBean() {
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
        contextRunner
                .withBean(JobLogStore.class, () -> custom)
                .withPropertyValues(
                        "ateng.job.console.enabled=false",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.log.s3.enabled=true",
                        "ateng.job.log.loki.enabled=true"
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
        contextRunner
                .withPropertyValues(
                        "ateng.job.enabled=false",
                        "ateng.job.log.s3.enabled=true",
                        "ateng.job.log.loki.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(JobLogStore.class);
                    assertThat(context).doesNotHaveBean(RetentionStore.class);
                });
    }

    private static DataSource createH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_s3_auto_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }
}
