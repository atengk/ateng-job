package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.transport.http.protocol.AppendLogsPayload;
import io.github.atengk.job.transport.http.protocol.AppendLogsResponse;
import io.github.atengk.job.transport.http.protocol.ClaimBatchPayload;
import io.github.atengk.job.transport.http.protocol.ClaimBatchResponse;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionPayload;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionResponse;
import io.github.atengk.job.transport.http.protocol.DispatchShardsPayload;
import io.github.atengk.job.transport.http.protocol.DispatchShardsResponse;
import io.github.atengk.job.transport.http.protocol.GetShardSummaryPayload;
import io.github.atengk.job.transport.http.protocol.GetShardSummaryResponse;
import io.github.atengk.job.transport.http.protocol.HeartbeatPayload;
import io.github.atengk.job.transport.http.protocol.HeartbeatResultPayload;
import io.github.atengk.job.transport.http.protocol.NodeDeregisterPayload;
import io.github.atengk.job.transport.http.protocol.NodeHeartbeatPayload;
import io.github.atengk.job.transport.http.protocol.QueryShardResultsPayload;
import io.github.atengk.job.transport.http.protocol.QueryShardResultsResponse;
import io.github.atengk.job.transport.http.protocol.RegisterHandlersPayload;
import io.github.atengk.job.transport.http.protocol.RegisterHandlersResponse;
import io.github.atengk.job.transport.http.protocol.RetryExecutionPayload;
import io.github.atengk.job.transport.http.protocol.RetryExecutionResponse;
import io.github.atengk.job.transport.http.protocol.WorkerAuthHeaders;
import io.github.atengk.job.transport.http.protocol.WorkerErrorResponse;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.Objects;

/**
 * {@code ateng-job-server} 跨库机器传输控制器（{@code /internal/worker/*}）。
 *
 * <p>与控制台人机接口（{@code /ateng-job/api/v1/*}）完全隔离：不实现 {@code AdminApiControllerMarker}、
 * 使用独立 {@link WorkerMachineAuthenticator} 验签，先对网络层原始字节完成防篡改验签后再安全解压
 * {@code gzip} 并反序列化，内置有界体大小保护防压缩炸弹。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@RestController
@RequestMapping(WorkerProtocolPaths.BASE_PATH)
@ConditionalOnProperty(prefix = "ateng.job.server.worker-transport", name = "enabled", havingValue = "true")
public final class WorkerInternalController implements WorkerInternalControllerMarker {

    private static final Logger log = LoggerFactory.getLogger(WorkerInternalController.class);

    private final WorkerRequestDecoder decoder;
    private final WorkerTransportService service;

    public WorkerInternalController(WorkerMachineAuthenticator authenticator,
                                    WorkerTransportService service,
                                    JobJsonCodec jsonCodec,
                                    WorkerTransportProperties transportProperties) {
        Objects.requireNonNull(transportProperties, "transportProperties 不能为空");
        this.decoder = new WorkerRequestDecoder(
                authenticator, jsonCodec, transportProperties.getMaxDecompressedBodyBytes());
        this.service = Objects.requireNonNull(service, "service 不能为空");
    }

    @PostMapping(value = "/handlers/register", produces = MediaType.APPLICATION_JSON_VALUE)
    public RegisterHandlersResponse registerHandlers(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.HANDLERS_REGISTER, RegisterHandlersPayload.class);
        return service.registerHandlers(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/claim", produces = MediaType.APPLICATION_JSON_VALUE)
    public DeferredResult<ClaimBatchResponse> claim(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLAIM, ClaimBatchPayload.class);
        return service.claimBatch(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/heartbeat", produces = MediaType.APPLICATION_JSON_VALUE)
    public HeartbeatResultPayload heartbeat(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.HEARTBEAT, HeartbeatPayload.class);
        return service.heartbeat(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/logs", produces = MediaType.APPLICATION_JSON_VALUE)
    public AppendLogsResponse appendLogs(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.LOGS, AppendLogsPayload.class);
        return service.appendLogs(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/complete", produces = MediaType.APPLICATION_JSON_VALUE)
    public CompleteExecutionResponse complete(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.COMPLETE, CompleteExecutionPayload.class);
        return service.complete(
                parsed.worker(),
                parsed.payload(),
                request.getHeader(WorkerAuthHeaders.IDEMPOTENCY_KEY));
    }

    @PostMapping(value = "/retry", produces = MediaType.APPLICATION_JSON_VALUE)
    public RetryExecutionResponse retry(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.RETRY, RetryExecutionPayload.class);
        return service.retry(
                parsed.worker(),
                parsed.payload(),
                request.getHeader(WorkerAuthHeaders.IDEMPOTENCY_KEY));
    }

    @PostMapping(value = "/node/heartbeat", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> nodeHeartbeat(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.NODE_HEARTBEAT, NodeHeartbeatPayload.class);
        service.registerNodeHeartbeat(parsed.worker(), parsed.payload());
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/node/deregister", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> nodeDeregister(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.NODE_DEREGISTER, NodeDeregisterPayload.class);
        service.deregisterNode(parsed.worker(), parsed.payload());
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/shards/dispatch", produces = MediaType.APPLICATION_JSON_VALUE)
    public DispatchShardsResponse dispatchShards(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.SHARDS_DISPATCH, DispatchShardsPayload.class);
        return service.dispatchShards(
                parsed.worker(),
                parsed.payload(),
                request.getHeader(WorkerAuthHeaders.IDEMPOTENCY_KEY));
    }

    @PostMapping(value = "/shards/results", produces = MediaType.APPLICATION_JSON_VALUE)
    public QueryShardResultsResponse queryShardResults(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.SHARDS_RESULTS, QueryShardResultsPayload.class);
        return service.queryShardResults(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/shards/summary", produces = MediaType.APPLICATION_JSON_VALUE)
    public GetShardSummaryResponse getShardSummary(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.SHARDS_SUMMARY, GetShardSummaryPayload.class);
        return service.getShardSummary(parsed.worker(), parsed.payload());
    }

    @ExceptionHandler(WorkerRequestException.class)
    public ResponseEntity<WorkerErrorResponse> handleWorkerRequestException(WorkerRequestException ex,
                                                                            HttpServletRequest request) {
        String path = request == null ? "" : request.getRequestURI();
        return ResponseEntity.status(ex.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new WorkerErrorResponse(ex.status(), ex.code(), ex.getMessage(), path));
    }

    @ExceptionHandler({JobValidationException.class, IllegalArgumentException.class})
    public ResponseEntity<WorkerErrorResponse> handleValidation(RuntimeException ex, HttpServletRequest request) {
        String path = request == null ? "" : request.getRequestURI();
        String code = ex instanceof JobValidationException jve ? jve.errorCode() : "INVALID_ARGUMENT";
        return ResponseEntity.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .body(new WorkerErrorResponse(400, code, ex.getMessage(), path));
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public ResponseEntity<Void> handleClientDisconnect(AsyncRequestNotUsableException ex, HttpServletRequest request) {
        log.debug("远程 Worker 长轮询连接已断开: uri={}", request == null ? "" : request.getRequestURI());
        return null;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<WorkerErrorResponse> handleUnexpected(Exception ex, HttpServletRequest request) {
        String path = request == null ? "" : request.getRequestURI();
        log.error("处理 /internal/worker/* 请求发生未预期异常: uri={}", path, ex);
        return ResponseEntity.internalServerError()
                .contentType(MediaType.APPLICATION_JSON)
                .body(new WorkerErrorResponse(500, "INTERNAL_ERROR", "调度中心内部错误，请查看服务端日志", path));
    }
}
