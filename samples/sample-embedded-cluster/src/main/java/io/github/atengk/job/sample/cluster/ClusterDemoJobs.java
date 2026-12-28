package io.github.atengk.job.sample.cluster;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.springframework.stereotype.Component;

/**
 * 嵌入式集群演示任务集合：并发抢占负载均衡任务与强杀 Failover 接管验证任务。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@Component
public class ClusterDemoJobs {

    public record BatchWorkParam(String itemNo, Long sleepMs) {
    }

    public record FailoverWorkParam(Long holdMs) {
    }

    private final JobEngine jobEngine;

    public ClusterDemoJobs(JobEngine jobEngine) {
        this.jobEngine = jobEngine;
    }

    @AtengJob(
            name = "cluster-balanced-work",
            displayName = "集群负载均衡任务",
            description = "用于演示多副本节点并发抢占与均衡分配执行权",
            overlappingPolicy = OverlappingPolicy.CONCURRENT,
            maxConcurrency = 20
    )
    public JobResult runBalancedWork(JobContext ctx, BatchWorkParam param) throws InterruptedException {
        long sleepMs = (param != null && param.sleepMs() != null && param.sleepMs() > 0)
                ? Math.min(param.sleepMs(), 2_000L)
                : 120L;
        Thread.sleep(sleepMs);
        String nodeId = jobEngine.config().nodeId();
        String item = param == null || param.itemNo() == null ? "unknown" : param.itemNo();
        ctx.log().info("cluster-balanced-work 执行完成: item={}, nodeId={}", item, nodeId);
        return JobResult.ok("executed-by:" + nodeId + ":" + item);
    }

    @AtengJob(
            name = "cluster-failover-work",
            displayName = "集群强杀 Failover 接管任务",
            description = "attempt=1 时持锁阻塞供强杀节点模拟宕机，存活节点收回过期 ExecutionLease 后于 attempt>=2 完成接管",
            overlappingPolicy = OverlappingPolicy.CONCURRENT,
            maxConcurrency = 10,
            maxRetries = 0,
            failoverMaxRetries = 2
    )
    public JobResult runFailoverWork(JobContext ctx, FailoverWorkParam param) throws InterruptedException {
        String nodeId = jobEngine.config().nodeId();
        if (ctx.attempt() == 1) {
            long holdMs = (param != null && param.holdMs() != null && param.holdMs() > 0)
                    ? Math.min(param.holdMs(), 60_000L)
                    : 30_000L;
            ctx.log().info("attempt=1 开始持锁等待强杀演练: nodeId={}, holdMs={}", nodeId, holdMs);
            Thread.sleep(holdMs);
            return JobResult.ok("finished-without-crash:" + nodeId);
        }
        ctx.log().info("attempt={} 已由存活节点成功接管恢复: nodeId={}", ctx.attempt(), nodeId);
        return JobResult.ok("recovered-by:" + nodeId + ":attempt=" + ctx.attempt());
    }
}
