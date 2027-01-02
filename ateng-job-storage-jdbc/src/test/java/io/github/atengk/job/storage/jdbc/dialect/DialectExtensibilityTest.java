package io.github.atengk.job.storage.jdbc.dialect;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.DefinitionQuery;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionQuery;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaDdlExporter;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 方言三层扩展体系测试：覆盖配置直指与未知库快速失败指引、{@link AbstractAnsiSqlDialect}、
 * {@link AnsiSqlDialect}、{@link SqlDialectProvider} 优先级与 {@code ServiceLoader} 发现、
 * 非后缀分页重写（{@code applyLimit}/{@code applyPage}/{@code bindPageParams}）及自定义 DDL / 多类加载器迁移。
 *
 * @author Ateng
 * @since 2026-12-28
 */
class DialectExtensibilityTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-28T08:00:00Z"), ZoneOffset.UTC);

    private JdbcDataSource newH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:dialect_ext_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Test
    void resolvesConfiguredDialectWithoutConnectingAndFailsFastWithActionableGuidanceOnUnknownDb() {
        AtomicInteger connectionCalls = new AtomicInteger(0);
        ConnectionProvider failIfConnected = new ConnectionProvider() {
            @Override
            public Connection getConnection() {
                connectionCalls.incrementAndGet();
                throw new AssertionError("显式指定方言时不应发起数据库连接探测");
            }

            @Override
            public void releaseConnection(Connection connection) {
            }
        };

        assertThat(DialectDetector.resolve("mysql", failIfConnected).name()).isEqualTo("mysql");
        assertThat(DialectDetector.resolve("ansi", failIfConnected)).isInstanceOf(AnsiSqlDialect.class);
        assertThat(connectionCalls.get()).isZero();

        // auto 模式正常探测真实 H2
        ConnectionProvider h2Provider = new DataSourceConnectionProvider(newH2DataSource());
        assertThat(DialectDetector.resolve("auto", h2Provider).name()).isEqualTo("h2");
        assertThat(DialectDetector.resolve("  ", h2Provider).name()).isEqualTo("h2");

        // 未知数据库快速失败并给出可操作排查指引
        DialectDetectionContext unknown = new DialectDetectionContext(
                "ExoticEnterpriseDB", "9.4.1", 9, 4, "jdbc:exotic://localhost:9999/prod");
        assertThatThrownBy(() -> DialectDetector.detect(unknown))
                .isInstanceOf(AtengJobException.class)
                .hasMessageContaining("ExoticEnterpriseDB")
                .hasMessageContaining("9.4.1")
                .hasMessageContaining("ateng.job.storage.dialect")
                .hasMessageContaining("ansi")
                .hasMessageContaining("SqlDialectProvider");
    }

    @Test
    void retriesTransientConnectionFailuresWithinTimeoutAndFailsFastOnUnsupportedDb() {
        JdbcDataSource realH2 = newH2DataSource();
        AtomicInteger attempts = new AtomicInteger(0);
        ConnectionProvider flakyProvider = new ConnectionProvider() {
            @Override
            public Connection getConnection() throws SQLException {
                int current = attempts.incrementAndGet();
                if (current == 1) {
                    throw new SQLException("the database system is starting up");
                }
                if (current == 2) {
                    // 模拟 HikariCP PoolInitializationException 等将 SQLException 包装为 RuntimeException 的冷启动异常
                    throw new RuntimeException("Pool initialization failed", new SQLException("Connection refused"));
                }
                return realH2.getConnection();
            }

            @Override
            public void releaseConnection(Connection connection) {
                if (connection != null) {
                    try {
                        connection.close();
                    } catch (SQLException ignored) {
                        // 测试连接清理
                    }
                }
            }
        };

        SqlDialect detected = DialectDetector.resolve(
                "auto", flakyProvider, java.time.Duration.ofSeconds(3), java.time.Duration.ofMillis(20));
        assertThat(detected.name()).isEqualTo("h2");
        assertThat(attempts.get()).isEqualTo(3);

        // 持续不可达时在超时上限内结束并抛出明确异常
        AtomicInteger failCount = new AtomicInteger(0);
        ConnectionProvider alwaysDown = new ConnectionProvider() {
            @Override
            public Connection getConnection() throws SQLException {
                failCount.incrementAndGet();
                throw new SQLException("Connection refused");
            }

            @Override
            public void releaseConnection(Connection connection) {
            }
        };
        assertThatThrownBy(() -> DialectDetector.detectWithRetry(
                alwaysDown, java.time.Duration.ofMillis(90), java.time.Duration.ofMillis(20)))
                .isInstanceOf(AtengJobException.class)
                .hasMessageContaining("探测数据库方言失败");
        assertThat(failCount.get()).isGreaterThanOrEqualTo(2);

        // 超时为 0 时保持立即可观测的快速失败语义（仅尝试 1 次）
        AtomicInteger zeroWaitAttempts = new AtomicInteger(0);
        ConnectionProvider zeroWaitDown = new ConnectionProvider() {
            @Override
            public Connection getConnection() throws SQLException {
                zeroWaitAttempts.incrementAndGet();
                throw new SQLException("Connection refused");
            }

            @Override
            public void releaseConnection(Connection connection) {
            }
        };
        assertThatThrownBy(() -> DialectDetector.detectWithRetry(
                zeroWaitDown, java.time.Duration.ZERO, java.time.Duration.ofMillis(20)))
                .isInstanceOf(AtengJobException.class);
        assertThat(zeroWaitAttempts.get()).isEqualTo(1);
    }

    @Test
    void honorsDialectProviderPriorityAndServiceLoaderDiscovery(@TempDir Path tempDir) throws Exception {
        SqlDialectProvider highPriorityMysql57 = new SqlDialectProvider() {
            @Override
            public String name() {
                return "mysql57-custom";
            }

            @Override
            public Set<String> aliases() {
                return Set.of("mysql57");
            }

            @Override
            public int priority() {
                return SqlDialectProvider.HIGH_PRIORITY;
            }

            @Override
            public boolean supports(DialectDetectionContext context) {
                return context.databaseProductName().toLowerCase().contains("mysql")
                        && context.databaseMajorVersion() == 5;
            }

            @Override
            public SqlDialect create() {
                return new AbstractAnsiSqlDialect() {
                    @Override
                    public String name() {
                        return "mysql57-custom";
                    }
                };
            }
        };

        SqlDialectProvider lowPriorityCatchAll = new SqlDialectProvider() {
            @Override
            public String name() {
                return "custom-sqlserver";
            }

            @Override
            public int priority() {
                return SqlDialectProvider.DEFAULT_PRIORITY;
            }

            @Override
            public boolean supports(DialectDetectionContext context) {
                // 故意写宽泛条件，验证内置 8 库优先于低优先级 SPI
                return context.databaseProductName().toLowerCase().contains("microsoft sql server")
                        || context.databaseProductName().toLowerCase().contains("postgresql");
            }

            @Override
            public SqlDialect create() {
                return new AbstractAnsiSqlDialect() {
                    @Override
                    public String name() {
                        return "custom-sqlserver";
                    }
                };
            }
        };

        List<SqlDialectProvider> providers = List.of(lowPriorityCatchAll, highPriorityMysql57);

        // 高优先级 SPI 优先于内置 MySQL 8
        DialectDetectionContext mysql57 = new DialectDetectionContext(
                "MySQL", "5.7.44", 5, 7, "jdbc:mysql://localhost:3306/app");
        assertThat(DialectDetector.detect(mysql57, providers).name()).isEqualTo("mysql57-custom");

        // 内置 PostgreSQL 优先于低优先级宽泛 SPI
        DialectDetectionContext pg = new DialectDetectionContext(
                "PostgreSQL", "16.2", 16, 2, "jdbc:postgresql://localhost:5432/app");
        assertThat(DialectDetector.detect(pg, providers).name()).isEqualTo("postgresql");

        // 未知数据库由低优先级 SPI 接管
        DialectDetectionContext mssql = new DialectDetectionContext(
                "Microsoft SQL Server", "16.00", 16, 0, "jdbc:sqlserver://localhost:1433");
        assertThat(DialectDetector.detect(mssql, providers).name()).isEqualTo("custom-sqlserver");

        // 真实 ServiceLoader 通过线程上下文 ClassLoader 自动发现外部 SPI + 按名解析 + DDL 导出
        Path serviceDir = tempDir.resolve("META-INF/services");
        Files.createDirectories(serviceDir);
        Files.writeString(
                serviceDir.resolve(SqlDialectProvider.class.getName()),
                ExternalTestDialectProvider.class.getName() + "\n",
                StandardCharsets.UTF_8);

        ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader extLoader = new URLClassLoader(new URL[]{tempDir.toUri().toURL()}, prevTccl)) {
            Thread.currentThread().setContextClassLoader(extLoader);
            DialectDetectionContext extCtx = new DialectDetectionContext(
                    "TiExternalDB", "1.0", 1, 0, "jdbc:tiext://127.0.0.1/demo");
            SqlDialect detected = DialectDetector.detect(extCtx);
            assertThat(detected.name()).isEqualTo("tiext");
            assertThat(DialectDetector.forName("tiext-alias").name()).isEqualTo("tiext");
            assertThat(DialectDetector.availableDialects())
                    .extracting(SqlDialect::name)
                    .contains("ansi", "tiext");

            String exported = SchemaDdlExporter.exportDdl(detected);
            assertThat(exported).contains("ateng_job_definition").contains("ateng_job_schema_version");

            Path cliOutDir = tempDir.resolve("cli-all");
            SchemaDdlExporter.main(new String[]{"--dialect", "all", "--out", cliOutDir.toString()});
            assertThat(cliOutDir.resolve("ateng-job-ansi-V004.sql")).exists();
            assertThat(cliOutDir.resolve("ateng-job-tiext-V004.sql")).exists();

            Path cliIncDir = tempDir.resolve("cli-inc");
            SchemaDdlExporter.main(new String[]{"--dialect", "all", "--version", "V004", "--out", cliIncDir.toString()});
            assertThat(cliIncDir.resolve("ateng-job-ansi-V004-incremental.sql")).exists();
            assertThat(cliIncDir.resolve("ateng-job-tiext-V004-incremental.sql")).exists();
        } finally {
            Thread.currentThread().setContextClassLoader(prevTccl);
        }
    }

    @Test
    void ansiDialectMigratesExportsAndProvidesSensibleAbstractDefaults(@TempDir Path tempDir) throws Exception {
        AnsiSqlDialect ansi = new AnsiSqlDialect();
        assertThat(ansi.name()).isEqualTo("ansi");
        assertThat(ansi.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.OPTIMISTIC_CAS);
        assertThat(ansi.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.SAVEPOINT);
        assertThat(ansi.isUniqueConstraintViolation(new SQLException("dup", "23505"))).isTrue();
        assertThat(ansi.isUniqueConstraintViolation(new SQLException("dup", "23000"))).isTrue();
        assertThat(ansi.isUniqueConstraintViolation(new SQLException("not null", "23502"))).isFalse();
        assertThat(ansi.isTableAlreadyExists(new SQLException("exists", "42S01"))).isTrue();
        assertThat(ansi.isTableAlreadyExists(new SQLException("exists", "42P07"))).isTrue();
        assertThat(ansi.isColumnAlreadyExists(new SQLException("dup col", "42S21"))).isTrue();
        assertThat(ansi.isColumnAlreadyExists(new SQLException("dup col", "42701"))).isTrue();
        assertThat(ansi.isTransientConcurrencyFailure(new SQLException("deadlock", "40001"))).isTrue();

        JdbcDataSource ds = newH2DataSource();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        new JdbcSchemaMigrator(provider, ansi, FIXED_CLOCK).migrate();

        Path outFile = SchemaDdlExporter.exportToFile(ansi, tempDir);
        assertThat(outFile).exists();
        String exported = Files.readString(outFile, StandardCharsets.UTF_8);
        assertThat(exported)
                .contains("ateng_job_definition")
                .contains("ateng_job_execution_active")
                .contains("ateng_job_calendar")
                .contains("ateng_job_definition_revision")
                .contains(JdbcSchemaMigrator.computeChecksum(ansi, "V001"))
                .contains(JdbcSchemaMigrator.computeChecksum(ansi, "V002"));
    }

    @Test
    void routesAllStorageQueriesThroughApplyLimitAndApplyPageHooks() {
        AtomicInteger limitRewrites = new AtomicInteger(0);
        AtomicInteger pageRewrites = new AtomicInteger(0);
        SqlDialect wrappingDialect = new AbstractAnsiSqlDialect() {
            @Override
            public String name() {
                return "wrapping-ansi";
            }

            @Override
            public Optional<String> loadDdlScript(String version) {
                return Optional.of(JdbcSchemaMigrator.loadScript(new AnsiSqlDialect(), version));
            }

            @Override
            public String applyLimit(String baseSql) {
                limitRewrites.incrementAndGet();
                return "SELECT * FROM (" + baseSql.stripTrailing() + ") ateng_lim FETCH FIRST ? ROWS ONLY";
            }

            @Override
            public String applyPage(String baseSql) {
                pageRewrites.incrementAndGet();
                // 模拟 Oracle 11g ROWNUM 上下界分页（占位符为 upperBound = offset + limit 与 lowerBound = offset）
                return "SELECT * FROM (SELECT inner_q.*, ROWNUM AS ateng_rn FROM ("
                        + baseSql.stripTrailing()
                        + ") inner_q WHERE ROWNUM <= ?) WHERE ateng_rn > ?";
            }

            @Override
            public int bindPageParams(java.sql.PreparedStatement ps, int startIndex, int limit, long offset)
                    throws SQLException {
                ps.setLong(startIndex, offset + limit);
                ps.setLong(startIndex + 1, offset);
                return startIndex + 2;
            }
        };

        JdbcDataSource ds = newH2DataSource();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        new JdbcSchemaMigrator(provider, wrappingDialect, FIXED_CLOCK).migrate();

        DefaultJobJsonCodec codec = new DefaultJobJsonCodec();
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, wrappingDialect, codec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, wrappingDialect, codec);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, wrappingDialect);
        JdbcRetentionStore retentionStore = new JdbcRetentionStore(provider, wrappingDialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, wrappingDialect, logStore, codec);

        long now = FIXED_CLOCK.millis();
        JobDefinition def = new JobDefinition(
                "def-wrap-1", TenantScope.DEFAULT_ID, "wrap-job", "default", "wrap-handler",
                "Wrap Job", null, TriggerType.MANUAL, "{}", null, null,
                OverlappingPolicy.SKIP, MisfirePolicy.IGNORE, 60_000L, 0, 0, 0,
                0, 5_000L, 1, 0L, true, now - 1000L, null,
                0, 1, 300_000L, null, 0, null, DefinitionSource.CODE, null, 0L, now, now);
        assertThat(defStore.insertIfAbsent(def)).isTrue();
        assertThat(defStore.findDueDefinitions(now, 10)).hasSize(1);
        assertThat(defStore.query(new DefinitionQuery(
                TenantScope.DEFAULT_ID, Set.of(), null, null, null, null, 1, 10)).items()).hasSize(1);

        JobExecution exec = new JobExecution(
                "exec-wrap-1", TenantScope.DEFAULT_ID, def.id(), def.definitionKey(), def.workerGroup(),
                def.handlerName(), TriggerSource.MANUAL, "tester", JobExecutionStatus.PENDING,
                now - 500L, null, null, 1, 0, 0, null, false, null, null, null, null, null, null,
                null, null, null, null, now - 500L, now - 500L);
        execStore.enqueue(exec, null);
        assertThat(execStore.findByDefinition(TenantScope.DEFAULT_ID, def.definitionKey(), 10)).hasSize(1);
        assertThat(execStore.query(new ExecutionQuery(
                TenantScope.DEFAULT_ID, Set.of(), null, null, null, null, null, null, null, null, 1, 10)).items())
                .hasSize(1);
        assertThat(transport.claimBatch("node-1", "default", Set.of("wrap-handler"), now, now + 30_000L, 5))
                .hasSize(1);

        logStore.appendBatch(List.of(
                new ExecutionLogEntry("exec-wrap-1", 1, 1L, TenantScope.DEFAULT_ID, LogLevel.INFO, now, "hello-wrap")));
        assertThat(logStore.query("exec-wrap-1", 1, 0L, 10)).hasSize(1);
        assertThat(retentionStore.deleteExpiredTerminalExecutions(now, 10)).isZero();

        // 确认所有限流与分页存储查询都经过了 applyLimit / applyPage 重写口子
        assertThat(limitRewrites.get()).isGreaterThanOrEqualTo(8);
        assertThat(pageRewrites.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void loadsDdlFromInlineHookAndFromContextClassLoader(@TempDir Path tempDir) throws Exception {
        // 1. 内联 loadDdlScript 口子
        String ansiV1 = JdbcSchemaMigrator.loadScript(new AnsiSqlDialect(), "V001");
        String ansiV2 = JdbcSchemaMigrator.loadScript(new AnsiSqlDialect(), "V002");
        String ansiV3 = JdbcSchemaMigrator.loadScript(new AnsiSqlDialect(), "V003");
        String ansiV4 = JdbcSchemaMigrator.loadScript(new AnsiSqlDialect(), "V004");
        SqlDialect inlineDialect = new AbstractAnsiSqlDialect() {
            @Override
            public String name() {
                return "inline-custom";
            }

            @Override
            public Optional<String> loadDdlScript(String version) {
                return Optional.of(switch (version) {
                    case "V002" -> ansiV2;
                    case "V003" -> ansiV3;
                    case "V004" -> ansiV4;
                    default -> ansiV1;
                });
            }
        };
        ConnectionProvider inlineProvider = new DataSourceConnectionProvider(newH2DataSource());
        new JdbcSchemaMigrator(inlineProvider, inlineDialect, FIXED_CLOCK).migrate();
        assertThat(SchemaDdlExporter.exportDdl(inlineDialect))
                .contains("ateng_job_definition")
                .contains("ateng_job_calendar")
                .contains("ateng_job_workflow")
                .contains("offline_reason");

        // 2. 外部驱动目录 ClassLoader 携带的方言脚本资源（JdbcSchemaMigrator 自身 ClassLoader 不可见）
        Path v1ScriptFile = tempDir.resolve("io/github/atengk/job/storage/jdbc/migration/extcl/V001__init_ateng_job_schema.sql");
        Path v2ScriptFile = tempDir.resolve("io/github/atengk/job/storage/jdbc/migration/extcl/V002__m2_governance_and_broadcast.sql");
        Path v3ScriptFile = tempDir.resolve("io/github/atengk/job/storage/jdbc/migration/extcl/V003__m3_sharding_and_workflow.sql");
        Path v4ScriptFile = tempDir.resolve("io/github/atengk/job/storage/jdbc/migration/extcl/V004__v1_1_worker_node_observability_and_lease_index.sql");
        Files.createDirectories(v1ScriptFile.getParent());
        Files.writeString(v1ScriptFile, ansiV1, StandardCharsets.UTF_8);
        Files.writeString(v2ScriptFile, ansiV2, StandardCharsets.UTF_8);
        Files.writeString(v3ScriptFile, ansiV3, StandardCharsets.UTF_8);
        Files.writeString(v4ScriptFile, ansiV4, StandardCharsets.UTF_8);

        SqlDialect extClDialect = new AbstractAnsiSqlDialect() {
            @Override
            public String name() {
                return "extcl";
            }
        };
        ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader extLoader = new URLClassLoader(new URL[]{tempDir.toUri().toURL()}, prevTccl)) {
            Thread.currentThread().setContextClassLoader(extLoader);
            ConnectionProvider extProvider = new DataSourceConnectionProvider(newH2DataSource());
            new JdbcSchemaMigrator(extProvider, extClDialect, FIXED_CLOCK).migrate();
            assertThat(SchemaDdlExporter.exportDdl(extClDialect))
                    .contains("ateng_job_definition")
                    .contains("ateng_job_definition_revision")
                    .contains("ateng_job_workflow");
        } finally {
            Thread.currentThread().setContextClassLoader(prevTccl);
        }
    }

    /**
     * 供真实 {@code ServiceLoader} 集成测试使用的外部方言提供者实现。
     */
    public static final class ExternalTestDialectProvider implements SqlDialectProvider {

        @Override
        public String name() {
            return "tiext";
        }

        @Override
        public Set<String> aliases() {
            return Set.of("tiext-alias");
        }

        @Override
        public boolean supports(DialectDetectionContext context) {
            return context.databaseProductName().toLowerCase().contains("tiexternaldb");
        }

        @Override
        public SqlDialect create() {
            return new AbstractAnsiSqlDialect() {
                @Override
                public String name() {
                    return "tiext";
                }

                @Override
                public Optional<String> loadDdlScript(String version) {
                    return Optional.of(JdbcSchemaMigrator.loadScript(new AnsiSqlDialect(), version));
                }
            };
        }
    }
}
