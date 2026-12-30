package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.HandlerRegistration;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;
import io.github.atengk.job.core.model.ShardDispatchItem;
import io.github.atengk.job.core.model.ShardResultItem;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowNodeType;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.transport.http.protocol.client.ClientDefinitionProtocol;
import io.github.atengk.job.transport.http.protocol.client.ClientExecutionProtocol;
import io.github.atengk.job.transport.http.protocol.client.ClientNodeProtocol;
import io.github.atengk.job.transport.http.protocol.client.ClientWorkflowProtocol;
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

        DispatchShardsPayload dispatchShardsReq = new DispatchShardsPayload(
                "parent-1", "map-1", "orders", "worker-1", 1, 2,
                List.of(new ShardDispatchItem(0, "{\"id\":1}"), new ShardDispatchItem(1, "{\"id\":2}")));
        assertThat(codec.fromJson(codec.toJson(dispatchShardsReq), DispatchShardsPayload.class))
                .isEqualTo(dispatchShardsReq);
        DispatchShardsResponse dispatchShardsResp = new DispatchShardsResponse(true, 2, 0, 1_767_000_003_000L);
        assertThat(codec.fromJson(codec.toJson(dispatchShardsResp), DispatchShardsResponse.class))
                .isEqualTo(dispatchShardsResp);

        QueryShardResultsPayload queryShardResultsReq = new QueryShardResultsPayload("parent-1", "orders", -1, 200);
        assertThat(codec.fromJson(codec.toJson(queryShardResultsReq), QueryShardResultsPayload.class))
                .isEqualTo(queryShardResultsReq);
        QueryShardResultsResponse queryShardResultsResp = new QueryShardResultsResponse(
                List.of(new ShardResultItem("s-0", 0, JobExecutionStatus.SUCCEEDED, "ok", "{\"sum\":10}", null, null)),
                0, true, 1_767_000_004_000L);
        assertThat(codec.fromJson(codec.toJson(queryShardResultsResp), QueryShardResultsResponse.class))
                .isEqualTo(queryShardResultsResp);

        GetShardSummaryPayload shardSummaryReq = new GetShardSummaryPayload("parent-1", "orders");
        assertThat(codec.fromJson(codec.toJson(shardSummaryReq), GetShardSummaryPayload.class))
                .isEqualTo(shardSummaryReq);
        GetShardSummaryResponse shardSummaryResp = new GetShardSummaryResponse(
                new ShardSummaryStats(10, 1, 2, 6, 1, 0, 0), 1_767_000_005_000L);
        assertThat(codec.fromJson(codec.toJson(shardSummaryResp), GetShardSummaryResponse.class))
                .isEqualTo(shardSummaryResp);
    }

    @Test
    void roundTripsAllRemoteClientProtocolPayloadsWithDefaultJobJsonCodec() {
        ClientExecutionProtocol.EnqueuePayload enqueuePayload = new ClientExecutionProtocol.EnqueuePayload(
                "tenant-a", "order-sync", "{\"id\":1}", null, 5_000L, "biz-1", "svc",
                TriggerSource.ONE_SHOT, BizKeyConflictPolicy.RESCHEDULE_IF_PENDING,
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        assertThat(codec.fromJson(codec.toJson(enqueuePayload), ClientExecutionProtocol.EnqueuePayload.class))
                .isEqualTo(enqueuePayload);
        ClientExecutionProtocol.EnqueueResponse enqueueResp = new ClientExecutionProtocol.EnqueueResponse("exec-1");
        assertThat(codec.fromJson(codec.toJson(enqueueResp), ClientExecutionProtocol.EnqueueResponse.class))
                .isEqualTo(enqueueResp);

        ClientExecutionProtocol.CancelByBizKeyPayload cancelBiz =
                new ClientExecutionProtocol.CancelByBizKeyPayload("tenant-a", "order-sync", "biz-1");
        assertThat(codec.fromJson(codec.toJson(cancelBiz), ClientExecutionProtocol.CancelByBizKeyPayload.class))
                .isEqualTo(cancelBiz);
        ClientExecutionProtocol.CancelResponse cancelResp =
                new ClientExecutionProtocol.CancelResponse(CancelResult.CANCELLED_IMMEDIATELY);
        assertThat(codec.fromJson(codec.toJson(cancelResp), ClientExecutionProtocol.CancelResponse.class))
                .isEqualTo(cancelResp);

        JobExecution execution = new JobExecution(
                "exec-1", "tenant-a", "def-1", "order-sync", "orders", "order-sync",
                TriggerSource.MANUAL, "ops", JobExecutionStatus.SUCCEEDED,
                1_767_000_000_000L, 1_767_000_000_100L, 1_767_000_000_500L,
                1, 3, 0, "worker-1", false, "biz-1", "{\"id\":1}", "ok",
                null, null, null, null, null, null, null,
                1_767_000_000_000L, 1_767_000_000_500L, ExecutionKind.STANDARD);
        ClientExecutionProtocol.ExecutionLookupResponse execLookup =
                new ClientExecutionProtocol.ExecutionLookupResponse(true, execution);
        assertThat(codec.fromJson(codec.toJson(execLookup), ClientExecutionProtocol.ExecutionLookupResponse.class))
                .isEqualTo(execLookup);

        JobDefinition definition = new JobDefinition(
                "def-1", "tenant-a", "order-sync", "orders", "order-sync", "订单同步", "desc",
                TriggerType.CRON, "{\"cron\":\"0 */5 * * * *\",\"zoneId\":\"UTC\"}", "{\"id\":1}",
                "{\"type\":\"object\"}", OverlappingPolicy.SKIP, MisfirePolicy.IGNORE, 60_000L,
                0, 0, 0, 2, 5_000L, 1, 30_000L, true, 1_767_000_300_000L, null,
                0, 1, 300_000L, null, 0, "cn-holidays", DefinitionSource.API, "ops", 1L,
                1_767_000_000_000L, 1_767_000_000_000L, ExecutionMode.CLUSTER);
        ClientDefinitionProtocol.DefinitionLookupResponse defLookup =
                new ClientDefinitionProtocol.DefinitionLookupResponse(true, definition);
        assertThat(codec.fromJson(codec.toJson(defLookup), ClientDefinitionProtocol.DefinitionLookupResponse.class))
                .isEqualTo(defLookup);

        CreateJobDefinitionRequest createReq = CreateJobDefinitionRequest.builder("order-sync", "order-sync")
                .tenantId("tenant-a")
                .workerGroup("orders")
                .cron("0 */5 * * * *", "Asia/Shanghai")
                .reason("init")
                .build();
        assertThat(codec.fromJson(codec.toJson(createReq), CreateJobDefinitionRequest.class)).isEqualTo(createReq);

        UpdateJobDefinitionRequest updateReq = UpdateJobDefinitionRequest.builder("order-sync", 1L)
                .tenantId("tenant-a")
                .description("")
                .updatedBy("ops")
                .reason("clear desc")
                .build();
        assertThat(codec.fromJson(codec.toJson(updateReq), UpdateJobDefinitionRequest.class)).isEqualTo(updateReq);

        DefinitionRevision revision = new DefinitionRevision(
                "rev-1", "tenant-a", "def-1", "order-sync", 1L, DefinitionRevisionAction.CREATE,
                null, "init", "ops", "{\"displayName\":\"订单同步\"}", "{\"changedFields\":[]}",
                1_767_000_000_000L);
        RollbackJobDefinitionRequest rollbackReq = RollbackJobDefinitionRequest.builder("order-sync", 1L)
                .tenantId("tenant-a")
                .expectedVersion(2L)
                .reason("revert")
                .updatedBy("ops")
                .build();
        assertThat(codec.fromJson(codec.toJson(rollbackReq), RollbackJobDefinitionRequest.class)).isEqualTo(rollbackReq);
        RollbackDefinitionResult rollbackResp = new RollbackDefinitionResult(definition, revision);
        assertThat(codec.fromJson(codec.toJson(rollbackResp), RollbackDefinitionResult.class)).isEqualTo(rollbackResp);

        CronPreviewResult preview = new CronPreviewResult(
                "0 0 9 * * *", "Asia/Shanghai",
                List.of(new CronPreviewResult.FireTime("2026-12-30T09:00:00+08:00", 1_767_056_400_000L)),
                "cn-holidays", false);
        assertThat(codec.fromJson(codec.toJson(preview), CronPreviewResult.class)).isEqualTo(preview);

        WorkerNodeInfo nodeInfo = new WorkerNodeInfo(
                "worker-1", "orders", "host-1", "10.0.0.2", 2, List.of("order-sync"),
                8, 1, WorkerNodeStatus.ONLINE, 1_767_000_000_000L, 1_767_000_010_000L,
                WorkerTransportMode.HTTP_PULL);
        ClientNodeProtocol.WorkerNodeLookupResponse nodeLookup =
                new ClientNodeProtocol.WorkerNodeLookupResponse(true, nodeInfo);
        assertThat(codec.fromJson(codec.toJson(nodeLookup), ClientNodeProtocol.WorkerNodeLookupResponse.class))
                .isEqualTo(nodeLookup);

        ClientExecutionProtocol.QueryShardsPayload queryShardsReq =
                new ClientExecutionProtocol.QueryShardsPayload("parent-1", JobExecutionStatus.FAILED, 1, 50);
        assertThat(codec.fromJson(codec.toJson(queryShardsReq), ClientExecutionProtocol.QueryShardsPayload.class))
                .isEqualTo(queryShardsReq);
        ClientExecutionProtocol.QueryShardsResponse queryShardsResp = new ClientExecutionProtocol.QueryShardsResponse(
                "parent-1", JobExecutionStatus.FAILED, null,
                new ShardSummaryStats(4, 0, 0, 3, 1, 0, 0), 100.0, 1, 50, 1L, List.of(execution));
        assertThat(codec.fromJson(codec.toJson(queryShardsResp), ClientExecutionProtocol.QueryShardsResponse.class))
                .isEqualTo(queryShardsResp);
        ClientExecutionProtocol.ResumeShardingPayload resumeShardingReq =
                new ClientExecutionProtocol.ResumeShardingPayload("parent-1", null, 5_000L, "biz-r", "ops", null);
        assertThat(codec.fromJson(codec.toJson(resumeShardingReq), ClientExecutionProtocol.ResumeShardingPayload.class))
                .isEqualTo(resumeShardingReq);

        WorkflowDag wfDag = WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("step-1", "order-sync"))
                .build();
        WorkflowDefinition wfDef = new WorkflowDefinition(
                "wf-1", "tenant-a", "wf-order-flow", "订单流", "desc", codec.toJson(wfDag),
                TriggerType.MANUAL, "{}", "{\"k\":1}", OverlappingPolicy.SKIP, MisfirePolicy.IGNORE, 60_000L,
                WorkflowFailurePolicy.FAIL_FAST, 1, 0, 0, true, null, null,
                0, 1, 300_000L, null, 0, null, DefinitionSource.API, "ops",
                1L, 1_767_000_000_000L, 1_767_000_000_000L);
        WorkflowRevision wfRev = new WorkflowRevision(
                "wrev-1", "tenant-a", "wf-1", "wf-order-flow", 1L, WorkflowRevisionAction.CREATE,
                null, "init", "ops", "{}", null, 1_767_000_000_000L);
        WorkflowRun wfRun = new WorkflowRun(
                "wrun-1", "tenant-a", "wf-1", "wf-order-flow", TriggerSource.MANUAL, "ops",
                WorkflowRunStatus.RUNNING, WorkflowFailurePolicy.FAIL_FAST, 1_767_000_000_000L,
                1_767_000_000_100L, null, false, "biz-wf-1", "{\"k\":1}", wfDef.dagJson(),
                null, null, null, null, 1L, 1_767_000_000_000L, 1_767_000_000_100L);
        WorkflowNodeRun wfNodeRun = new WorkflowNodeRun(
                "wnode-1", "wrun-1", "tenant-a", "step-1", WorkflowNodeType.TASK,
                WorkflowNodeRunStatus.SUCCEEDED, "order-sync", "exec-1", null, null,
                "{\"ok\":true}", null, null, 1_767_000_000_100L, 1_767_000_000_200L,
                1L, 1_767_000_000_000L, 1_767_000_000_200L);

        CreateWorkflowDefinitionRequest createWfReq = CreateWorkflowDefinitionRequest.builder("wf-order-flow")
                .tenantId("tenant-a").dag(wfDag).reason("init").build();
        assertThat(codec.fromJson(codec.toJson(createWfReq), CreateWorkflowDefinitionRequest.class))
                .isEqualTo(createWfReq);
        UpdateWorkflowDefinitionRequest updateWfReq = UpdateWorkflowDefinitionRequest.builder("wf-order-flow", 1L)
                .tenantId("tenant-a").displayName("订单流V2").build();
        assertThat(codec.fromJson(codec.toJson(updateWfReq), UpdateWorkflowDefinitionRequest.class))
                .isEqualTo(updateWfReq);
        RollbackWorkflowDefinitionRequest rollbackWfReq = RollbackWorkflowDefinitionRequest
                .builder("wf-order-flow", 1L).tenantId("tenant-a").expectedVersion(2L).build();
        assertThat(codec.fromJson(codec.toJson(rollbackWfReq), RollbackWorkflowDefinitionRequest.class))
                .isEqualTo(rollbackWfReq);
        RollbackWorkflowResult rollbackWfRes = new RollbackWorkflowResult(wfDef, wfRev);
        assertThat(codec.fromJson(codec.toJson(rollbackWfRes), RollbackWorkflowResult.class))
                .isEqualTo(rollbackWfRes);

        ClientWorkflowProtocol.WorkflowLookupResponse wfLookup =
                new ClientWorkflowProtocol.WorkflowLookupResponse(true, wfDef);
        assertThat(codec.fromJson(codec.toJson(wfLookup), ClientWorkflowProtocol.WorkflowLookupResponse.class))
                .isEqualTo(wfLookup);
        ClientWorkflowProtocol.TriggerWorkflowPayload wfTrigger = new ClientWorkflowProtocol.TriggerWorkflowPayload(
                "tenant-a", "wf-order-flow", "{\"k\":1}", true, null, 3_000L, "biz-wf-1",
                BizKeyConflictPolicy.IGNORE_EXISTING, TriggerSource.MANUAL, "ops");
        assertThat(codec.fromJson(codec.toJson(wfTrigger), ClientWorkflowProtocol.TriggerWorkflowPayload.class))
                .isEqualTo(wfTrigger);
        ClientWorkflowProtocol.WorkflowRunDetailLookupResponse wfDetailLookup =
                new ClientWorkflowProtocol.WorkflowRunDetailLookupResponse(
                        true, new WorkflowRunDetail(wfRun, List.of(wfNodeRun)));
        assertThat(codec.fromJson(codec.toJson(wfDetailLookup),
                ClientWorkflowProtocol.WorkflowRunDetailLookupResponse.class))
                .isEqualTo(wfDetailLookup);
        ClientWorkflowProtocol.ResumeWorkflowPayload wfResume = new ClientWorkflowProtocol.ResumeWorkflowPayload(
                "wrun-1", List.of("step-1"), "{\"k\":2}", true, null, 1_000L, "biz-res-1", "ops");
        assertThat(codec.fromJson(codec.toJson(wfResume), ClientWorkflowProtocol.ResumeWorkflowPayload.class))
                .isEqualTo(wfResume);
    }
}
