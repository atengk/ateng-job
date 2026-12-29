package io.github.atengk.job.e2e;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.spring.annotation.AtengJob;
import jakarta.servlet.http.Cookie;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;

import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 接缝 3 Playwright E2E 专用测试后端启动夹具（仅位于 {@code src/test/java}，绝不进入生产 JAR）。
 *
 * <p>刻意置于独立包 {@code io.github.atengk.job.e2e} 且仅使用
 * {@link SpringBootConfiguration} + {@link EnableAutoConfiguration}，防止被同模块
 * {@code io.github.atengk.job.spring} 下的集成测试组件扫描误载入。挂载在非根
 * {@code context-path=/biz-app} 与自定义 {@code base-path=/ops-job}，内置强类型 DTO 任务
 * {@code order-dispatch}、可协作取消任务 {@code cancellable-wait-job}、50,000 行高频日志压测任务
 * {@code burst-log-50k-job}、广播任务 {@code broadcast-cache-refresh}、内置 {@code ateng.http} 处理器、
 * 数据库孤儿定义 {@code legacy-orphan-report} 及 M2 治理演练夹具（{@code global-cn-holidays} 公共日历、
 * {@code HTTP_PULL} 远程节点与部分失败广播现场），支持通过 {@code Bearer e2e-readonly}、
 * {@code Bearer e2e-tenant-writer} 与 {@code Bearer e2e-refreshed-admin} 切换权限主体。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
@SpringBootConfiguration
@EnableAutoConfiguration
public class ConsoleE2eServerMain {

    private static final int BURST_TOTAL_LINES = 50_000;
    private static final int BURST_BATCH_SIZE = 5_000;

    public record OrderDispatchParam(
            @NotBlank
            @Size(min = 3, max = 32)
            @JsonPropertyDescription("业务订单编号")
            String orderNo,
            @Min(1)
            @Max(100)
            @JsonPropertyDescription("失败重试上限")
            int retryLimit,
            @Email
            @JsonPropertyDescription("结果通知邮箱")
            String notifyEmail
    ) {
    }

    static class SampleE2eJobs {

        private final JobLogStore logStore;
        private final Clock clock;

        SampleE2eJobs(JobLogStore logStore, Clock clock) {
            this.logStore = logStore;
            this.clock = clock;
        }

        @AtengJob(
                name = "order-dispatch",
                displayName = "订单派发任务",
                description = "用于 E2E 动态 Schema 表单与 Cron 预览验证",
                cron = "0 */10 * * * *",
                zoneId = "Asia/Shanghai"
        )
        public JobResult dispatch(JobContext ctx, OrderDispatchParam param) {
            ctx.log().info("E2E 派发订单: orderNo={}", param == null ? "none" : param.orderNo());
            return JobResult.ok("dispatched:" + (param == null ? "empty" : param.orderNo()));
        }

        @AtengJob(
                name = "cancellable-wait-job",
                displayName = "可取消长任务",
                description = "用于 E2E 协作取消与人工重跑闭环验证"
        )
        public JobResult waitUntilCancelled(JobContext ctx) throws InterruptedException {
            ctx.log().info("开始等待协作取消信号");
            long deadline = System.currentTimeMillis() + 30_000L;
            while (System.currentTimeMillis() < deadline) {
                if (ctx.isCancelled()) {
                    ctx.log().warn("收到协作取消信号，安全收尾退出");
                    return JobResult.ok("cancelled-by-user");
                }
                Thread.sleep(100L);
            }
            ctx.log().info("等待窗口结束，正常完成");
            return JobResult.ok("completed");
        }

        @AtengJob(
                name = "burst-log-50k-job",
                displayName = "五万行高频日志压测任务",
                description = "用于 E2E 50,000 行原生 SSE 虚拟滚动与内存受控验证"
        )
        public JobResult emitBurstLogs(JobContext ctx) throws InterruptedException {
            String executionId = ctx.executionId();
            String tenantId = ctx.tenantId();
            int attempt = ctx.attempt();
            long seq = 1L;
            for (int offset = 0; offset < BURST_TOTAL_LINES; offset += BURST_BATCH_SIZE) {
                if (ctx.isCancelled()) {
                    return JobResult.ok("aborted-during-burst");
                }
                long now = clock.millis();
                List<ExecutionLogEntry> batch = new ArrayList<>(BURST_BATCH_SIZE);
                for (int i = 0; i < BURST_BATCH_SIZE; i++) {
                    long currentSeq = seq++;
                    LogLevel level = (currentSeq % 1000L == 0L) ? LogLevel.WARN : LogLevel.INFO;
                    String msg = String.format("BURST-LINE-%05d 高频结构化执行日志载荷", currentSeq);
                    batch.add(new ExecutionLogEntry(executionId, attempt, currentSeq, tenantId, level, now, msg));
                }
                logStore.appendBatch(batch);
                Thread.sleep(20L);
            }
            return JobResult.ok("emitted:" + BURST_TOTAL_LINES);
        }

