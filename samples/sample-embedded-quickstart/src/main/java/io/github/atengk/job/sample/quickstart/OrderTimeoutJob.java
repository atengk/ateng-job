package io.github.atengk.job.sample.quickstart;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 延迟任务处理器示例：接收强类型 {@link OrderTimeoutParam} 并在超时后关单。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@Component
public class OrderTimeoutJob {

    private final JdbcTemplate jdbcTemplate;
    private final AtomicInteger closedCount = new AtomicInteger();

    public OrderTimeoutJob(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @AtengJob(
            name = "quickstart-order-timeout",
            displayName = "订单超时关单",
            description = "接收业务同事务入队的延迟关单任务",
            maxRetries = 1
    )
    public JobResult closeOrder(JobContext ctx, OrderTimeoutParam param) {
        int updated = jdbcTemplate.update(
                "UPDATE quickstart_order SET state = 'CLOSED' WHERE id = ? AND state = 'PENDING_PAY'",
                param.orderId());
        closedCount.addAndGet(updated);
        ctx.log().info("处理订单超时关单: orderId={}, reason={}, updated={}",
                param.orderId(), param.reason(), updated);
        return JobResult.ok("order=" + param.orderId() + ",updated=" + updated);
    }

    public int closedCount() {
        return closedCount.get();
    }
}
