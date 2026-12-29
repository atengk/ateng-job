package io.github.atengk.job.admin.web;

import io.github.atengk.job.admin.dto.BatchToggleDefinitionsRequest;
import io.github.atengk.job.admin.dto.BatchToggleDefinitionsResponse;
import io.github.atengk.job.admin.dto.CreateDefinitionRequest;
import io.github.atengk.job.admin.dto.CronPreviewRequest;
import io.github.atengk.job.admin.dto.CronPreviewResponse;
import io.github.atengk.job.admin.dto.DefinitionRevisionDetailResponse;
import io.github.atengk.job.admin.dto.DefinitionRevisionSummaryResponse;
import io.github.atengk.job.admin.dto.DefinitionSchemaResponse;
import io.github.atengk.job.admin.dto.JobDefinitionResponse;
import io.github.atengk.job.admin.dto.JobExecutionResponse;
import io.github.atengk.job.admin.dto.RollbackDefinitionRequest;
import io.github.atengk.job.admin.dto.RollbackDefinitionResponse;
import io.github.atengk.job.admin.dto.TriggerDefinitionRequest;
import io.github.atengk.job.admin.dto.UpdateDefinitionRequest;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.service.AdminControlPlaneService;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TriggerType;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * 控制面 {@code JobDefinition} 管理（CRUD / 启停 / 手动触发 / Schema）与 6 位 Cron 预演控制器。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@RestController
@RequestMapping("${ateng.job.console.base-path:/ateng-job}/api/v1")
public final class AdminDefinitionController implements AdminApiControllerMarker {

    private final AdminControlPlaneService service;
    private final AdminContextResolver contextResolver;

    public AdminDefinitionController(AdminControlPlaneService service, AdminContextResolver contextResolver) {
        this.service = Objects.requireNonNull(service, "service 不能为空");
        this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver 不能为空");
    }

    @GetMapping("/definitions")
    public PageResult<JobDefinitionResponse> listDefinitions(
            HttpServletRequest request,
            @RequestParam(name = "workerGroup", required = false) String workerGroup,
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "triggerType", required = false) TriggerType triggerType,
            @RequestParam(name = "enabled", required = false) Boolean enabled,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.listDefinitions(ctx, workerGroup, keyword, triggerType, enabled, page, size);
    }

    @GetMapping("/definitions/{key}")
    public JobDefinitionResponse getDefinition(HttpServletRequest request, @PathVariable("key") String key) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.getDefinition(ctx, key);
    }

    @PostMapping("/definitions")
    public ResponseEntity<JobDefinitionResponse> createDefinition(HttpServletRequest request,
                                                                  @RequestBody CreateDefinitionRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return ResponseEntity.status(HttpStatus.CREATED).body(service.createDefinition(ctx, body));
    }

    @PutMapping("/definitions/{key}")
    public JobDefinitionResponse updateDefinition(HttpServletRequest request,
                                                  @PathVariable("key") String key,
                                                  @RequestBody UpdateDefinitionRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return service.updateDefinition(ctx, key, body);
    }

    @DeleteMapping("/definitions/{key}")
    public ResponseEntity<Void> deleteDefinition(HttpServletRequest request, @PathVariable("key") String key) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        service.deleteDefinition(ctx, key);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/definitions/batch-enable")
    public BatchToggleDefinitionsResponse batchEnableDefinitions(
            HttpServletRequest request,
            @RequestBody BatchToggleDefinitionsRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return service.batchToggleDefinitions(ctx, body, true);
    }

    @PostMapping("/definitions/batch-disable")
    public BatchToggleDefinitionsResponse batchDisableDefinitions(
            HttpServletRequest request,
            @RequestBody BatchToggleDefinitionsRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return service.batchToggleDefinitions(ctx, body, false);
    }

    @PostMapping("/definitions/{key}/enable")
    public JobDefinitionResponse enableDefinition(HttpServletRequest request, @PathVariable("key") String key) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return service.toggleDefinition(ctx, key, true);
    }

    @PostMapping("/definitions/{key}/disable")
    public JobDefinitionResponse disableDefinition(HttpServletRequest request, @PathVariable("key") String key) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return service.toggleDefinition(ctx, key, false);
    }

    @PostMapping("/definitions/{key}/trigger")
    public ResponseEntity<JobExecutionResponse> triggerDefinition(
            HttpServletRequest request,
            @PathVariable("key") String key,
            @RequestBody(required = false) TriggerDefinitionRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.EXECUTION_TRIGGER);
        return ResponseEntity.status(HttpStatus.CREATED).body(service.triggerDefinition(ctx, key, body));
    }

    @GetMapping("/definitions/{key}/schema")
    public DefinitionSchemaResponse getSchema(HttpServletRequest request, @PathVariable("key") String key) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.getDefinitionSchema(ctx, key);
    }

    @GetMapping("/definitions/{key}/revisions")
    public PageResult<DefinitionRevisionSummaryResponse> listDefinitionRevisions(
            HttpServletRequest request,
            @PathVariable("key") String key,
            @RequestParam(name = "action", required = false) DefinitionRevisionAction action,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.listDefinitionRevisions(ctx, key, action, page, size);
    }

    @GetMapping("/definitions/{key}/revisions/{revisionNo}")
    public DefinitionRevisionDetailResponse getDefinitionRevision(
            HttpServletRequest request,
            @PathVariable("key") String key,
            @PathVariable("revisionNo") long revisionNo) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.getDefinitionRevision(ctx, key, revisionNo);
    }

    @PostMapping("/definitions/{key}/revisions/{revisionNo}/rollback")
    public RollbackDefinitionResponse rollbackDefinition(
            HttpServletRequest request,
            @PathVariable("key") String key,
            @PathVariable("revisionNo") long revisionNo,
            @RequestBody(required = false) RollbackDefinitionRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return service.rollbackDefinition(ctx, key, revisionNo, body);
    }

    @PostMapping("/cron/preview")
    public CronPreviewResponse previewCron(HttpServletRequest request, @RequestBody CronPreviewRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.previewCron(ctx, body);
    }
}
