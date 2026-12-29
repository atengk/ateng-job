package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.transport.http.protocol.ClaimBatchResponse;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.async.DeferredResult;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link WorkerLongPollClaimService} 非阻塞长轮询单元测试：
 * 验证即时命中不挂起、挂起遇 {@code ScheduleWakeupNotifier} 瞬时唤醒、超时返回 200 空列表与优雅停机即时释放。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class WorkerLongPollClaimServiceTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-29T06:30:00Z"), ZoneOffset.UTC);

    @Test
    void returnsImmediatelyWhenExecutionAvailableAndWakesPromptlyOnNotifyDue() throws Exception {
        InMemoryScheduleWakeupNotifier wakeupNotifier = new InMemoryScheduleWakeupNotifier();
        ConcurrentLinkedQueue<ClaimedExecution> queue = new ConcurrentLinkedQueue<>();
        try (WorkerLongPollClaimService service = new WorkerLongPollClaimService(
                FIXED_CLOCK, wakeupNotifier, Duration.ofSeconds(20), Duration.ofSeconds(30), 100, false)) {

            // 1. 已有就绪任务时立即返回且零挂起句柄
            queue.add(sampleClaimed("exec-immediate"));
            DeferredResult<ClaimBatchResponse> immediate = service.claimAsync(
                    "orders", 10_000L, () -> pollOne(queue));
            assertThat(immediate.hasResult()).isTrue();
            ClaimBatchResponse immediateResp = (ClaimBatchResponse) immediate.getResult();
            assertThat(immediateResp.executions()).extracting(ClaimedExecution::id).containsExactly("exec-immediate");
            assertThat(service.activeLongPollCount()).isZero();

            // 2. 无任务时异步挂起，发布 notifyDue 后亚秒级唤醒认领
            DeferredResult<ClaimBatchResponse> waiting = service.claimAsync(
                    "orders", 10_000L, () -> pollOne(queue));
            assertThat(waiting.hasResult()).isFalse();
            assertThat(service.activeLongPollCount()).isEqualTo(1);

            CountDownLatch completed = new CountDownLatch(1);
            long wakeStartNanos = System.nanoTime();
            queue.add(sampleClaimed("exec-woken"));
            wakeupNotifier.notifyDue("orders");

            long deadline = System.currentTimeMillis() + 5_000L;
            while (!waiting.hasResult() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            if (waiting.hasResult()) {
                completed.countDown();
            }
            long wakeElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wakeStartNanos);

            assertThat(completed.await(1, TimeUnit.SECONDS)).isTrue();
            ClaimBatchResponse wokenResp = (ClaimBatchResponse) waiting.getResult();
            assertThat(wokenResp.executions()).extracting(ClaimedExecution::id).containsExactly("exec-woken");
            assertThat(wakeElapsedMs).isLessThan(1_000L);
            assertThat(service.activeLongPollCount()).isZero();
        }
    }

    @Test
    void timesOutWithEmptyListAndReleasesAllWaitersOnClose() throws Exception {
        InMemoryScheduleWakeupNotifier wakeupNotifier = new InMemoryScheduleWakeupNotifier();
        try (WorkerLongPollClaimService service = new WorkerLongPollClaimService(
                FIXED_CLOCK, wakeupNotifier, Duration.ofSeconds(20), Duration.ofSeconds(30), 100, false)) {

            // 1. 短超时到期后以 200 空列表收口
            DeferredResult<ClaimBatchResponse> timeoutWait = service.claimAsync("orders", 120L, List::of);
            assertThat(timeoutWait.hasResult()).isFalse();
            long deadline = System.currentTimeMillis() + 3_000L;
            while (!timeoutWait.hasResult() && System.currentTimeMillis() < deadline) {
                Thread.sleep(15);
            }
            assertThat(timeoutWait.hasResult()).isTrue();
            ClaimBatchResponse emptyResp = (ClaimBatchResponse) timeoutWait.getResult();
            assertThat(emptyResp.executions()).isEmpty();
            assertThat(emptyResp.serverNowMs()).isEqualTo(FIXED_CLOCK.millis());
            assertThat(service.activeLongPollCount()).isZero();

            // 2. 长时间挂起时 close() 必须立即释放全部等待句柄
            DeferredResult<ClaimBatchResponse> longWait = service.claimAsync("billing", 30_000L, List::of);
            assertThat(longWait.hasResult()).isFalse();
            assertThat(service.activeLongPollCount()).isEqualTo(1);

            service.close();
            assertThat(longWait.hasResult()).isTrue();
            assertThat(((ClaimBatchResponse) longWait.getResult()).executions()).isEmpty();
            assertThat(service.activeLongPollCount()).isZero();
        }
    }

    @Test
    void releasesSlotWhenSubscribeFailsAndBoundsIdleGroupBuckets() {
        ScheduleWakeupNotifier failingNotifier = new ScheduleWakeupNotifier() {
            @Override
            public void notifyDue(String workerGroup) {
            }

            @Override
            public AutoCloseable subscribe(String workerGroup, Runnable listener) {
                throw new IllegalStateException("模拟订阅故障");
            }
        };
        try (WorkerLongPollClaimService service = new WorkerLongPollClaimService(
                FIXED_CLOCK, failingNotifier, Duration.ofSeconds(20), Duration.ofSeconds(30), 2, false)) {
            assertThatThrownBy(() -> service.claimAsync("orders", 5_000L, List::of))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(service.activeLongPollCount()).isZero();
        }
    }

    private static List<ClaimedExecution> pollOne(ConcurrentLinkedQueue<ClaimedExecution> queue) {
        ClaimedExecution next = queue.poll();
        return next == null ? List.of() : List.of(next);
    }

    private static ClaimedExecution sampleClaimed(String id) {
        long now = FIXED_CLOCK.millis();
        return new ClaimedExecution(
                id, "default", "def-1", "order-sync", "orders", "order-sync",
                1, "worker-1", now + 60_000L, null, 0L, 0, 5_000L, 0, null, now, now);
    }
}
