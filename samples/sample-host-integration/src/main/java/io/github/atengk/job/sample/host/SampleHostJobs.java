package io.github.atengk.job.sample.host;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import java.time.Clock;

/**
 * 示例业务任务与跨租户/跨工作组种子定义初始化器。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@Component
public class SampleHostJobs {

    @AtengJob(
            name = "orders-sync",
            workerGroup = "orders",
            displayName = "订单同步任务",
            description = "归属 orders 工作组，用于演示 allowedWorkerGroups 与租户隔离"
    )
    public JobResult syncOrders(JobContext ctx) {
        ctx.log().info("执行 orders-sync: tenant={}", ctx.tenantId());
        return JobResult.ok("orders-synced");
    }

    @AtengJob(
            name = "billing-reconcile",
            workerGroup = "billing",
            displayName = "账单对账任务",
            description = "归属 billing 工作组，用于演示跨组越权拦截"
    )
    public JobResult reconcileBilling(JobContext ctx) {
        ctx.log().info("执行 billing-reconcile: tenant={}", ctx.tenantId());
        return JobResult.ok("billing-reconciled");
    }

    @Bean
    ApplicationRunner seedHostDefinitions(JobDefinitionStore definitionStore, Clock clock) {
        return args -> {
            UuidV7Generator ids = new UuidV7Generator(clock);
            long now = clock.millis();
            definitionStore.insertIfAbsent(newDefinition(
                    ids.generate(), "tenant-alpha", "alpha-orders-sync", "orders", "orders-sync",
                    "Alpha 租户订单同步", now));
            definitionStore.insertIfAbsent(newDefinition(
                    ids.generate(), "tenant-alpha", "alpha-billing-reconcile", "billing", "billing-reconcile",
                    "Alpha 租户账单对账", now));
            definitionStore.insertIfAbsent(newDefinition(
                    ids.generate(), "tenant-beta", "beta-billing-reconcile", "billing", "billing-reconcile",
                    "Beta 租户账单对账", now));
            definitionStore.insertIfAbsent(newDefinition(
                    ids.generate(), "global", "global-platform-audit", "orders", "orders-sync",
                    "平台全局审计任务", now));
        };
    }

    private static JobDefinition newDefinition(String id,
                                               String tenantId,
                                               String key,
                                               String workerGroup,
                                               String handlerName,
                                               String displayName,
                                               long now) {
        return new JobDefinition(
                id, tenantId, key, workerGroup, handlerName, displayName,
                "示例多租户与工作组种子定义", TriggerType.MANUAL, "{}",
                null, null, OverlappingPolicy.SKIP, MisfirePolicy.IGNORE,
                60_000L, 0, 0, 0, 0, 10_000L, 1, 0L, true,
                null, null, 0, 1, 300_000L, null, 0, null,
                DefinitionSource.CONSOLE, "seed", 0L, now, now
        );
    }
}
