package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.HandlerRegistration;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证全部 {@code /internal/worker/*} 协议 Wire DTO 经纯 JDK {@link DefaultJobJsonCodec} 往返序列化无损。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class WorkerProtocolCodecTest {

    private final DefaultJobJsonCodec codec = new DefaultJobJsonCodec();

    @Test
    void roundTripsAllWorkerProtocolPayloadsWithDefaultJobJsonCodec() {
        HandlerRegistration registration = new HandlerRegistration(
                "default", "order-sync", "orders", "订单同步", "说明",
                TriggerType.CRON, "{\"cron\":\"0 */5 * * * *\",\"zoneId\":\"Asia/Shanghai\"}",
                "{\"batch\":10}", "{\"type\":\"object\"}",
                OverlappingPolicy.SKIP, MisfirePolicy.IGNORE, 60_000L,
                2, 10, 3, 5_000L, 1, 30_000L, true, 2, 300_000L);
        HandlerRegistration broadcastRegistration = new HandlerRegistration(
                "default", "cache-evict", "orders", "缓存清理", "广播清理",
                TriggerType.MANUAL, "{}", null, null,
                OverlappingPolicy.SKIP, MisfirePolicy.IGNORE, 60_000L,
                1, 0, 0, 5_000L, 1, 30_000L, true, 1, 300_000L, ExecutionMode.BROADCAST);
        RegisterHandlersPayload regReq = new RegisterHandlersPayload(
                "worker-1", "orders", List.of(registration, broadcastRegistration));
        RegisterHandlersPayload decodedReg = codec.fromJson(codec.toJson(regReq), RegisterHandlersPayload.class);
        assertThat(decodedReg).isEqualTo(regReq);
        assertThat(decodedReg.handlers().get(0).executionMode()).isEqualTo(ExecutionMode.CLUSTER);
        assertThat(decodedReg.handlers().get(1).executionMode()).isEqualTo(ExecutionMode.BROADCAST);

        ClaimBatchPayload claimReq = new ClaimBatchPayload(
                "worker-1", "orders", List.of("order-sync"), 4, 60_000L, 20_000L);
        assertThat(codec.fromJson(codec.toJson(claimReq), ClaimBatchPayload.class)).isEqualTo(claimReq);

        ClaimedExecution claimed = new ClaimedExecution(
                "exec-1", "default", "def-1", "order-sync", "orders", "order-sync",
                1, "worker-1", 1_767_000_060_000L, "{\"batch\":10}", 30_000L, 3, 5_000L, 0,
                "00-trace-span-01", 1_767_000_000_000L, 1_767_000_000_100L, TriggerSource.MANUAL);
        ClaimBatchResponse claimResp = new ClaimBatchResponse(List.of(claimed), 1_767_000_000_100L);
        assertThat(codec.fromJson(codec.toJson(claimResp), ClaimBatchResponse.class)).isEqualTo(claimResp);

        HeartbeatPayload hbReq = new HeartbeatPayload(
                "worker-1", "orders", List.of(new HeartbeatRequest.ExecutionLeaseRef("exec-1", 1)), 60_000L);
        assertThat(codec.fromJson(codec.toJson(hbReq), HeartbeatPayload.class)).isEqualTo(hbReq);

        HeartbeatResultPayload hbResp = new HeartbeatResultPayload(
                List.of("exec-cancel"), List.of("exec-lost"), 1_767_000_010_000L);
        assertThat(codec.fromJson(codec.toJson(hbResp), HeartbeatResultPayload.class)).isEqualTo(hbResp);

        ExecutionLogEntry logEntry = new ExecutionLogEntry(
                "exec-1", 1, 1L, "default", LogLevel.INFO, 1_767_000_000_200L, "processing");
        AppendLogsPayload logsReq = new AppendLogsPayload("worker-1", "orders", List.of(logEntry));
        assertThat(codec.fromJson(codec.toJson(logsReq), AppendLogsPayload.class)).isEqualTo(logsReq);

        CompleteExecutionPayload completeReq = new CompleteExecutionPayload(
                "exec-1", "orders", "worker-1", 1, JobExecutionStatus.SUCCEEDED, "ok", null, null, null);
        assertThat(codec.fromJson(codec.toJson(completeReq), CompleteExecutionPayload.class)).isEqualTo(completeReq);

        ExecutionEvent followUp = new ExecutionEvent(
                ExecutionEventType.ALERT_RECOVERED, "exec-1", "default", "order-sync", "orders", "order-sync",
                1, 1_767_000_001_000L, "recovered", null, null, 0, 0);
        CompleteExecutionResponse completeResp = new CompleteExecutionResponse(
                true, false, List.of(followUp), 1_767_000_001_000L);
        assertThat(codec.fromJson(codec.toJson(completeResp), CompleteExecutionResponse.class)).isEqualTo(completeResp);

        RetryExecutionPayload retryReq = new RetryExecutionPayload(
                "exec-1", "orders", "worker-1", 1, 5_000L, "TEMP", "retry me", "stack");
        assertThat(codec.fromJson(codec.toJson(retryReq), RetryExecutionPayload.class)).isEqualTo(retryReq);

        RetryExecutionResponse retryResp = new RetryExecutionResponse(true, false, 1_767_000_002_000L);
        assertThat(codec.fromJson(codec.toJson(retryResp), RetryExecutionResponse.class)).isEqualTo(retryResp);

        NodeHeartbeatPayload nodeHb = new NodeHeartbeatPayload(
                "worker-1", "orders", "host-1", "10.0.0.1", 2, List.of("order-sync"), 8, 1);
        assertThat(codec.fromJson(codec.toJson(nodeHb), NodeHeartbeatPayload.class)).isEqualTo(nodeHb);

        NodeDeregisterPayload dereg = new NodeDeregisterPayload("worker-1", "orders");
        assertThat(codec.fromJson(codec.toJson(dereg), NodeDeregisterPayload.class)).isEqualTo(dereg);

        WorkerErrorResponse err = new WorkerErrorResponse(403, "WORKER_GROUP_FORBIDDEN", "forbidden", "/internal/worker/claim");
        assertThat(codec.fromJson(codec.toJson(err), WorkerErrorResponse.class)).isEqualTo(err);
    }
}
