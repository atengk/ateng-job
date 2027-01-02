package io.github.atengk.job.admin.web;

import io.github.atengk.job.admin.dto.BootstrapResponse;
import io.github.atengk.job.admin.dto.CleanupOfflineNodesResponse;
import io.github.atengk.job.admin.dto.HandlerSummaryResponse;
import io.github.atengk.job.admin.dto.OverviewMetricsResponse;
import io.github.atengk.job.admin.dto.WorkerNodeDetailResponse;
import io.github.atengk.job.admin.dto.WorkerNodeResponse;
import io.github.atengk.job.admin.exception.AdminBadRequestException;
import io.github.atengk.job.admin.exception.AdminNotFoundException;
import io.github.atengk.job.admin.openapi.AdminOpenApiDocumentBuilder;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.service.AdminControlPlaneService;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;

/**
 * 控制面系统引导、大盘监控、处理器清单、集群节点与 OpenAPI 3.1 端点控制器。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@RestController
@RequestMapping("${ateng.job.console.base-path:/ateng-job}/api/v1")
public final class AdminSystemController implements AdminApiControllerMarker {

    private final AdminControlPlaneService service;
    private final AdminContextResolver contextResolver;
    private final AdminOpenApiDocumentBuilder openApiBuilder;
    private final boolean openapiEnabled;

    public AdminSystemController(AdminControlPlaneService service,
                                 AdminContextResolver contextResolver,
                                 AdminOpenApiDocumentBuilder openApiBuilder,
                                 boolean openapiEnabled) {
        this.service = Objects.requireNonNull(service, "service 不能为空");
        this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver 不能为空");
        this.openApiBuilder = Objects.requireNonNull(openApiBuilder, "openApiBuilder 不能为空");
        this.openapiEnabled = openapiEnabled;
    }

    @GetMapping("/bootstrap")
    public BootstrapResponse bootstrap(HttpServletRequest request,
                                       @RequestParam(name = "embed", defaultValue = "false") boolean embed) {
        return service.bootstrap(request, embed);
    }

    @GetMapping("/overview/metrics")
    public OverviewMetricsResponse overviewMetrics(HttpServletRequest request,
                                                   @RequestParam(name = "from", required = false) String from,
                                                   @RequestParam(name = "to", required = false) String to,
                                                   @RequestParam(name = "buckets", required = false) Integer buckets,
                                                   @RequestParam(name = "workerGroup", required = false) String workerGroup) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.overviewMetrics(ctx, parseTimestamp(from, "from"), parseTimestamp(to, "to"), buckets, workerGroup);
    }

    @GetMapping("/handlers")
    public List<HandlerSummaryResponse> handlers(HttpServletRequest request) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.listHandlers(ctx);
    }

    @GetMapping("/nodes")
    public PageResult<WorkerNodeResponse> nodes(HttpServletRequest request,
                                                @RequestParam(name = "workerGroup", required = false) String workerGroup,
                                                @RequestParam(name = "status", required = false) WorkerNodeStatus status,
                                                @RequestParam(name = "page", defaultValue = "1") int page,
                                                @RequestParam(name = "size", defaultValue = "20") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.listNodes(ctx, workerGroup, status, page, size);
    }

    @GetMapping("/nodes/{nodeId}")
    public WorkerNodeDetailResponse nodeDetail(HttpServletRequest request,
                                               @PathVariable("nodeId") String nodeId) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.getNodeDetail(ctx, nodeId);
    }

    @DeleteMapping("/nodes/offline")
    public CleanupOfflineNodesResponse cleanupOfflineNodes(
            HttpServletRequest request,
            @RequestParam(name = "workerGroup", required = false) String workerGroup) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return service.cleanupOfflineNodes(ctx, workerGroup);
    }

    @DeleteMapping("/nodes/{nodeId}")
    public ResponseEntity<Void> deleteOfflineNode(HttpServletRequest request,
                                                  @PathVariable("nodeId") String nodeId) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        service.deleteOfflineNode(ctx, nodeId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping(value = "/openapi.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> openApi(HttpServletRequest request) {
        if (!openapiEnabled) {
            throw new AdminNotFoundException("OpenAPI 端点未启用");
        }
        contextResolver.requirePermission(request, JobPermission.READ);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(openApiBuilder.buildJson());
    }

    static Long parseTimestamp(String raw, String paramName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException ignored) {
            // 兼容 ISO-8601 时间字符串（精确到秒或毫秒）
        }
        try {
            return OffsetDateTime.parse(trimmed).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // 尝试无偏移量解析
        }
        try {
            return Instant.parse(trimmed).toEpochMilli();
        } catch (DateTimeParseException ex) {
            throw new AdminBadRequestException("INVALID_TIME_RANGE",
                    paramName + " 必须是 UTC 纪元毫秒数或标准 ISO-8601 时间字符串: " + trimmed);
        }
    }
}
