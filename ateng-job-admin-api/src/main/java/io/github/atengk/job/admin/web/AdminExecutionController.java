package io.github.atengk.job.admin.web;

import io.github.atengk.job.admin.dto.CancelExecutionResponse;
import io.github.atengk.job.admin.dto.JobExecutionResponse;
import io.github.atengk.job.admin.dto.RerunExecutionRequest;
import io.github.atengk.job.admin.dto.RerunExecutionResponse;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.service.AdminControlPlaneService;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TriggerSource;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * 控制面 {@code JobExecution} 检索（支持精确到秒时间窗）、详情、取消与人工重跑控制器。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@RestController
@RequestMapping("${ateng.job.console.base-path:/ateng-job}/api/v1")
public final class AdminExecutionController implements AdminApiControllerMarker {

    private final AdminControlPlaneService service;
    private final AdminContextResolver contextResolver;

    public AdminExecutionController(AdminControlPlaneService service, AdminContextResolver contextResolver) {
        this.service = Objects.requireNonNull(service, "service 不能为空");
        this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver 不能为空");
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
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        Long fromMs = AdminSystemController.parseTimestamp(from, "from");
        Long toMs = AdminSystemController.parseTimestamp(to, "to");
        return service.listExecutions(
                ctx, definitionKey, workerGroup, status, triggerSource, bizKey, traceParent, fromMs, toMs, page, size);
    }

    @GetMapping("/executions/{id}")
    public JobExecutionResponse getExecution(HttpServletRequest request, @PathVariable("id") String id) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.getExecution(ctx, id);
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
}