        @AtengJob(
                name = "broadcast-cache-refresh",
                displayName = "缓存广播刷新任务",
                description = "用于 E2E 广播执行模式展示与全节点刷新验证",
                executionMode = ExecutionMode.BROADCAST
        )
        public JobResult refreshCache(JobContext ctx) {
            ctx.log().info("广播缓存刷新完成: executionId={}", ctx.executionId());
            return JobResult.ok("cache-refreshed");
        }
    }

    @Bean
    SampleE2eJobs sampleE2eJobs(JobLogStore logStore, Clock clock) {
        return new SampleE2eJobs(logStore, clock);
    }

    @Bean
    AtengJobAuthProvider e2eAuthProvider() {
        return request -> {
            String auth = request.getHeader("Authorization");
            if (auth != null) {
                String trimmed = auth.trim();
                if ("Bearer e2e-expired".equals(trimmed)) {
                    return Optional.empty();
                }
                if ("Bearer e2e-readonly".equals(trimmed)) {
                    return Optional.of(new JobPrincipal(
                            "readonly-user", "只读访客", Set.of(JobPermission.READ), Set.of()));
                }
                if ("Bearer e2e-tenant-writer".equals(trimmed)) {
                    return Optional.of(new JobPrincipal(
                            "tenant-writer",
                            "普通租户编排员",
                            Set.of(
                                    JobPermission.READ,
                                    JobPermission.LOG_READ,
                                    JobPermission.DEFINITION_WRITE,
                                    JobPermission.EXECUTION_TRIGGER,
                                    JobPermission.EXECUTION_CANCEL
                            ),
                            Set.of()));
                }
                if ("Bearer e2e-refreshed-admin".equals(trimmed)) {
                    return Optional.of(new JobPrincipal(
                            "refreshed-admin", "续期管理员", JobPermission.all(), Set.of()));
                }
            }
            Cookie[] cookies = request.getCookies();
            if (cookies != null) {
                for (Cookie cookie : cookies) {
                    if ("ateng_e2e_session".equals(cookie.getName()) && "cookie-ops".equals(cookie.getValue())) {
                        return Optional.of(new JobPrincipal(
                                "cookie-user", "同源Cookie操作员", JobPermission.all(), Set.of()));
                    }
                }
            }
            return Optional.of(new JobPrincipal(
                    "e2e-admin", "E2E 管理员", JobPermission.all(), Set.of()));
        };
    }

    @Bean
    ApplicationRunner seedOrphanDefinition(JobDefinitionStore definitionStore, Clock clock) {
        return args -> {
            long now = clock.millis();
            JobDefinition orphan = new JobDefinition(
                    new UuidV7Generator(clock).generate(),
                    TenantScope.DEFAULT_ID,
                    "legacy-orphan-report",
                    WorkerGroup.DEFAULT_NAME,
                    "deleted-legacy-handler",
                    "历史孤儿报表任务",
                    "代码中已移除对应 JobHandler，控制台应高亮提示",
                    TriggerType.MANUAL,
                    "{}",
                    null,
                    null,
                    OverlappingPolicy.SKIP,
                    MisfirePolicy.IGNORE,
                    60_000L,
                    0,
                    0,
                    0,
                    0,
                    5_000L,
                    1,
                    0L,
                    true,
                    null,
                    null,
                    0,
                    1,
                    300_000L,
                    null,
                    0,
                    null,
                    DefinitionSource.CONSOLE,
                    "seed",
                    0L,
                    now,
                    now
            );
            definitionStore.insertIfAbsent(orphan);
        };
    }

