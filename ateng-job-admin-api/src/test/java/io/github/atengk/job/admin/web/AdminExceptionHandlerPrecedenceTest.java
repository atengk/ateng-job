package io.github.atengk.job.admin.web;

import io.github.atengk.job.admin.exception.AdminBadRequestException;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link AdminExceptionHandler} 与宿主全局 {@code @RestControllerAdvice} 共存优先级回归单测（Issue #157）：
 * 验证控制面切面在宿主存在无范围默认优先级或常规 {@code @Order(0)} 全局异常处理时仍优先输出 RFC 9457 ProblemDetail，
 * 且绝不拦截宿主业务控制器异常，同时为显式 {@code Ordered.HIGHEST_PRECEDENCE} 高级宿主保留覆写能力。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class AdminExceptionHandlerPrecedenceTest {

    @Test
    void protectsAdminProblemDetailsAgainstUnscopedHostGlobalAdviceWithoutAffectingHostControllers() throws Exception {
        // 刻意将无范围默认优先级与 @Order(0) 宿主全局切面排在 AdminExceptionHandler 之前注册
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new FakeAdminController(), new FakeHostBizController())
                .setControllerAdvice(
                        new DefaultOrderHostGlobalAdvice(),
                        new ZeroOrderHostGlobalAdvice(),
                        new AdminExceptionHandler()
                )
                .build();

        // 1. AtengJob 控制面异常必须由 AdminExceptionHandler 稳定输出 RFC 9457 application/problem+json
        mockMvc.perform(get("/ateng-job/api/v1/test-bad-request"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_TIME_RANGE"))
                .andExpect(jsonPath("$.status").value(400));

        mockMvc.perform(get("/ateng-job/api/v1/test-unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        // 2. 宿主业务控制器异常不受 AdminExceptionHandler 影响，仍由宿主全局切面处理
        mockMvc.perform(get("/api/biz/fail"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.hostAdvice").value("zero-order"));
    }

    @Test
    void allowsExplicitHighestPrecedenceHostAdviceToOverrideWhenIntentional() throws Exception {
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new FakeAdminController())
                .setControllerAdvice(new AdminExceptionHandler(), new HighestPrecedenceHostAdvice())
                .build();

        mockMvc.perform(get("/ateng-job/api/v1/test-bad-request"))
                .andExpect(status().is(418))
                .andExpect(jsonPath("$.hostAdvice").value("highest"));
    }

    @RestController
    static class FakeAdminController implements AdminApiControllerMarker {

        @GetMapping("/ateng-job/api/v1/test-bad-request")
        String badRequest() {
            throw new AdminBadRequestException("INVALID_TIME_RANGE", "时间窗非法");
        }

        @GetMapping("/ateng-job/api/v1/test-unexpected")
        String unexpected() {
            throw new IllegalStateException("模拟控制面未预期异常");
        }
    }

    @RestController
    static class FakeHostBizController {

        @GetMapping("/api/biz/fail")
        String bizFail() {
            throw new IllegalStateException("模拟业务接口异常");
        }
    }

    @RestControllerAdvice
    static class DefaultOrderHostGlobalAdvice {

        @ExceptionHandler(Exception.class)
        ResponseEntity<Map<String, Object>> handleAny(Exception ex) {
            return ResponseEntity.status(500).body(Map.of("hostAdvice", "default", "msg", ex.getMessage()));
        }
    }

    @RestControllerAdvice
    @Order(0)
    static class ZeroOrderHostGlobalAdvice {

        @ExceptionHandler(Exception.class)
        ResponseEntity<Map<String, Object>> handleAny(Exception ex) {
            return ResponseEntity.status(500).body(Map.of("hostAdvice", "zero-order", "msg", ex.getMessage()));
        }
    }

    @RestControllerAdvice
    @Order(Ordered.HIGHEST_PRECEDENCE)
    static class HighestPrecedenceHostAdvice {

        @ExceptionHandler(Exception.class)
        ResponseEntity<Map<String, Object>> handleAny(Exception ex) {
            return ResponseEntity.status(418).body(Map.of("hostAdvice", "highest", "msg", ex.getMessage()));
        }
    }
}
