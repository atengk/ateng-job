package io.github.atengk.job.engine;

import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * MariaDB 10.11 真实容器多库并发与混沌验证。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@Testcontainers
class MariaDbChaosIT extends AbstractMultiDatabaseChaosIT {

    @Container
    static final MariaDBContainer<?> MARIADB = new MariaDBContainer<>("mariadb:10.11");

    @Override
    protected String jdbcUrl() {
        return MARIADB.getJdbcUrl();
    }

    @Override
    protected String username() {
        return MARIADB.getUsername();
    }

    @Override
    protected String password() {
        return MARIADB.getPassword();
    }

    @Override
    protected String expectedDialectName() {
        return "mariadb";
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
