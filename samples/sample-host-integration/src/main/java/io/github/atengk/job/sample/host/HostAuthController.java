package io.github.atengk.job.sample.host;

import cn.dev33.satoken.stp.StpUtil;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 模拟宿主短期令牌签发与吊销接口（仅服务于示例宿主页切换角色与演示 {@code AUTH_REFRESH_REQUEST} 续期）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@RestController
@RequestMapping("/host/api/auth")
public class HostAuthController {

    public record IssueTokenRequest(String userId, Integer ttlSeconds, Boolean writeCookie) {
    }

    public record RevokeTokenRequest(String token) {
    }

    private final SampleHostDirectory directory;
    private final String authMode;

    public HostAuthController(SampleHostDirectory directory,
                              @Value("${sample.host.auth-mode:spring-security}") String authMode) {
        this.directory = directory;
        this.authMode = authMode;
    }

    @GetMapping("/users")
    public Map<String, Object> users() {
        List<Map<String, Object>> items = directory.listUsers().stream()
                .map(u -> Map.<String, Object>of(
                        "userId", u.userId(),
                        "displayName", u.displayName(),
                        "tenantId", u.tenantId(),
                        "authorities", u.authorities(),
                        "workerGroups", u.workerGroups()
                ))
                .toList();
        return Map.of("authMode", authMode, "users", items);
    }

    @PostMapping("/token")
    public ResponseEntity<Map<String, Object>> issueToken(@RequestBody IssueTokenRequest request,
                                                          HttpServletResponse response) {
        if (request == null || request.userId() == null || request.userId().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "userId 不能为空"));
        }
        int ttlSeconds = request.ttlSeconds() == null ? 120 : Math.max(5, Math.min(request.ttlSeconds(), 3600));
        if ("sa-token".equals(authMode)) {
            if (directory.findUser(request.userId()).isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("message", "未知示例用户: " + request.userId()));
            }
            String token = StpUtil.createLoginSession(request.userId());
            long expiresAt = Instant.now().plusSeconds(ttlSeconds).toEpochMilli();
            if (Boolean.TRUE.equals(request.writeCookie())) {
                Cookie cookie = new Cookie("satoken", token);
                cookie.setPath("/");
                cookie.setHttpOnly(true);
                cookie.setMaxAge(ttlSeconds);
                cookie.setAttribute("SameSite", "Lax");
                response.addCookie(cookie);
            }
            return ResponseEntity.ok(Map.of(
                    "accessToken", token,
                    "expiresAt", expiresAt,
                    "userId", request.userId(),
                    "authMode", authMode
            ));
        }
        SampleHostDirectory.IssuedToken issued = directory.issueToken(request.userId(), ttlSeconds);
        return ResponseEntity.ok(Map.of(
                "accessToken", issued.token(),
                "expiresAt", issued.expiresAtMillis(),
                "userId", issued.userId(),
                "authMode", authMode
        ));
    }

    @PostMapping("/revoke")
    public Map<String, Object> revoke(@RequestBody RevokeTokenRequest request) {
        String token = request == null ? null : request.token();
        if (token == null || token.isBlank()) {
            return Map.of("revoked", false);
        }
        if ("sa-token".equals(authMode)) {
            StpUtil.logoutByTokenValue(token.trim());
            return Map.of("revoked", true);
        }
        return Map.of("revoked", directory.revokeToken(token));
    }
}
