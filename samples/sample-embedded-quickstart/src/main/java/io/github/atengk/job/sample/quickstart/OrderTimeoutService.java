package io.github.atengk.job.sample.quickstart;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.model.EnqueueRequest;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;

/**
 * 下单业务服务示例：演示 {@code TransactionalEnqueue} 与订单落库共享同一 Spring {@code @Transactional}。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@Service
public class OrderTimeoutService {

    private final JdbcTemplate jdbcTemplate;
    private final JobClient jobClient;

    public OrderTimeoutService(JdbcTemplate jdbcTemplate, JobClient jobClient) {
        this.jdbcTemplate = jdbcTemplate;
        this.jobClient = jobClient;
    }

    @PostConstruct
    void initDemoTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS quickstart_order (
                    id    VARCHAR(64) PRIMARY KEY,
                    state VARCHAR(32) NOT NULL
                )
                """);
    }

    /**
     * 在同一数据库事务内创建待支付订单并投递延迟关单任务（回滚时双回滚、提交后才唤醒执行）。
     *
     * @param orderId 订单编号
     * @param delay   超时延迟时长
     * @param fail    为 {@code true} 时抛出异常以演示双回滚
     * @return 生成的执行实例 ID
     */
    @Transactional
    public String createOrderWithTimeout(String orderId, Duration delay, boolean fail) {
        jdbcTemplate.update("INSERT INTO quickstart_order (id, state) VALUES (?, 'PENDING_PAY')", orderId);
        String executionId = jobClient.enqueue(EnqueueRequest.builder("quickstart-order-timeout")
                .params(new OrderTimeoutParam(orderId, "超时未支付自动关闭"))
                .delay(delay)
                .bizKey(orderId)
                .build());
        if (fail) {
            throw new IllegalStateException("模拟下单失败，触发业务与任务同事务回滚");
        }
        return executionId;
    }

    public String queryOrderState(String orderId) {
        return jdbcTemplate.query(
                "SELECT state FROM quickstart_order WHERE id = ?",
                rs -> rs.next() ? rs.getString(1) : null,
                orderId);
    }
}
