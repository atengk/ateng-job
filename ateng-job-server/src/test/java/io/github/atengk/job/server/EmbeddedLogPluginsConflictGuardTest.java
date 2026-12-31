package io.github.atengk.job.server;

import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.SearchableJobLogStore;
import io.github.atengk.job.core.store.RetentionStore;
import io.github.atengk.job.plugin.log.clickhouse.ClickHouseJobLogStore;
import io.github.atengk.job.plugin.log.clickhouse.spring.AtengJobClickHouseLogAutoConfiguration;
import io.github.atengk.job.plugin.log.es.EsJobLogStore;
import io.github.atengk.job.plugin.log.es.spring.AtengJobEsLogAutoConfiguration;
import io.github.atengk.job.plugin.log.loki.LokiJobLogStore;
import io.github.atengk.job.plugin.log.loki.spring.AtengJobLokiLogAutoConfiguration;
import io.github.atengk.job.plugin.log.s3.S3ArchivingRetentionStore;
import io.github.atengk.job.plugin.log.s3.S3JobLogStore;
import io.github.atengk.job.plugin.log.s3.spring.AtengJobS3LogAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 独立嵌入式宿主同时引入四款外置日志插件（Loki / S3 / Elasticsearch / ClickHouse）时的自动装配互斥守卫联合回归测试。
 *
 * <p>刻意脱离 {@link AtengJobServerApplication}，仅加载四款日志插件自动配置类与 {@link AtengJobAutoConfiguration}，
 * 验证四插件共存时无论自动装配顺序如何，任意两开或多开均直接抛出 {@link IllegalStateException} 且无 Bean 覆盖冲突，
 * 单开任一后端与默认关闭回落 JDBC 行为保持不变。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
class EmbeddedLogPluginsConflictGuardTest {

