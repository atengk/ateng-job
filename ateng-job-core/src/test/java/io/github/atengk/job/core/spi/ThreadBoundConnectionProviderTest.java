package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.exception.AtengJobException;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ThreadBoundConnectionProvider} 单元测试：验证连接复用、嵌套加入、
 * 提交后回调顺序、回滚丢弃回调与 {@link ThreadLocal} 清理。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class ThreadBoundConnectionProviderTest {

    @Test
    void commitsClosesThenRunsAfterCommitHooksInOrder() {
        List<String> events = new ArrayList<>();
        AtomicInteger connectionCount = new AtomicInteger();
        DataSource dataSource = fakeDataSource(events, connectionCount);
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(dataSource);

        String result = provider.executeInTransaction(() -> {
            assertThat(provider.isTransactionActive()).isTrue();
            Connection c1 = provider.getConnection();
            Connection c2 = provider.getConnection();
            assertThat(c1).isSameAs(c2);
            provider.releaseConnection(c1);
            assertThat(events).doesNotContain("close");

            provider.afterCommit(() -> {
                assertThat(provider.isTransactionActive()).isFalse();
                events.add("hook-1");
            });
            provider.afterCommit(() -> events.add("hook-2"));

            // 嵌套事务自动加入外层连接，不提前提交或触发钩子
            provider.runInTransaction(() -> {
                Connection nested = provider.getConnection();
                assertThat(nested).isSameAs(c1);
                provider.afterCommit(() -> events.add("hook-nested"));
            });
            assertThat(events).doesNotContain("commit", "hook-1", "hook-nested");
            return "ok";
        });

        assertThat(result).isEqualTo("ok");
        assertThat(connectionCount.get()).isEqualTo(1);
        assertThat(provider.isTransactionActive()).isFalse();
        assertThat(events).containsExactly(
                "setAutoCommit:false",
                "commit",
                "setAutoCommit:true",
                "close",
                "hook-1",
                "hook-2",
                "hook-nested"
        );
    }

    @Test
    void rollsBackDropsHooksAndCleansThreadLocalOnFailure() {
        List<String> events = new ArrayList<>();
        AtomicInteger connectionCount = new AtomicInteger();
        DataSource dataSource = fakeDataSource(events, connectionCount);
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(dataSource);

        assertThatThrownBy(() -> provider.runInTransaction(() -> {
            provider.afterCommit(() -> events.add("should-not-run"));
            throw new IllegalStateException("business-failure");
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("business-failure");

        assertThat(provider.isTransactionActive()).isFalse();
        assertThat(events).containsExactly(
                "setAutoCommit:false",
                "rollback",
                "setAutoCommit:true",
                "close"
        );
    }

    @Test
    void wrapsSqlExceptionAndExecutesAfterCommitImmediatelyOutsideTransaction() {
        List<String> events = new ArrayList<>();
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(
                fakeDataSource(events, new AtomicInteger()));

        provider.afterCommit(() -> events.add("immediate-hook"));
        assertThat(events).containsExactly("immediate-hook");

        assertThatThrownBy(() -> provider.runInTransaction(() -> {
            throw new SQLException("boom");
        }))
                .isInstanceOf(AtengJobException.class)
                .hasCauseInstanceOf(SQLException.class);
        assertThat(provider.isTransactionActive()).isFalse();
    }

    @Test
    void continuesRemainingHooksWhenOneHookThrows() {
        List<String> events = new ArrayList<>();
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(
                fakeDataSource(events, new AtomicInteger()));

        provider.runInTransaction(() -> {
            provider.afterCommit(() -> {
                events.add("hook-1-boom");
                throw new RuntimeException("wakeup-error");
            });
            provider.afterCommit(() -> events.add("hook-2-ok"));
        });

        assertThat(events).contains("commit", "close", "hook-1-boom", "hook-2-ok");
    }

    @Test
    void marksOuterTransactionRollbackOnlyWhenNestedFailureIsSwallowed() {
        List<String> events = new ArrayList<>();
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(
                fakeDataSource(events, new AtomicInteger()));

        assertThatThrownBy(() -> provider.runInTransaction(() -> {
            provider.afterCommit(() -> events.add("must-not-run"));
            try {
                provider.runInTransaction(() -> {
                    throw new IllegalStateException("nested-boom");
                });
            } catch (IllegalStateException ignored) {
                // 外层吞掉嵌套异常后仍应触发仅回滚保护
            }
        }))
                .isInstanceOf(AtengJobException.class)
                .hasMessageContaining("仅回滚");

        assertThat(provider.isTransactionActive()).isFalse();
        assertThat(events).containsExactly(
                "setAutoCommit:false",
                "rollback",
                "setAutoCommit:true",
                "close"
        );
    }

    private static DataSource fakeDataSource(List<String> events, AtomicInteger connectionCount) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        connectionCount.incrementAndGet();
                        return fakeConnection(events);
                    }
                    throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    private static Connection fakeConnection(List<String> events) {
        AtomicBoolean autoCommit = new AtomicBoolean(true);
        AtomicBoolean closed = new AtomicBoolean(false);
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAutoCommit" -> autoCommit.get();
                    case "setAutoCommit" -> {
                        boolean value = (boolean) args[0];
                        autoCommit.set(value);
                        events.add("setAutoCommit:" + value);
                        yield null;
                    }
                    case "commit" -> {
                        events.add("commit");
                        yield null;
                    }
                    case "rollback" -> {
                        events.add("rollback");
                        yield null;
                    }
                    case "close" -> {
                        closed.set(true);
                        events.add("close");
                        yield null;
                    }
                    case "isClosed" -> closed.get();
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }
}
