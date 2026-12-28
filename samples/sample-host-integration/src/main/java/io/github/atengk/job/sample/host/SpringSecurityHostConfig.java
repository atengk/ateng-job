package io.github.atengk.job.sample.host;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Spring Security 宿主集成示例配置（配合 {@code ateng.job.console.auth.spring-security.enabled=true}
 * 实现零自定义 {@code AtengJobAuthProvider} 的权限与工作组数据域软桥接）。
 *
 * <p><strong>关键注意点</strong>：显式禁用 Spring Security 默认的 {@code X-Frame-Options: DENY}，
 * 将嵌套权限统一交由 {@code AtengJobConsoleSecurityFilter} 输出的
 * {@code Content-Security-Policy: frame-ancestors} 精确白名单管控。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
@Configuration
@ConditionalOnProperty(name = "sample.host.auth-mode", havingValue = "spring-security", matchIfMissing = true)
public class SpringSecurityHostConfig {

    @Bean
    SecurityFilterChain hostSpringSecurityFilterChain(HttpSecurity http,
                                                      SampleHostDirectory directory) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // 关键：禁用默认 X-Frame-Options，交由 CSP frame-ancestors 白名单授权宿主 iframe 嵌入
                .headers(headers -> headers.frameOptions(frame -> frame.disable()))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/host/**",
                                "/host/api/auth/**",
                                "/ateng-job",
                                "/ateng-job/",
                                "/ateng-job/index.html",
                                "/ateng-job/embed-sdk.js",
                                "/ateng-job/favicon.svg",
                                "/ateng-job/assets/**"
                        ).permitAll()
                        .requestMatchers("/ateng-job/api/v1/**").authenticated()
                        .anyRequest().permitAll()
                )
                .exceptionHandling(ex -> ex.authenticationEntryPoint((req, resp, authEx) -> {
                    resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    resp.setContentType("application/problem+json;charset=UTF-8");
                    resp.getWriter().write(
                            "{\"type\":\"about:blank\",\"title\":\"Unauthorized\",\"status\":401,"
                                    + "\"code\":\"UNAUTHORIZED\",\"detail\":\"宿主 Bearer 令牌缺失或已失效\"}");
                }))
                .addFilterBefore(new BearerDirectoryAuthFilter(directory), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    static final class BearerDirectoryAuthFilter extends OncePerRequestFilter {

        private final SampleHostDirectory directory;

        BearerDirectoryAuthFilter(SampleHostDirectory directory) {
            this.directory = directory;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request,
                                        HttpServletResponse response,
                                        FilterChain filterChain) throws ServletException, IOException {
            String header = request.getHeader("Authorization");
            if (header != null && header.startsWith("Bearer ")) {
                String token = header.substring("Bearer ".length()).trim();
                directory.resolveValidToken(token).ifPresent(user -> {
                    List<SimpleGrantedAuthority> authorities = user.authorities().stream()
                            .map(SimpleGrantedAuthority::new)
                            .toList();
                    UsernamePasswordAuthenticationToken authentication =
                            new UsernamePasswordAuthenticationToken(user.userId(), "n/a", authorities);
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                });
            }
            filterChain.doFilter(request, response);
        }
    }
}