    private final ApplicationContextRunner forwardOrderRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtengJobLokiLogAutoConfiguration.class,
                    AtengJobS3LogAutoConfiguration.class,
                    AtengJobEsLogAutoConfiguration.class,
                    AtengJobClickHouseLogAutoConfiguration.class,
                    AtengJobAutoConfiguration.class))
            .withBean(DataSource.class, EmbeddedLogPluginsConflictGuardTest::createH2DataSource)
            .withPropertyValues(
                    "ateng.job.console.enabled=false",
                    "ateng.job.scheduler.enabled=false",
                    "ateng.job.worker.enabled=false");

    private final ApplicationContextRunner reverseOrderRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtengJobClickHouseLogAutoConfiguration.class,
                    AtengJobEsLogAutoConfiguration.class,
                    AtengJobS3LogAutoConfiguration.class,
                    AtengJobLokiLogAutoConfiguration.class,
                    AtengJobAutoConfiguration.class))
            .withBean(DataSource.class, EmbeddedLogPluginsConflictGuardTest::createH2DataSource)
            .withPropertyValues(
                    "ateng.job.console.enabled=false",
                    "ateng.job.scheduler.enabled=false",
                    "ateng.job.worker.enabled=false");

    @Test
    void failsFastWhenBothEnabledRegardlessOfAutoConfigurationOrder() {
        // 1. Loki 在前、S3 在后（标准配置键）
        forwardOrderRunner.withPropertyValues(
                "ateng.job.log.loki.enabled=true",
                "ateng.job.log.s3.enabled=true"
        ).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Loki")
                    .hasMessageContaining("S3");
        });

        // 2. S3 在前、Loki 在后（标准配置键，验证两套 BeanFactoryPostProcessor 独立命名零 BeanDefinitionOverrideException）
        reverseOrderRunner.withPropertyValues(
                "ateng.job.log.loki.enabled=true",
                "ateng.job.log.s3.enabled=true"
        ).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Loki")
                    .hasMessageContaining("S3");
        });

        // 3. 模拟操作系统环境变量注入（SystemEnvironmentPropertySource 宽松绑定，无须 application.yml 占位符）
        reverseOrderRunner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("testSystemEnv", Map.of(
                        "ATENG_JOB_LOG_LOKI_ENABLED", "true",
                        "ATENG_JOB_LOG_S3_ENABLED", "true"
                ))
        )).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Loki")
                    .hasMessageContaining("S3");
        });

        // 4. 覆盖四外置日志插件交叉组合（Loki + ES、S3 + ClickHouse）同样启动期快失败
        forwardOrderRunner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("testLokiEsEnv", Map.of(
                        "ATENG_JOB_LOG_LOKI_ENABLED", "true",
                        "ATENG_JOB_LOG_ES_ENABLED", "true"
                ))
        )).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Loki")
                    .hasMessageContaining("Elasticsearch/OpenSearch");
        });

        reverseOrderRunner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("testS3ClickHouseEnv", Map.of(
                        "ATENG_JOB_LOG_S3_ENABLED", "true",
                        "ATENG_JOB_LOG_CLICKHOUSE_ENABLED", "true"
                ))
        )).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("S3")
                    .hasMessageContaining("ClickHouse");
        });

        // 5. ES + ClickHouse 互斥冲突（验证正向与反向自动装配顺序均零 Bean 覆盖冲突）
        forwardOrderRunner.withPropertyValues(
                "ateng.job.log.es.enabled=true",
                "ateng.job.log.clickhouse.enabled=true"
        ).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Elasticsearch/OpenSearch")
                    .hasMessageContaining("ClickHouse");
        });

        reverseOrderRunner.withPropertyValues(
                "ateng.job.log.es.enabled=true",
                "ateng.job.log.clickhouse.enabled=true"
        ).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Elasticsearch/OpenSearch")
                    .hasMessageContaining("ClickHouse");
        });
    }

    @Test
    void activatesOnlyEsWhenEsEnabledAndOthersDisabled() {
        forwardOrderRunner.withPropertyValues(
                "ateng.job.log.es.enabled=true",
                "ateng.job.log.es.endpoint=http://127.0.0.1:9200",
                "ateng.job.log.es.auto-create-template=false"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(JobLogStore.class);
            assertThat(context.getBean(JobLogStore.class)).isInstanceOf(EsJobLogStore.class);
            assertThat(context.getBean(JobLogStore.class)).isInstanceOf(SearchableJobLogStore.class);
            assertThat(context).hasBean("atengJobEsLogFlushEventSink");
            assertThat(context).doesNotHaveBean("atengJobClickHouseLogFlushEventSink");
        });
    }

    @Test
    void activatesOnlyClickHouseWhenClickHouseEnabledAndOthersDisabled() {
        reverseOrderRunner.withPropertyValues(
                "ateng.job.log.clickhouse.enabled=true",
                "ateng.job.log.clickhouse.endpoint=http://127.0.0.1:8123",
                "ateng.job.log.clickhouse.auto-create-table=false"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(JobLogStore.class);
            assertThat(context.getBean(JobLogStore.class)).isInstanceOf(ClickHouseJobLogStore.class);
            assertThat(context.getBean(JobLogStore.class)).isInstanceOf(SearchableJobLogStore.class);
            assertThat(context).hasBean("atengJobClickHouseLogFlushEventSink");
            assertThat(context).doesNotHaveBean("atengJobEsLogFlushEventSink");
        });
    }

    @Test
    void activatesOnlyLokiWhenLokiEnabledAndS3Disabled() {
        forwardOrderRunner.withPropertyValues(
                "ateng.job.log.loki.enabled=true",
                "ateng.job.log.s3.enabled=false"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(JobLogStore.class);
            assertThat(context.getBean(JobLogStore.class)).isInstanceOf(LokiJobLogStore.class);
            assertThat(context.getBean(RetentionStore.class)).isInstanceOf(JdbcRetentionStore.class);
            assertThat(context).doesNotHaveBean("atengJobS3ArchiveEventSink");
        });
    }

    @Test
    void activatesOnlyS3WhenS3EnabledAndLokiDisabled() {
        reverseOrderRunner.withPropertyValues(
                "ateng.job.log.loki.enabled=false",
                "ateng.job.log.s3.enabled=true",
                "ateng.job.log.s3.bucket=ateng-embedded-logs",
                "ateng.job.log.s3.access-key=YOUR_S3_ACCESS_KEY",
                "ateng.job.log.s3.secret-key=YOUR_S3_SECRET_KEY"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(JobLogStore.class);
            assertThat(context.getBean(JobLogStore.class)).isInstanceOf(S3JobLogStore.class);
            assertThat(context.getBean(RetentionStore.class)).isInstanceOf(S3ArchivingRetentionStore.class);
            assertThat(context).hasBean("atengJobS3ArchiveEventSink");
        });
    }

    @Test
    void fallsBackToJdbcWhenBothLogPluginsAreDisabled() {
        forwardOrderRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(JobLogStore.class);
            assertThat(context.getBean(JobLogStore.class)).isInstanceOf(JdbcJobLogStore.class);
            assertThat(context.getBean(RetentionStore.class)).isInstanceOf(JdbcRetentionStore.class);
            assertThat(context).doesNotHaveBean("atengJobS3ArchiveEventSink");
        });
    }

    @Test
    void skipsConflictGuardWhenGlobalAtengJobIsDisabledEvenIfBothEnabled() {
        forwardOrderRunner.withPropertyValues(
                "ateng.job.enabled=false",
                "ateng.job.log.loki.enabled=true",
                "ateng.job.log.s3.enabled=true"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(JobLogStore.class);
            assertThat(context).doesNotHaveBean(RetentionStore.class);
        });
    }

    private static DataSource createH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_embedded_log_guard_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }
}
