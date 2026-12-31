package io.github.atengk.job.admin.web;

import io.github.atengk.job.admin.exception.AdminApiException;
import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 控制面 RFC 9457 Problem Details（{@code application/problem+json}）统一异常处理器。
 *
 * <p>作用域严格限定在 {@link AdminApiControllerMarker} 实现类上，绝不干扰宿主业务异常响应格式；
 * 同时通过 {@link Ordered#HIGHEST_PRECEDENCE}{@code + 100} 高优先级避免被宿主默认优先级或常规
 * {@code @Order(0)} 无范围全局 {@code @RestControllerAdvice} 劫持，并为显式 {@code HIGHEST_PRECEDENCE}
 * 的高级宿主保留覆写逃生口。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
@RestControllerAdvice(assignableTypes = AdminApiControllerMarker.class)
public final class AdminExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(AdminExceptionHandler.class);
    private static final String PROBLEM_TYPE_PREFIX = "https://ateng-job.dev/problems/";
    private static final MediaType PROBLEM_JSON = MediaType.APPLICATION_PROBLEM_JSON;

    @ExceptionHandler(AdminApiException.class)
    public ResponseEntity<Map<String, Object>> handleAdminApiException(AdminApiException ex,
                                                                       HttpServletRequest request) {
        return buildProblem(ex.status(), ex.title(), ex.code(), ex.getMessage(), request, ex.extensions());
    }

    @ExceptionHandler(JobValidationException.class)
    public ResponseEntity<Map<String, Object>> handleJobValidation(JobValidationException ex,
                                                                   HttpServletRequest request) {
        return buildProblem(400, "Bad Request", ex.errorCode(), ex.getMessage(), request, Map.of());
    }

    @ExceptionHandler(JobResourceNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleResourceNotFound(JobResourceNotFoundException ex,
                                                                      HttpServletRequest request) {
        return buildProblem(404, "Not Found", "NOT_FOUND", ex.getMessage(), request, Map.of());
    }

    @ExceptionHandler(JobConflictException.class)
    public ResponseEntity<Map<String, Object>> handleJobConflict(JobConflictException ex,
                                                                 HttpServletRequest request) {
        return buildProblem(409, "Conflict", ex.errorCode(), ex.getMessage(), request, Map.of());
    }

    @ExceptionHandler(ExecutionAlreadyRunningException.class)
    public ResponseEntity<Map<String, Object>> handleAlreadyRunning(ExecutionAlreadyRunningException ex,
                                                                    HttpServletRequest request) {
        return buildProblem(409, "Conflict", "EXECUTION_ALREADY_RUNNING", ex.getMessage(), request, Map.of());
    }

    @ExceptionHandler(AtengJobException.class)
    public ResponseEntity<Map<String, Object>> handleDomainException(AtengJobException ex,
                                                                     HttpServletRequest request) {
        String msg = ex.getMessage() == null ? "领域操作失败" : ex.getMessage();
        if (msg.contains("未找到目标 JobDefinition")) {
            return buildProblem(404, "Not Found", "NOT_FOUND", msg, request, Map.of());
        }
        return buildProblem(409, "Conflict", "CONFLICT", msg, request, Map.of());
    }

    @ExceptionHandler({
            IllegalArgumentException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class
    })
    public ResponseEntity<Map<String, Object>> handleBadArgument(Exception ex, HttpServletRequest request) {
        return buildProblem(400, "Bad Request", "INVALID_ARGUMENT", ex.getMessage(), request, Map.of());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex,
                                                                      HttpServletRequest request) {
        return buildProblem(405, "Method Not Allowed", "METHOD_NOT_ALLOWED", ex.getMessage(), request, Map.of());
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException ex,
                                                                          HttpServletRequest request) {
        return buildProblem(415, "Unsupported Media Type", "UNSUPPORTED_MEDIA_TYPE", ex.getMessage(), request, Map.of());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNoResource(NoResourceFoundException ex,
                                                                HttpServletRequest request) {
        return buildProblem(404, "Not Found", "NOT_FOUND", ex.getMessage(), request, Map.of());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(HttpMessageNotReadableException ex,
                                                                    HttpServletRequest request) {
        return buildProblem(400, "Bad Request", "INVALID_JSON", "请求体 JSON 格式非法", request, Map.of());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex,
                                                                HttpServletRequest request) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .orElse("请求参数校验失败");
        return buildProblem(400, "Bad Request", "VALIDATION_FAILED", detail, request, Map.of());
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public ResponseEntity<Void> handleAsyncClientDisconnect(AsyncRequestNotUsableException ex,
                                                            HttpServletRequest request) {
        log.debug("控制面异步流客户端已断开: uri={}", request == null ? "" : request.getRequestURI());
        return null;
    }

    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public ResponseEntity<Map<String, Object>> handleAsyncTimeout(AsyncRequestTimeoutException ex,
                                                                  HttpServletRequest request,
                                                                  HttpServletResponse response) {
        if (response != null && response.isCommitted()) {
            log.debug("控制面异步流已提交响应后触发超时收口: uri={}", request == null ? "" : request.getRequestURI());
            return null;
        }
        return buildProblem(503, "Service Unavailable", "STREAM_TIMEOUT", "异步日志流响应超时", request, Map.of());
    }

    @ExceptionHandler(UnsupportedOperationException.class)
    public ResponseEntity<Map<String, Object>> handleUnsupportedOperation(UnsupportedOperationException ex,
                                                                          HttpServletRequest request) {
        return buildProblem(501, "Not Implemented", "NOT_IMPLEMENTED", ex.getMessage(), request, Map.of());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception ex, HttpServletRequest request) {
        log.error("控制面 REST 请求发生未预期异常: uri={}", request == null ? "" : request.getRequestURI(), ex);
        return buildProblem(
                HttpStatus.INTERNAL_SERVER_ERROR.value(),
                "Internal Server Error",
                "INTERNAL_ERROR",
                "服务器内部错误，请查看服务端日志",
                request,
                Map.of()
        );
    }

    private static ResponseEntity<Map<String, Object>> buildProblem(int status,
                                                                    String title,
                                                                    String code,
                                                                    String detail,
                                                                    HttpServletRequest request,
                                                                    Map<String, Object> extensions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", URI.create(PROBLEM_TYPE_PREFIX + code.toLowerCase(Locale.ROOT)).toString());
        body.put("title", title);
        body.put("status", status);
        body.put("detail", detail == null ? title : detail);
        if (request != null) {
            // 清除控制器可能设置的 produces 约束，确保 Problem Details 始终按 application/problem+json 写出
            request.removeAttribute(HandlerMapping.PRODUCIBLE_MEDIA_TYPES_ATTRIBUTE);
            body.put("instance", request.getRequestURI());
        }
        body.put("code", code);
        body.putAll(extensions);
        return ResponseEntity.status(status).contentType(PROBLEM_JSON).body(body);
    }
}
