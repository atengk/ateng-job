package io.github.atengk.job.admin.web;

import io.github.atengk.job.admin.dto.CalendarExportResponse;
import io.github.atengk.job.admin.dto.CreateCalendarRequest;
import io.github.atengk.job.admin.dto.ExclusionCalendarResponse;
import io.github.atengk.job.admin.dto.ImportCalendarsRequest;
import io.github.atengk.job.admin.dto.ImportCalendarsResponse;
import io.github.atengk.job.admin.dto.UpdateCalendarRequest;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.service.AdminControlPlaneService;
import io.github.atengk.job.core.model.PageResult;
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
 * 控制面 {@code ExclusionCalendar}（业务排除日历）CRUD 与年度节假日批量 JSON 导入导出控制器。
 *
 * <p>严格复用既有 6 项零表权限原子：查询与导出需 {@code ateng-job:read}，
 * 租户日历写操作需 {@code ateng-job:definition:write}，
 * 操作平台级 {@code global} 公共日历额外强制校验 {@code ateng-job:tenant:admin}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@RestController
@RequestMapping("${ateng.job.console.base-path:/ateng-job}/api/v1")
public final class AdminCalendarController implements AdminApiControllerMarker {

    private final AdminControlPlaneService service;
    private final AdminContextResolver contextResolver;

    public AdminCalendarController(AdminControlPlaneService service, AdminContextResolver contextResolver) {
        this.service = Objects.requireNonNull(service, "service 不能为空");
        this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver 不能为空");
    }

    @GetMapping("/calendars")
    public PageResult<ExclusionCalendarResponse> listCalendars(
            HttpServletRequest request,
            @RequestParam(name = "includeGlobal", defaultValue = "true") boolean includeGlobal,
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.listCalendars(ctx, includeGlobal, keyword, page, size);
    }

    @GetMapping("/calendars/export")
    public CalendarExportResponse exportCalendars(
            HttpServletRequest request,
            @RequestParam(name = "includeGlobal", defaultValue = "false") boolean includeGlobal,
            @RequestParam(name = "keys", required = false) String keys) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.exportCalendars(ctx, includeGlobal, keys);
    }

    @PostMapping("/calendars/import")
    public ImportCalendarsResponse importCalendars(HttpServletRequest request,
                                                   @RequestBody ImportCalendarsRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return service.importCalendars(ctx, body);
    }

    @PostMapping("/calendars")
    public ResponseEntity<ExclusionCalendarResponse> createCalendar(HttpServletRequest request,
                                                                    @RequestBody CreateCalendarRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return ResponseEntity.status(HttpStatus.CREATED).body(service.createCalendar(ctx, body));
    }

    @GetMapping("/calendars/{key}")
    public ExclusionCalendarResponse getCalendar(
            HttpServletRequest request,
            @PathVariable("key") String key,
            @RequestParam(name = "scope", defaultValue = "resolved") String scope) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return service.getCalendar(ctx, key, scope);
    }

    @PutMapping("/calendars/{key}")
    public ExclusionCalendarResponse updateCalendar(HttpServletRequest request,
                                                    @PathVariable("key") String key,
                                                    @RequestBody UpdateCalendarRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return service.updateCalendar(ctx, key, body);
    }

    @DeleteMapping("/calendars/{key}")
    public ResponseEntity<Void> deleteCalendar(
            HttpServletRequest request,
            @PathVariable("key") String key,
            @RequestParam(name = "scope", defaultValue = "tenant") String scope) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        service.deleteCalendar(ctx, key, scope);
        return ResponseEntity.noContent().build();
    }
}
