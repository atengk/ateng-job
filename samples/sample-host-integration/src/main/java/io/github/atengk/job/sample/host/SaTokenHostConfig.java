package io.github.atengk.job.sample.host;

import cn.dev33.satoken.stp.StpInterface;
import cn.dev33.satoken.stp.StpUtil;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;

import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Sa-Token 宿主集成示例配置：演示如何通过实现 {@link AtengJobAuthProvider}
 * 将 Sa-Token 的 {@code StpUtil} 会话与 {@link StpInterface} 权限清单映射至
 * {@code ateng-job} 6 项固定语义权限原子与 {@code allowedWorkerGroups} 数据域。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@Configuration
@ConditionalOnProperty(name = "sample.host.auth-mode", havingValue = "sa-token")
public class SaTokenHostConfig {

    @Bean
    SecurityFilterChain saTokenModePermissiveSecurityChain(HttpSecurity http) throws Exception {
        // 本模块同时演示两套方案，Sa-Token 模式下放行 Spring Security 并禁用默认 X-Frame-Options，
        // 所有鉴权与权限裁决均交由 SaTokenAtengJobAuthProvider + CSP frame-ancestors 负责。
        http.csrf(AbstractHttpConfigurer::disable)
                .headers(headers -> headers.frameOptions(frame -> frame.disable()))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }

    @Bean
    StpInterface sampleStpInterface(SampleHostDirectory directory) {
        return new StpInterface() {
            @Override
            public List<String> getPermissionList(Object loginId, String loginType) {
                String userId = String.valueOf(loginId);
                return directory.findUser(userId).map(user -> {
                    Set<String> perms = new LinkedHashSet<>();
                    for (String authority : user.authorities()) {
                        switch (authority) {
                            case "ROLE_JOB_ADMIN" -> JobPermission.all().forEach(p -> perms.add(p.code()));
                            case "ROLE_JOB_OPS" -> {
                                perms.add(JobPermission.READ.code());
                                perms.add(JobPermission.EXECUTION_TRIGGER.code());
                                perms.add(JobPermission.EXECUTION_CANCEL.code());
                            }
                            case "ROLE_JOB_VIEWER" -> perms.add(JobPermission.READ.code());
                            default -> perms.add(authority);
                        }
                    }
                    return List.copyOf(perms);
                }).orElseGet(List::of);
            }

            @Override
            public List<String> getRoleList(Object loginId, String loginType) {
                return directory.findUser(String.valueOf(loginId))
                        .map(SampleHostDirectory.HostUser::authorities)
                        .orElseGet(List::of);
            }
        };
    }

    @Bean
    AtengJobAuthProvider saTokenAtengJobAuthProvider(SampleHostDirectory directory) {
        return new SaTokenAtengJobAuthProvider(directory);
    }

    /**
     * Sa-Token 权限委派适配器：优先读取 {@code Authorization: Bearer <token>}，
     * 其次兼容同源 {@code satoken} Cookie（供 {@code ?embed=1&auth=cookie} 模式无感复用）。
     */
    static final class SaTokenAtengJobAuthProvider implements AtengJobAuthProvider {

        private static final String GROUP_PREFIX = "ateng-job:group:";
        private final SampleHostDirectory directory;

        SaTokenAtengJobAuthProvider(SampleHostDirectory directory) {
            this.directory = directory;
        }

        @Override
        public Optional<JobPrincipal> resolve(HttpServletRequest request) {
            String token = extractToken(request);
            if (token == null || token.isBlank()) {
                return Optional.empty();
            }
            Object loginId = StpUtil.getLoginIdByToken(token);
            if (loginId == null) {
                return Optional.empty();
            }
            String userId = String.valueOf(loginId);
            List<String> permissionCodes = StpUtil.getPermissionList(userId);
            Set<JobPermission> permissions = EnumSet.noneOf(JobPermission.class);
            Set<String> allowedGroups = new LinkedHashSet<>();
            for (String code : permissionCodes) {
                if (code == null || code.isBlank()) {
                    continue;
                }
                String trimmed = code.trim();
                JobPermission.fromCode(trimmed).ifPresent(permissions::add);
                if (trimmed.startsWith(GROUP_PREFIX)) {
                    String group = trimmed.substring(GROUP_PREFIX.length()).trim();
                    if (!group.isEmpty()) {
                        allowedGroups.add(group);
                    }
                }
            }
            String displayName = directory.findUser(userId)
                    .map(SampleHostDirectory.HostUser::displayName)
                    .orElse(userId);
            return Optional.of(new JobPrincipal(userId, displayName, permissions, allowedGroups));
        }

        @Override
        public String mode() {
            return "sa-token";
        }

        private static String extractToken(HttpServletRequest request) {
            String header = request.getHeader("Authorization");
            if (header != null && header.startsWith("Bearer ")) {
                String value = header.substring("Bearer ".length()).trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
            Cookie[] cookies = request.getCookies();
            if (cookies != null) {
                for (Cookie cookie : cookies) {
                    if ("satoken".equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                        return cookie.getValue().trim();
                    }
                }
            }
            return null;
        }
    }
}
