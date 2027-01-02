package io.github.atengk.job.admin.web;

import io.github.atengk.job.admin.dto.CancelByBizKeyRequest;
import io.github.atengk.job.admin.dto.CancelByBizKeyResponse;
import io.github.atengk.job.admin.dto.CancelExecutionResponse;
import io.github.atengk.job.admin.dto.ExecutionChildrenResponse;
import io.github.atengk.job.admin.dto.ExecutionLogPageResponse;
import io.github.atengk.job.admin.dto.ExecutionShardsResponse;
import io.github.atengk.job.admin.dto.JobExecutionResponse;
import io.github.atengk.job.admin.dto.LogSearchHitResponse;
import io.github.atengk.job.admin.dto.RerunExecutionRequest;
import io.github.atengk.job.admin.dto.RerunExecutionResponse;
import io.github.atengk.job.admin.dto.ResumeShardingExecutionRequest;
import io.github.atengk.job.admin.dto.ResumeShardingExecutionResponse;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.AtengJobConsoleSecurityFilter;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.service.AdminControlPlaneService;
import io.github.atengk.job.admin.sse.ExecutionLogCursor;
import io.github.atengk.job.admin.sse.ExecutionLogStreamService;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TriggerSource;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 控制面 {@code JobExecution} 检索（支持精确到秒时间窗）、详情、取消、人工重跑、
 * 结构化日志游标分页与原生鉴权 SSE 实时日志流控制器。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@RestController
@RequestMapping("${ateng.job.console.base-path:/ateng-job}/api/v1")
public final class AdminExecutionController implements AdminApiControllerMarker {

    private static final MediaType TEXT_EVENT_STREAM_UTF8 = new MediaType("text", "event-stream", StandardCharsets.UTF_8);

    private final AdminControlPlaneService service;
    private final AdminContextResolver contextResolver;
    private final ExecutionLogStreamService logStreamService;

    public AdminExecutionController(AdminControlPlaneService service,
                                    AdminContextResolver contextResolver,
                                    ExecutionLogStreamService logStreamService) {
        this.service = Objects.requireNonNull(service, "service 不能为空");
        this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver 不能为空");
        this.logStreamService = Objects.requireNonNull(logStreamService, "logStreamService 不能为空");
    }

    @GetMapping("/executions")
    public PageResult<JobExecutionResponse> listExecutions(
            HttpServletRequest request,
            @RequestParam(name = "definitionKey", required = false) String definitionKey,
            @RequestParam(name = "workerGroup", required = false) String workerGroup,
            @RequestParam(name = "status", required = false) JobExecutionStatus status,
            @RequestParam(name = "triggerSource", required = false) TriggerSource triggerSource,
            @RequestParam(name = "bizKey", required = false) String bizKey,
            @RequestParam(name = "traceParent", required = false) String traceParent,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestParam(name = "executionKind", required = false) ExecutionKind executionKind,
            @RequestParam(name = "topLevelOnly", defaultValue = "false") boolean topLevelOnly,
            @RequestParam(name = "leaseOwner", required = false) String leaseOwner,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        Long fromMs = AdminSystemController.parseTimestamp(from, "from");
        Long toMs = AdminSystemController.parseTimestamp(to, "to");
        return service.listExecutions(
                ctx, definitionKey, workerGroup, status, triggerSource, bizKey, traceParent,
                fromMs, toMs, executionKind, topLevelOnly, leaseOwner, page, size);
    }

    @GetMapping("/executions/{id}")
    public JobExecutionResponse getExecution(HttpServletRequest request, @PathVariable("id") String id) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.getExecution(ctx, id);
    }

    @GetMapping("/executions/{id}/children")
    public ExecutionChildrenResponse listExecutionChildren(HttpServletRequest request, @PathVariable("id") String id) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.listExecutionChildren(ctx, id);
    }

    @GetMapping("/executions/{id}/shards")
    public ExecutionShardsResponse listExecutionShards(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(name = "status", required = false) JobExecutionStatus status,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.listExecutionShards(ctx, id, status, page, size);
    }

    @PostMapping("/executions/{id}/resume-failed-shards")
    public ResponseEntity<ResumeShardingExecutionResponse> resumeFailedShards(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody(required = false) ResumeShardingExecutionRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.EXECUTION_TRIGGER);
        return ResponseEntity.status(HttpStatus.CREATED).body(service.resumeFailedShards(ctx, id, body));
    }

    @PostMapping("/executions/cancel-by-biz-key")
    public CancelByBizKeyResponse cancelExecutionByBizKey(
            HttpServletRequest request,
            @RequestBody CancelByBizKeyRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.EXECUTION_CANCEL);
        return service.cancelByBizKey(ctx, body);
    }

    @PostMapping("/executions/{id}/cancel")
    public CancelExecutionResponse cancelExecution(HttpServletRequest request, @PathVariable("id") String id) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.EXECUTION_CANCEL);
        return service.cancelExecution(ctx, id);
    }

    @PostMapping("/executions/{id}/rerun")
    public ResponseEntity<RerunExecutionResponse> rerunExecution(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody(required = false) RerunExecutionRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.EXECUTION_TRIGGER);
        return ResponseEntity.status(HttpStatus.CREATED).body(service.rerunExecution(ctx, id, body));
    }

    @GetMapping("/executions/{id}/logs")
    public ExecutionLogPageResponse listExecutionLogs(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(name = "attempt", required = false) Integer attempt,
            @RequestParam(name = "afterSeq", defaultValue = "0") long afterSeq,
            @RequestParam(name = "limit", defaultValue = "200") int limit) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.LOG_READ);
        return service.listExecutionLogs(ctx, id, attempt, afterSeq, limit);
    }

    @GetMapping("/executions/{id}/logs/stream")
    public ResponseEntity<SseEmitter> streamExecutionLogs(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
        // 不在 @GetMapping 上限定 produces，避免携 Accept: text/event-stream 时异常响应触发 406 协商冲突
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.LOG_READ);
        JobExecution execution = service.requireExecutionAccessible(ctx, id);
        ExecutionLogCursor cursor = ExecutionLogCursor.parse(lastEventId);
        SseEmitter emitter = logStreamService.openStream(execution, cursor);
        return ResponseEntity.ok()
                .contentType(TEXT_EVENT_STREAM_UTF8)
                .header("Cache-Control", AtengJobConsoleSecurityFilter.SSE_CACHE_CONTROL_VALUE)
                .header("X-Accel-Buffering", "no")
                .body(emitter);
    }

    @GetMapping("/logs/search")
    public PageResult<LogSearchHitResponse> searchLogs(
            HttpServletRequest request,
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "definitionKey", required = false) String definitionKey,
            @RequestParam(name = "workerGroup", required = false) String workerGroup,
            @RequestParam(name = "level", required = false) LogLevel level,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "50") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.LOG_READ);
        Long fromMs = AdminSystemController.parseTimestamp(from, "from");
        Long toMs = AdminSystemController.parseTimestamp(to, "to");
        return service.searchLogs(ctx, keyword, definitionKey, workerGroup, level, fromMs, toMs, page, size);
    }
}
