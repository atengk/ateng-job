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
 * {@code billing} 账务微服务工作组任务处理器集合。
 *
 * <p>独立于 {@code orders} 工作组运行并持有专属 {@code HMAC_SHA256} 工作组密钥，
 * 用于演示多微服务按 {@code WorkerGroup} 逻辑隔离认领与跨组越权拦截。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
@Component
@Profile("billing")
public class BillingWorkerHandlers {

    private static final Logger log = LoggerFactory.getLogger(BillingWorkerHandlers.class);

    private final ObjectProvider<JobEngineConfig> engineConfigProvider;
    private final AtomicInteger rateTableVersion = new AtomicInteger(0);

    public BillingWorkerHandlers(ObjectProvider<JobEngineConfig> engineConfigProvider) {
        this.engineConfigProvider = engineConfigProvider;
    }

    private String resolveNodeId() {
        JobEngineConfig config = engineConfigProvider.getIfAvailable();
        return config != null ? config.nodeId() : "unknown";
    }

    @AtengJob(
            name = "billing-reconcile",
            workerGroup = "billing",
            displayName = "跨库账务日终对账",
            description = "billing 组独立密钥跨库认领账务对账任务，与 orders 组严格隔离",
            cron = "0 */10 * * * *",
            zoneId = "Asia/Shanghai",
            defaultParams = "{\"accountDate\":\"2026-12-30\",\"currency\":\"CNY\"}"
    )
    public JobResult reconcile(JobContext context, BillingReconcileParams params) throws InterruptedException {
        String accountDate = params != null ? params.accountDate() : "2026-12-30";
        String currency = params != null ? params.currency() : "CNY";

        String nodeId = resolveNodeId();
        context.logInfo("[billing][" + nodeId + "] 启动日终账单对账 accountDate=" + accountDate + ", currency=" + currency);
        log.info("SLF4J-MDC 账务流水核对通过: nodeId={}, accountDate={}, currency={}", nodeId, accountDate, currency);
        Thread.sleep(80);
        context.logInfo("[billing][" + nodeId + "] 日终账单对账完成 accountDate=" + accountDate);
        return JobResult.ok("reconciled:" + accountDate + ":" + currency + "@" + nodeId);
    }

    @AtengJob(
            name = "billing-rate-broadcast",
            workerGroup = "billing",
            displayName = "账务费率表广播刷新",
            description = "BROADCAST 广播模式：向 billing 组全部在线节点并行下发费率表刷新任务",
            executionMode = ExecutionMode.BROADCAST
    )
    public JobResult refreshRateTable(JobContext context) {
        String nodeId = resolveNodeId();
        int nextVersion = rateTableVersion.incrementAndGet();
        context.logInfo("[broadcast][" + nodeId + "] 费率表已刷新至 v" + nextVersion);
        return JobResult.ok("rate-v" + nextVersion + "@" + nodeId);
    }
}
