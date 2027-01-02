package io.github.atengk.job.sample.distributed;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@code orders} 业务微服务工作组任务处理器集合。
 *
 * <p>演示两类典型跨库执行形态：</p>
 * <ol>
 *   <li>{@code order-fulfillment}：{@code CLUSTER} 模式，携带 Bean Validation 注解 DTO 自动上报
 *       Draft 2020-12 Schema，支持 {@code ctx.logInfo()} 与 Logback MDC 桥接日志实时回流至 Loki/S3；</li>
 *   <li>{@code orders-cache-broadcast}：{@code BROADCAST} 模式，触发后由中心向 {@code orders} 组全部在线
 *       节点扇出子执行，记录每节点本地缓存刷新版本。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-30
 */
@Component
@Profile({"orders", "default"})
public class OrdersWorkerHandlers {

    private static final Logger log = LoggerFactory.getLogger(OrdersWorkerHandlers.class);

    private final ObjectProvider<JobEngineConfig> engineConfigProvider;
    private final AtomicInteger cacheVersion = new AtomicInteger(0);

    public OrdersWorkerHandlers(ObjectProvider<JobEngineConfig> engineConfigProvider) {
        this.engineConfigProvider = engineConfigProvider;
    }

    private String resolveNodeId() {
        JobEngineConfig config = engineConfigProvider.getIfAvailable();
        return config != null ? config.nodeId() : "unknown";
    }

    @AtengJob(
            name = "order-fulfillment",
            workerGroup = "orders",
            displayName = "跨库订单履约处理",
            description = "零 DB 微服务通过 HTTP 长轮询认领订单履约任务，并回传结构化执行日志",
            cron = "0 */5 * * * *",
            zoneId = "Asia/Shanghai",
            defaultParams = "{\"orderNo\":\"ORD-DEFAULT-001\",\"batchSize\":5,\"channel\":\"web\"}"
    )
    public JobResult fulfillOrder(JobContext context, OrderFulfillmentParams params) throws InterruptedException {
        String orderNo = params != null ? params.orderNo() : "ORD-EMPTY";
        int batchSize = params != null ? params.batchSize() : 1;
        String channel = (params != null && params.channel() != null && !params.channel().isBlank())
                ? params.channel()
                : "web";

        String nodeId = resolveNodeId();
        context.logInfo("[orders][" + nodeId + "] 开始履约订单 orderNo=" + orderNo
                + ", batchSize=" + batchSize + ", channel=" + channel);
        // Logback MDC 桥接日志将自动附带 executionId/attempt 归口上报至中心云原生日志存储
        log.info("SLF4J-MDC 订单库存锁定完成: nodeId={}, orderNo={}, batchSize={}", nodeId, orderNo, batchSize);
        Thread.sleep(80);
        context.logInfo("[orders][" + nodeId + "] 订单履约完成 orderNo=" + orderNo);
        return JobResult.ok("fulfilled:" + orderNo + "@" + nodeId);
    }

    @AtengJob(
            name = "orders-cache-broadcast",
            workerGroup = "orders",
            displayName = "订单本地缓存全节点广播刷新",
            description = "BROADCAST 广播模式：由调度中心向 orders 组全部在线节点并行扇出缓存刷新子执行",
            executionMode = ExecutionMode.BROADCAST
    )
    public JobResult refreshOrdersCache(JobContext context) {
        String nodeId = resolveNodeId();
        int nextVersion = cacheVersion.incrementAndGet();
        context.logInfo("[broadcast][" + nodeId + "] 收到广播缓存刷新指令，本地缓存版本升级至 v" + nextVersion);
        log.info("订单本地缓存刷新成功: nodeId={}, cacheVersion=v{}", nodeId, nextVersion);
        return JobResult.ok("cache-v" + nextVersion + "@" + nodeId);
    }
}
