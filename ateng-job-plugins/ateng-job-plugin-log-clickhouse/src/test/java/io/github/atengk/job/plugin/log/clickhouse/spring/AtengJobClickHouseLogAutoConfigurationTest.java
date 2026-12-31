package io.github.atengk.job.plugin.log.clickhouse.spring;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.core.spi.SearchableJobLogStore;
import io.github.atengk.job.plugin.log.clickhouse.ClickHouseJobLogStore;
import io.github.atengk.job.plugin.log.clickhouse.ClickHouseLogStoreConfig;
import io.github.atengk.job.plugin.log.clickhouse.ClickHouseLogStoreMetrics;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import javax.net.ssl.SSLContext;
import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AtengJobClickHouseLogAutoConfiguration} 条件装配、总开关联动、配置属性绑定、自定义 TLS 注入、
 * Micrometer 指标软桥接、自定义退让与四外置日志后端互斥快失败守卫测试。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class AtengJobClickHouseLogAutoConfigurationTest {

    private final ApplicationContextRunner baseRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtengJobClickHouseLogAutoConfiguration.class,
                    AtengJobAutoConfiguration.class))
            .withUserConfiguration(TestDataSourceConfig.class)
            .withPropertyValues(
                    "ateng.job.console.enabled=false",
                    "ateng.job.scheduler.enabled=false",
                    "ateng.job.worker.enabled=false");

    @Test
    void staysDisabledByDefaultAndRespectsGlobalToggle() {
        baseRunner.run(context -> {
            assertThat(context).hasSingleBean(JobLogStore.class);
            assertThat(context.getBean(JobLogStore.class)).isInstanceOf(JdbcJobLogStore.class);
            assertThat(context).doesNotHaveBean(ClickHouseJobLogStore.class);
        });

        baseRunner.withPropertyValues(
                "ateng.job.enabled=false",
                "ateng.job.log.clickhouse.enabled=true"
        ).run(context -> {
            assertThat(context).doesNotHaveBean(ClickHouseJobLogStore.class);
            assertThat(context).doesNotHaveBean(JobLogStore.class);
        });
    }

    @Test
    void wiresClickHouseJobLogStoreWithCustomTlsPropertiesMicrometerAndFlushEventSink() throws Exception {
        SSLContext customTls = SSLContext.getDefault();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        baseRunner
                .withBean(ClickHouseSslContextProvider.class, () -> () -> customTls)
                .withBean(MeterRegistry.class, () -> registry)
                .withPropertyValues(
                        "ateng.job.virtual-threads=true",
                        "ateng.job.log.clickhouse.enabled=true",
                        "ateng.job.log.clickhouse.endpoints[0]=https://ch-1.internal:8443",
                        "ateng.job.log.clickhouse.endpoints[1]=https://ch-2.internal:8443",
                        "ateng.job.log.clickhouse.auth-mode=CLICKHOUSE_KEY",
                        "ateng.job.log.clickhouse.username=ateng_writer",
                        "ateng.job.log.clickhouse.clickhouse-key=ch-key-token",
                        "ateng.job.log.clickhouse.database=ateng_logs",
                        "ateng.job.log.clickhouse.table=prod_job_logs",
                        "ateng.job.log.clickhouse.ttl-days=90",
                        "ateng.job.log.clickhouse.tenant-partition-buckets=8",
                        "ateng.job.log.clickhouse.queue-capacity=4096",
                        "ateng.job.log.clickhouse.bulk-batch-size=250"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(JobLogStore.class);
                    assertThat(context).hasSingleBean(SearchableJobLogStore.class);
                    assertThat(context).hasSingleBean(ClickHouseJobLogStore.class);
                    assertThat(context).hasBean("atengJobClickHouseLogFlushEventSink");
                    assertThat(context.getBean("atengJobClickHouseLogFlushEventSink"))
                            .isInstanceOf(ExecutionEventSink.class);

                    ClickHouseJobLogStore store = context.getBean(ClickHouseJobLogStore.class);
                    ClickHouseLogStoreConfig cfg = store.config();
                    assertThat(cfg.endpoints())
                            .containsExactly("https://ch-1.internal:8443", "https://ch-2.internal:8443");
                    assertThat(cfg.authMode()).isEqualTo(ClickHouseLogStoreConfig.AuthMode.CLICKHOUSE_KEY);
                    assertThat(cfg.sslContext()).isSameAs(customTls);
                    assertThat(cfg.database()).isEqualTo("ateng_logs");
                    assertThat(cfg.table()).isEqualTo("prod_job_logs");
                    assertThat(cfg.ttlDays()).isEqualTo(90);
                    assertThat(cfg.tenantPartitionBuckets()).isEqualTo(8);
                    assertThat(cfg.queueCapacity()).isEqualTo(4096);
                    assertThat(cfg.bulkBatchSize()).isEqualTo(250);
                    assertThat(cfg.virtualThreads()).isTrue();

                    assertThat(registry.find("ateng.job.log.clickhouse.queue.size").gauge()).isNotNull();
                    assertThat(registry.find("ateng.job.log.clickhouse.enqueued").counter()).isNotNull();
                });
    }

    @Test
    void worksCleanlyWithoutMicrometerOnClasspath() {
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader(MeterRegistry.class))
                .withConfiguration(AutoConfigurations.of(AtengJobClickHouseLogAutoConfiguration.class))
                .withPropertyValues(
                        "ateng.job.log.clickhouse.enabled=true",
                        "ateng.job.log.clickhouse.endpoint=http://127.0.0.1:18123"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ClickHouseJobLogStore.class);
                });
    }

    @Test
    void failsFastWhenConflictingWithOtherExternalLogBackends() {
        for (String otherProp : new String[]{
                "ateng.job.log.loki.enabled=true",
                "ateng.job.log.s3.enabled=true",
                "ateng.job.log.es.enabled=true"}) {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(AtengJobClickHouseLogAutoConfiguration.class))
                    .withPropertyValues(
                            "ateng.job.log.clickhouse.enabled=true",
                            otherProp
                    )
                    .run(context -> {
                        assertThat(context).hasFailed();
                        assertThat(context.getStartupFailure())
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("不能同时启用多个外置日志存储插件");
                    });
        }

        // 环境变量宽松绑定触发 ClickHouse + ES 启动期冲突
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobClickHouseLogAutoConfiguration.class))
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("testChEsEnv", Map.of(
                                "ATENG_JOB_LOG_CLICKHOUSE_ENABLED", "true",
                                "ATENG_JOB_LOG_ES_ENABLED", "true"
                        ))
                ))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("ATENG_JOB_LOG_CLICKHOUSE_ENABLED")
                            .hasMessageContaining("ATENG_JOB_LOG_ES_ENABLED");
                });
    }

    @Test
    void backsOffWhenCustomJobLogStoreProvidedAndHonorsMetricsToggleAndOverride() {
        JobLogStore customStore = new JobLogStore() {
            @Override
            public void appendBatch(List<ExecutionLogEntry> entries) {
            }

            @Override
            public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
                return List.of();
            }

            @Override
            public AutoCloseable tail(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
                return () -> {
                };
            }
        };

        baseRunner
                .withBean(JobLogStore.class, () -> customStore)
                .withPropertyValues("ateng.job.log.clickhouse.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(JobLogStore.class);
                    assertThat(context.getBean(JobLogStore.class)).isSameAs(customStore);
                    assertThat(context).doesNotHaveBean(ClickHouseJobLogStore.class);
                    assertThat(context).doesNotHaveBean("atengJobClickHouseLogFlushEventSink");
                });

        SimpleMeterRegistry disabledMetricsRegistry = new SimpleMeterRegistry();
        baseRunner
                .withBean(MeterRegistry.class, () -> disabledMetricsRegistry)
                .withPropertyValues(
                        "ateng.job.log.clickhouse.enabled=true",
                        "ateng.job.metrics.enabled=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(ClickHouseJobLogStore.class);
                    assertThat(disabledMetricsRegistry.find("ateng.job.log.clickhouse.enqueued").counter()).isNull();
                });

        ClickHouseLogStoreMetrics customMetrics = new ClickHouseLogStoreMetrics() {
        };
        baseRunner
                .withBean(ClickHouseLogStoreMetrics.class, () -> customMetrics)
                .withPropertyValues("ateng.job.log.clickhouse.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(ClickHouseLogStoreMetrics.class);
                    assertThat(context.getBean(ClickHouseLogStoreMetrics.class)).isSameAs(customMetrics);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class TestDataSourceConfig {
        @Bean
        DataSource dataSource() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:ateng_job_ch_auto_" + UUID.randomUUID().toString().replace("-", "")
                    + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            return ds;
        }
    }
}
