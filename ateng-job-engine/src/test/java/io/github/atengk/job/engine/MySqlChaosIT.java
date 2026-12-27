package io.github.atengk.job.engine;

import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * MySQL 8.0 真实容器多库并发与混沌验证。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@Testcontainers
class MySqlChaosIT extends AbstractMultiDatabaseChaosIT {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.40");

    @Override
    protected String jdbcUrl() {
        return MYSQL.getJdbcUrl();
    }

    @Override
    protected String username() {
        return MYSQL.getUsername();
    }

    @Override
    protected String password() {
        return MYSQL.getPassword();
    }

    @Override
    protected String expectedDialectName() {
        return "mysql";
    }

    @Override
    protected SqlDialect.ClaimStrategy expectedClaimStrategy() {
        return SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED;
    }

    @Override
    protected SqlDialect.ActiveInsertConflictStrategy expectedConflictStrategy() {
        return SqlDialect.ActiveInsertConflictStrategy.INSERT_IGNORE;
    }
}