    @Bean
    ApplicationRunner seedM2GovernanceFixtures(JobClient jobClient,
                                               ExecutionTransport transport,
                                               JobLogStore logStore,
                                               Clock clock) {
        return args -> {
            long now = clock.millis();
            // 1. 预置平台公共 global 排除日历，供验证普通租户只读隔离与超管管理
            jobClient.saveOrUpdateCalendar(CreateExclusionCalendarRequest.builder("global-cn-holidays")
                    .tenantId(TenantScope.GLOBAL_ID)
                    .displayName("平台公共法定节假日")
                    .description("平台级公共排除日历，普通租户仅可只读引用")
                    .zoneId("Asia/Shanghai")
                    .rules(new ExclusionCalendarRules(
                            List.of("2026-10-01", "2026-10-02"),
                            List.of(),
                            List.of("SATURDAY", "SUNDAY"),
                            List.of()
                    ))
                    .updatedBy("seed")
                    .build());

            // 2. 注册跨库 HTTP_PULL 远程节点（2 个用于广播部分失败演练，其中 1 个随后下线触发 409 TARGET_NODE_OFFLINE）
            int workerRoleMask = NodeRole.toMask(EnumSet.of(NodeRole.WORKER));
            transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                    "remote-http-node-1",
                    "remote-broadcast",
                    "edge-host-1",
                    "10.20.0.11",
                    workerRoleMask,
                    List.of("broadcast-cache-refresh"),
                    8,
                    0,
                    now,
                    now,
                    WorkerTransportMode.HTTP_PULL
            ));
            transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                    "remote-http-node-2",
                    "remote-broadcast",
                    "edge-host-2",
                    "10.20.0.12",
                    workerRoleMask,
                    List.of("broadcast-cache-refresh"),
                    8,
                    0,
                    now,
                    now,
                    WorkerTransportMode.HTTP_PULL
            ));

            // 3. 创建远程广播定义并模拟 1 成功 + 1 失败且子节点随后离线的完整现场
            jobClient.createDefinition(CreateJobDefinitionRequest.builder("remote-cache-sync", "broadcast-cache-refresh")
                    .tenantId(TenantScope.DEFAULT_ID)
                    .workerGroup("remote-broadcast")
                    .displayName("远程集群缓存广播同步")
                    .description("用于 E2E 广播父子进度条、子日志流与单节点离线 409 重跑验证")
                    .triggerType(TriggerType.MANUAL)
                    .executionMode(ExecutionMode.BROADCAST)
                    .enabled(true)
                    .updatedBy("seed")
                    .build());

            jobClient.triggerDefinition(TriggerJobRequest.builder("remote-cache-sync")
                    .tenantId(TenantScope.DEFAULT_ID)
                    .bizKey("e2e-broadcast-partial")
                    .triggeredBy("seed")
                    .build());

            long claimNow = now + 100L;
            List<ClaimedExecution> node1Claimed = transport.claimBatch(
                    "remote-http-node-1", "remote-broadcast", List.of("broadcast-cache-refresh"),
                    claimNow, claimNow + 60_000L, 4);
            if (!node1Claimed.isEmpty()) {
                ClaimedExecution child1 = node1Claimed.get(0);
                logStore.appendBatch(List.of(
                        new ExecutionLogEntry(
                                child1.id(), 1, 1L, TenantScope.DEFAULT_ID, LogLevel.INFO, claimNow + 10L,
                                "E2E 广播子节点 remote-http-node-1 缓存刷新成功"
                        )
                ));
                transport.completeWithEvents(new ExecutionCompletion(
                        child1.id(), "remote-http-node-1", 1, JobExecutionStatus.SUCCEEDED,
                        claimNow + 50L, "refreshed 128 keys", null, null, null
                ));
            }

            List<ClaimedExecution> node2Claimed = transport.claimBatch(
                    "remote-http-node-2", "remote-broadcast", List.of("broadcast-cache-refresh"),
                    claimNow, claimNow + 60_000L, 4);
            if (!node2Claimed.isEmpty()) {
                ClaimedExecution child2 = node2Claimed.get(0);
                logStore.appendBatch(List.of(
                        new ExecutionLogEntry(
                                child2.id(), 1, 1L, TenantScope.DEFAULT_ID, LogLevel.ERROR, claimNow + 20L,
                                "E2E 广播子节点 remote-http-node-2 缓存连接池耗尽"
                        )
                ));
                transport.completeWithEvents(new ExecutionCompletion(
                        child2.id(), "remote-http-node-2", 1, JobExecutionStatus.FAILED,
                        claimNow + 80L, null, "CACHE_TIMEOUT", "远程节点连接池耗尽", null
                ));
            }

            // 将 remote-http-node-2 标记为 OFFLINE，验证控制台对其失败子执行触发定向重跑时真实返回 409 TARGET_NODE_OFFLINE
            transport.deregisterNode("remote-http-node-2", claimNow + 120L);
        };
    }

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getProperty("e2e.port", "18088"));
        String dbUrl = "jdbc:h2:mem:ateng_job_e2e_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        SpringApplication.run(ConsoleE2eServerMain.class,
                "--server.port=" + port,
                "--server.servlet.context-path=/biz-app",
                "--spring.datasource.url=" + dbUrl,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker.max-concurrency=4",
                "--ateng.job.worker.heartbeat-interval=500ms",
                "--ateng.job.worker.poll-min-backoff=40ms",
                "--ateng.job.worker.poll-max-backoff=100ms",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.http-job.enabled=true",
                "--ateng.job.http-job.ssrf.allow-hosts[0]=127.0.0.1",
                "--ateng.job.console.enabled=true",
                "--ateng.job.console.base-path=/ops-job",
                "--ateng.job.console.frame-ancestors='self',http://127.0.0.1:18089");
    }
}
