package io.github.atengk.job.storage.jdbc.wakeup;

import java.sql.SQLException;

/**
 * PostgreSQL {@code LISTEN/NOTIFY} 底层会话工厂，分离独占监听长连接与短连接通知发送。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface PostgresListenSessionFactory {

    /**
     * 打开一条独立且处于自动提交模式的监听专用会话（不可复用宿主业务事务连接）。
     *
     * @return 新建监听会话
     * @throws SQLException 连接不可达、非 PostgreSQL 连接或驱动不支持时抛出
     */
    PostgresListenSession openListenSession() throws SQLException;

    /**
     * 通过短连接执行 {@code SELECT pg_notify(?, ?)} 广播唤醒信号。
     *
     * @param channel 通道标识符
     * @param payload 通知负载（通常为 {@code workerGroup}）
     * @throws SQLException 发送失败或目标库不支持时抛出
     */
    void sendNotify(String channel, String payload) throws SQLException;
}
