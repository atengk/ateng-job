package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.transport.http.protocol.AppendLogsPayload;
import io.github.atengk.job.transport.http.protocol.AppendLogsResponse;
import io.github.atengk.job.transport.http.protocol.ClaimBatchPayload;
import io.github.atengk.job.transport.http.protocol.ClaimBatchResponse;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionPayload;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionResponse;
import io.github.atengk.job.transport.http.protocol.HeartbeatPayload;
import io.github.atengk.job.transport.http.protocol.HeartbeatResultPayload;
import io.github.atengk.job.transport.http.protocol.NodeDeregisterPayload;
import io.github.atengk.job.transport.http.protocol.NodeHeartbeatPayload;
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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.GZIPInputStream;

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
@ConditionalOnProperty(prefix = "ateng.job.server.worker-transport", name = "enabled", havingValue = "true", matchIfMissing = true)
public final class WorkerInternalController {

    private static final Logger log = LoggerFactory.getLogger(WorkerInternalController.class);
    private static final int READ_BUFFER_SIZE = 8192;

    private final WorkerMachineAuthenticator authenticator;
    private final WorkerTransportService service;
    private final JobJsonCodec jsonCodec;
    private final int maxDecompressedBodyBytes;

    public WorkerInternalController(WorkerMachineAuthenticator authenticator,
                                    WorkerTransportService service,
                                    JobJsonCodec jsonCodec,
                                    WorkerTransportProperties transportProperties) {
        this.authenticator = Objects.requireNonNull(authenticator, "authenticator 不能为空");
        this.service = Objects.requireNonNull(service, "service 不能为空");
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        Objects.requireNonNull(transportProperties, "transportProperties 不能为空");
        this.maxDecompressedBodyBytes = Math.max(4096, transportProperties.getMaxDecompressedBodyBytes());
    }

