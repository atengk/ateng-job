package io.github.atengk.job.spring;

import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.sse.ExecutionLogStreamService;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.autoconfigure.AtengJobAdminWebAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobConsoleAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobSecurityBridgeAutoConfiguration;
import io.github.atengk.job.storage.jdbc.dialect.AbstractAnsiSqlDialect;
import io.github.atengk.job.storage.jdbc.dialect.AnsiSqlDialect;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.wakeup.PostgresListenWakeupNotifier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring Boot Starter 运行态加固集成测试：
 * 覆盖多 {@link DataSource} 优先绑定 {@code atengJobDataSource}（含 {@code @Primary} 共存与 PG 唤醒通道）、
 * 配置方言与 {@code @Bean SqlDialect} 覆写、多 {@link ExecutionEventSink} 聚合与故障隔离 + 告警/抑制/恢复 SLF4J 日志、
 * 嵌入式 {@code allow-all} 启动提醒与引擎启动诊断摘要日志。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@ExtendWith(OutputCaptureExtension.class)
class AtengJobRuntimeHardeningTest {

    private final ApplicationContextRunner baseRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DataSourceAutoConfiguration.class,
                    DataSourceTransactionManagerAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    AtengJobAutoConfiguration.class,
                    AtengJobConsoleAutoConfiguration.class
            ));

    private final WebApplicationContextRunner webRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DataSourceAutoConfiguration.class,
                    DataSourceTransactionManagerAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    AtengJobAutoConfiguration.class,
                    AtengJobConsoleAutoConfiguration.class,
                    AtengJobSecurityBridgeAutoConfiguration.class,
                    AtengJobAdminWebAutoConfiguration.class
            ));

    private static String uniqueH2Url(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    private static JdbcDataSource newH2DataSource(String prefix) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(uniqueH2Url(prefix));
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Configuration(proxyBeanMethods = false)
    static class MultiDataSourceConfig {

        @Bean(name = "bizDataSource")
        DataSource bizDataSource() {
            return newH2DataSource("biz");
        }

        @Bean(name = "atengJobDataSource")
        DataSource atengJobDataSource() {
            return newH2DataSource("ateng_dedicated");
        }
    }

    @Test
    void bindsDedicatedAtengJobDataSourceWhenMultipleDataSourcesExist(CapturedOutput output) {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        JacksonAutoConfiguration.class,
                        AtengJobAutoConfiguration.class,
                        AtengJobConsoleAutoConfiguration.class
                ))
                .withUserConfiguration(MultiDataSourceConfig.class)
                .withPropertyValues(
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(JobEngine.class);

                    // 调度表必须仅建在专用 atengJobDataSource 上，绝不污染业务库 bizDataSource
                    JdbcTemplate dedicatedJdbc = new JdbcTemplate(ctx.getBean("atengJobDataSource", DataSource.class));
                    JdbcTemplate bizJdbc = new JdbcTemplate(ctx.getBean("bizDataSource", DataSource.class));

                    Integer dedicatedTables = dedicatedJdbc.queryForObject(
                            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'ATENG_JOB_DEFINITION'",
                            Integer.class);
                    Integer bizTables = bizJdbc.queryForObject(
                            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'ATENG_JOB_DEFINITION'",
                            Integer.class);

                    assertThat(dedicatedTables).isEqualTo(1);
                    assertThat(bizTables).isZero();
                });

        assertThat(output.getAll())
                .contains("[AtengJob][DATASOURCE]")
                .contains("atengJobDataSource")
                .contains("dedicatedDataSource=true");

        // 当业务库标有 @Primary 且同时存在 atengJobDataSource 时，专用数据源仍优先胜出（含 PG 唤醒通道）
        AtomicInteger bizConnCalls = new AtomicInteger(0);
        AtomicInteger dedicatedConnCalls = new AtomicInteger(0);
        DataSource bizTrackingDs = trackingProxy(newH2DataSource("biz_pg_primary"), bizConnCalls);
        DataSource dedicatedTrackingDs = trackingProxy(newH2DataSource("ateng_pg_dedicated"), dedicatedConnCalls);

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        JacksonAutoConfiguration.class,
                        AtengJobAutoConfiguration.class,
                        AtengJobConsoleAutoConfiguration.class
                ))
                .withBean("bizDataSource", DataSource.class, () -> bizTrackingDs, bd -> bd.setPrimary(true))
                .withBean("atengJobDataSource", DataSource.class, () -> dedicatedTrackingDs)
                .withPropertyValues(
                        "ateng.job.storage.dialect=postgresql",
                        "ateng.job.schema.auto-migrate=false",
                        "ateng.job.clock.db-synced=false",
                        "ateng.job.wakeup.postgres-listen-enabled=true",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=false",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    ScheduleWakeupNotifier notifier = ctx.getBean(ScheduleWakeupNotifier.class);
                    assertThat(notifier).isInstanceOf(PostgresListenWakeupNotifier.class);
                    notifier.notifyDue("default");
                    assertThat(dedicatedConnCalls.get()).isGreaterThan(0);
                    assertThat(bizConnCalls.get()).isZero();
                });
    }

    private static DataSource trackingProxy(DataSource delegate, AtomicInteger counter) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        counter.incrementAndGet();
                    }
                    return method.invoke(delegate, args);
                });
    }

    @Test
    void supportsConfiguredStorageDialectAndCustomDialectBeanOverride() {
        // 1. 配置级指定 ansi 通用方言
        baseRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("ansi_cfg"),
                        "ateng.job.storage.dialect=ansi",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(SqlDialect.class)).isInstanceOf(AnsiSqlDialect.class);
                });

        // 2. 宿主声明 @Bean SqlDialect 直接接管（优先于配置与自动探测）
        SqlDialect customBean = new AbstractAnsiSqlDialect() {
            @Override
            public String name() {
                return "host-custom-db";
            }

            @Override
            public Optional<String> loadDdlScript(String version) {
                return Optional.of(JdbcSchemaMigrator.loadScript(new AnsiSqlDialect(), version));
            }
        };
        baseRunner.withBean(SqlDialect.class, () -> customBean)
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("custom_bean"),
                        "ateng.job.storage.dialect=mysql",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(SqlDialect.class)).isSameAs(customBean);
                    assertThat(ctx.getBean(SqlDialect.class).name()).isEqualTo("host-custom-db");
                });
    }

    @Test
    void aggregatesMultipleEventSinksWithFaultIsolationAndLogsAlertsByDefault(CapturedOutput output) throws Exception {
        List<ExecutionEventType> healthySinkEvents = new CopyOnWriteArrayList<>();
        CountDownLatch alertLatch = new CountDownLatch(1);
        CountDownLatch secondFailLatch = new CountDownLatch(2);
        CountDownLatch recoveredLatch = new CountDownLatch(1);
        AtomicBoolean shouldFail = new AtomicBoolean(true);

        SimpleJobHandler toggleHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "multi-sink-failing-job";
            }

            @Override
            public JobResult execute(JobContext context) {
                return shouldFail.get()
                        ? JobResult.failed("SIM_FAIL", "simulated failure for alert")
                        : JobResult.ok("back-to-normal");
            }
        };

        baseRunner
                .withBean("faultySink", ExecutionEventSink.class, () -> event -> {
                    throw new RuntimeException("faulty sink boom");
                })
                .withBean("healthySink", ExecutionEventSink.class, () -> event -> {
                    healthySinkEvents.add(event.type());
                    if (event.type() == ExecutionEventType.ALERT_TRIGGERED) {
                        alertLatch.countDown();
                    } else if (event.type() == ExecutionEventType.EXECUTION_FAILED) {
                        secondFailLatch.countDown();
                    } else if (event.type() == ExecutionEventType.ALERT_RECOVERED) {
                        recoveredLatch.countDown();
                    }
                })
                .withBean("failingHandler", SimpleJobHandler.class, () -> toggleHandler)
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("multi_sink"),
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=true",
                        "ateng.job.worker.poll-min-backoff=20ms",
                        "ateng.job.worker.poll-max-backoff=50ms",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    JobClient client = ctx.getBean(JobClient.class);
                    // 1. 首次失败触发 ALERT_TRIGGERED
                    client.enqueue(EnqueueRequest.immediate("multi-sink-failing-job", null));
                    assertThat(alertLatch.await(5, TimeUnit.SECONDS)).isTrue();
                    // 2. 冷却期内第二次失败触发 ALERT_SUPPRESSED 日志
                    client.enqueue(EnqueueRequest.immediate("multi-sink-failing-job", null));
                    assertThat(secondFailLatch.await(5, TimeUnit.SECONDS)).isTrue();
                    // 3. 恢复成功触发 ALERT_RECOVERED
                    shouldFail.set(false);
                    client.enqueue(EnqueueRequest.immediate("multi-sink-failing-job", null));
                    assertThat(recoveredLatch.await(5, TimeUnit.SECONDS)).isTrue();

                    assertThat(healthySinkEvents).contains(
                            ExecutionEventType.EXECUTION_FAILED,
                            ExecutionEventType.ALERT_TRIGGERED,
                            ExecutionEventType.ALERT_RECOVERED);
                });

        assertThat(output.getAll())
                .contains("[AtengJob][ALERT_TRIGGERED]")
                .contains("[AtengJob][ALERT_SUPPRESSED]")
                .contains("[AtengJob][ALERT_RECOVERED]")
                .contains("multi-sink-failing-job");
    }

    @Test
    void logsEmbeddedAllowAllSecurityAdvisoryAndStartupDiagnosticSummary(CapturedOutput output) {
        // 1. 默认 allow-all 嵌入式控制台（带尾斜杠路径）应输出规范化安全提醒与完整诊断摘要
        webRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("diag_allow_all"),
                        "ateng.job.node-id=node-diag-1",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=true",
                        "ateng.job.console.base-path=/ops-job/",
                        "ateng.job.console.sse-max-active-streams=42",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(ExecutionLogStreamService.class).maxActiveStreams()).isEqualTo(42);
                });

        assertThat(output.getAll())
                .contains("[SECURITY ADVISORY]")
                .contains("allow-all")
                .contains("/ops-job/api/v1/**")
                .doesNotContain("/ops-job//api/v1/**")
                .doesNotContain("[AtengJob][DATASOURCE]")
                .contains("启动完成诊断摘要")
                .contains("nodeId=node-diag-1")
                .contains("dialect=h2")
                .contains("authMode=allow-all")
                .contains("basePath=/ops-job")
                .contains("dedicatedDataSource=false");
    }

    @Test
    void omitsAllowAllAdvisoryWhenCustomAuthProviderIsRegistered(CapturedOutput output) {
        AtengJobAuthProvider customAuth = request -> Optional.of(
                new JobPrincipal("u1", "Ops", JobPermission.all(), Set.of()));

        webRunner.withBean(AtengJobAuthProvider.class, () -> customAuth)
                .withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url("diag_custom_auth"),
                        "ateng.job.node-id=node-diag-2",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=false",
                        "ateng.job.console.enabled=true",
                        "ateng.job.retention.enabled=false")
                .run(ctx -> assertThat(ctx).hasNotFailed());

        assertThat(output.getAll())
                .doesNotContain("[SECURITY ADVISORY]")
                .contains("nodeId=node-diag-2")
                .contains("authMode=custom-spi");
    }
}
