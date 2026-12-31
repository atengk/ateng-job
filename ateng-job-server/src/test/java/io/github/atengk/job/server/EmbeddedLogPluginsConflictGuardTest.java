package io.github.atengk.job.server;

import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.RetentionStore;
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
 * 独立嵌入式宿主同时引入 Loki 与 S3 日志插件时的自动装配互斥守卫联合回归测试。
 *
 * <p>刻意脱离 {@link AtengJobServerApplication}，仅加载 {@link AtengJobLokiLogAutoConfiguration}、
 * {@link AtengJobS3LogAutoConfiguration} 与 {@link AtengJobAutoConfiguration}，验证双插件共存时
 * 无论自动装配顺序如何，双开均能直接抛出 {@link IllegalStateException} 且无 Bean 覆盖冲突，
 * 单开与默认关闭回落 JDBC 行为保持不变。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
class EmbeddedLogPluginsConflictGuardTest {

    private final ApplicationContextRunner lokiFirstRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtengJobLokiLogAutoConfiguration.class,
                    AtengJobS3LogAutoConfiguration.class,
                    AtengJobAutoConfiguration.class))
            .withBean(DataSource.class, EmbeddedLogPluginsConflictGuardTest::createH2DataSource)
            .withPropertyValues(
                    "ateng.job.console.enabled=false",
                    "ateng.job.scheduler.enabled=false",
                    "ateng.job.worker.enabled=false");

    private final ApplicationContextRunner s3FirstRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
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
        lokiFirstRunner.withPropertyValues(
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
        s3FirstRunner.withPropertyValues(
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
        s3FirstRunner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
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
        lokiFirstRunner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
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

        s3FirstRunner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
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
    }

    @Test
    void activatesOnlyLokiWhenLokiEnabledAndS3Disabled() {
        lokiFirstRunner.withPropertyValues(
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
        s3FirstRunner.withPropertyValues(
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
        lokiFirstRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(JobLogStore.class);
            assertThat(context.getBean(JobLogStore.class)).isInstanceOf(JdbcJobLogStore.class);
            assertThat(context.getBean(RetentionStore.class)).isInstanceOf(JdbcRetentionStore.class);
            assertThat(context).doesNotHaveBean("atengJobS3ArchiveEventSink");
        });
    }

    @Test
    void skipsConflictGuardWhenGlobalAtengJobIsDisabledEvenIfBothEnabled() {
        lokiFirstRunner.withPropertyValues(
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
