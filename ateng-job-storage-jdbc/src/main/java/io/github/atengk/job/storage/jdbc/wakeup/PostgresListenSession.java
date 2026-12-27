package io.github.atengk.job.storage.jdbc.wakeup;

import java.sql.SQLException;
import java.util.List;

/**
 * 独占 PostgreSQL {@code LISTEN} 长连接会话抽象，隔离驱动反射调用与测试期故障注入。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface PostgresListenSession extends AutoCloseable {

    /**
     * 在当前独占会话上注册指定通道的 {@code LISTEN} 监听。
     *
     * @param channel 已校验合法的 PostgreSQL 通道标识符
     * @throws SQLException 建听失败或被 PgBouncer 事务池拒绝时抛出
     */
    void listen(String channel) throws SQLException;

    /**
     * 阻塞等待并在超时窗口内收取通道上到达的通知负载列表（即 {@code workerGroup}）。
     *
     * @param timeoutMillis 最长阻塞等待毫秒数（必须 >= 0）
     * @return 本次收到的通知负载列表，无通知时返回空列表
     * @throws SQLException 连接中断或底层驱动报错时抛出
     */
    List<String> pollPayloads(int timeoutMillis) throws SQLException;

    /**
     * 发送轻量探活查询，及时感知半开 TCP 连接失效。
     *
     * @throws SQLException 连接不可用时抛出
     */
    void ping() throws SQLException;

    @Override
    void close() throws SQLException;
}