    @PostMapping(value = "/handlers/register", produces = MediaType.APPLICATION_JSON_VALUE)
    public RegisterHandlersResponse registerHandlers(HttpServletRequest request) {
        AuthenticatedPayload<RegisterHandlersPayload> parsed = authenticateAndDecode(
                request, WorkerProtocolPaths.HANDLERS_REGISTER, RegisterHandlersPayload.class);
        return service.registerHandlers(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/claim", produces = MediaType.APPLICATION_JSON_VALUE)
    public DeferredResult<ClaimBatchResponse> claim(HttpServletRequest request) {
        AuthenticatedPayload<ClaimBatchPayload> parsed = authenticateAndDecode(
                request, WorkerProtocolPaths.CLAIM, ClaimBatchPayload.class);
        return service.claimBatch(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/heartbeat", produces = MediaType.APPLICATION_JSON_VALUE)
    public HeartbeatResultPayload heartbeat(HttpServletRequest request) {
        AuthenticatedPayload<HeartbeatPayload> parsed = authenticateAndDecode(
                request, WorkerProtocolPaths.HEARTBEAT, HeartbeatPayload.class);
        return service.heartbeat(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/logs", produces = MediaType.APPLICATION_JSON_VALUE)
    public AppendLogsResponse appendLogs(HttpServletRequest request) {
        AuthenticatedPayload<AppendLogsPayload> parsed = authenticateAndDecode(
                request, WorkerProtocolPaths.LOGS, AppendLogsPayload.class);
        return service.appendLogs(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/complete", produces = MediaType.APPLICATION_JSON_VALUE)
    public CompleteExecutionResponse complete(HttpServletRequest request) {
        AuthenticatedPayload<CompleteExecutionPayload> parsed = authenticateAndDecode(
                request, WorkerProtocolPaths.COMPLETE, CompleteExecutionPayload.class);
        return service.complete(
                parsed.worker(),
                parsed.payload(),
                request.getHeader(WorkerAuthHeaders.IDEMPOTENCY_KEY));
    }

    @PostMapping(value = "/retry", produces = MediaType.APPLICATION_JSON_VALUE)
    public RetryExecutionResponse retry(HttpServletRequest request) {
        AuthenticatedPayload<RetryExecutionPayload> parsed = authenticateAndDecode(
                request, WorkerProtocolPaths.RETRY, RetryExecutionPayload.class);
        return service.retry(
                parsed.worker(),
                parsed.payload(),
                request.getHeader(WorkerAuthHeaders.IDEMPOTENCY_KEY));
    }

    @PostMapping(value = "/node/heartbeat", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> nodeHeartbeat(HttpServletRequest request) {
        AuthenticatedPayload<NodeHeartbeatPayload> parsed = authenticateAndDecode(
                request, WorkerProtocolPaths.NODE_HEARTBEAT, NodeHeartbeatPayload.class);
        service.registerNodeHeartbeat(parsed.worker(), parsed.payload());
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/node/deregister", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> nodeDeregister(HttpServletRequest request) {
        AuthenticatedPayload<NodeDeregisterPayload> parsed = authenticateAndDecode(
                request, WorkerProtocolPaths.NODE_DEREGISTER, NodeDeregisterPayload.class);
        service.deregisterNode(parsed.worker(), parsed.payload());
        return ResponseEntity.noContent().build();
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

    private <T> AuthenticatedPayload<T> authenticateAndDecode(HttpServletRequest request,
                                                              String canonicalPath,
                                                              Class<T> payloadType) {
        // 1. 有界读取网络层原始请求体字节（未解压前）
        byte[] rawBody = readBoundedBytes(request);
        // 2. 先校验独立机器鉴权与 HMAC 签名（覆盖原始网络字节），防止未认证解压攻击
        AuthenticatedWorker worker = authenticator.authenticate(request, canonicalPath, rawBody);
        // 3. 若声明 Content-Encoding: gzip 则有界解压防炸弹
        byte[] jsonBytes = decodeContentEncoding(request, rawBody);
        String jsonText = new String(jsonBytes, StandardCharsets.UTF_8);
        try {
            T payload = jsonCodec.fromJson(jsonText, payloadType);
            if (payload == null) {
                throw WorkerRequestException.badRequest("INVALID_JSON", "请求体 JSON 不能为空");
            }
            return new AuthenticatedPayload<>(worker, payload);
        } catch (WorkerRequestException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw WorkerRequestException.badRequest("INVALID_JSON", "请求体 JSON 解析失败: " + ex.getMessage());
        }
    }

    private byte[] readBoundedBytes(HttpServletRequest request) {
        try (InputStream in = request.getInputStream()) {
            return readBoundedStream(in, maxDecompressedBodyBytes);
        } catch (IOException ex) {
            throw WorkerRequestException.badRequest("IO_READ_ERROR", "读取请求体失败: " + ex.getMessage());
        }
    }

    private byte[] decodeContentEncoding(HttpServletRequest request, byte[] rawBody) {
        String encoding = request.getHeader(WorkerAuthHeaders.CONTENT_ENCODING);
        if (encoding == null || encoding.isBlank()) {
            return rawBody;
        }
        String normalized = encoding.trim().toLowerCase(Locale.ROOT);
        if (WorkerAuthHeaders.GZIP_ENCODING.equals(normalized)) {
            try (GZIPInputStream gzipIn = new GZIPInputStream(new ByteArrayInputStream(rawBody))) {
                return readBoundedStream(gzipIn, maxDecompressedBodyBytes);
            } catch (WorkerRequestException ex) {
                throw ex;
            } catch (IOException ex) {
                throw WorkerRequestException.badRequest("INVALID_GZIP", "gzip 请求体解压失败: " + ex.getMessage());
            }
        }
        throw WorkerRequestException.badRequest("UNSUPPORTED_CONTENT_ENCODING", "不支持的 Content-Encoding: " + encoding);
    }

    private static byte[] readBoundedStream(InputStream in, int limitBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(4096, limitBytes));
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > limitBytes) {
                throw WorkerRequestException.payloadTooLarge("请求体超过允许上限 (" + limitBytes + " 字节)");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private record AuthenticatedPayload<T>(AuthenticatedWorker worker, T payload) {
    }
}
