package io.github.atengk.job.sample.quickstart;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 定时任务示例：每 2 秒执行一次无参心跳上报（首次启动自动按 DB-Wins 建档）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@Component
public class HeartbeatReportJob {

    private final AtomicInteger runCount = new AtomicInteger();

    @AtengJob(
            name = "quickstart-heartbeat",
            displayName = "示例定时心跳",
            description = "每 2 秒触发一次的健康心跳示范任务",
            cron = "*/2 * * * * *",
            zoneId = "Asia/Shanghai"
    )
    public void report(JobContext ctx) {
        int current = runCount.incrementAndGet();
        ctx.log().info("定时心跳执行成功: count={}, executionId={}", current, ctx.executionId());
    }

    public int runCount() {
        return runCount.get();
    }
}
