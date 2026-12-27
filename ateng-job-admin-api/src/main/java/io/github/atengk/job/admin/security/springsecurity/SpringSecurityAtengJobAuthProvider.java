package io.github.atengk.job.admin.security.springsecurity;

import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 可选零代码 Spring Security {@link GrantedAuthority} 软桥接实现。
 *
 * <p>物理隔离在独立子包内，仅当类路径存在 {@code spring-security-core} 且宿主显式开启
 * {@code ateng.job.console.auth.spring-security.enabled=true} 时才会加载。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class SpringSecurityAtengJobAuthProvider implements AtengJobAuthProvider {

    private final SpringSecurityBridgeProperties properties;

    public SpringSecurityAtengJobAuthProvider(SpringSecurityBridgeProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties 不能为空");
    }

    @Override
    public Optional<JobPrincipal> resolve(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return Optional.empty();
        }
        if (!properties.allowAnonymous() && authentication instanceof AnonymousAuthenticationToken) {
            return Optional.empty();
        }
        String name = authentication.getName();
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }

        Set<JobPermission> permissions = EnumSet.noneOf(JobPermission.class);
        Set<String> allowedGroups = new LinkedHashSet<>();
        Collection<? extends GrantedAuthority> authorities = authentication.getAuthorities();
        if (authorities != null) {
            for (GrantedAuthority authority : authorities) {
                if (authority == null || authority.getAuthority() == null) {
                    continue;
                }
                String raw = authority.getAuthority().trim();
                if (raw.isEmpty()) {
                    continue;
                }
                mapAuthority(raw, permissions, allowedGroups);
            }
        }
        return Optional.of(new JobPrincipal(name, name, permissions, allowedGroups));
    }

    private void mapAuthority(String raw, Set<JobPermission> permissions, Set<String> allowedGroups) {
        // 1. 提取自定义角色/权限映射表
        List<String> mapped = properties.authorityMappings().get(raw);
        if (mapped != null) {
            for (String target : mapped) {
                if (target == null) {
                    continue;
                }
                String trimmed = target.trim();
                if ("*".equals(trimmed)) {
                    permissions.addAll(JobPermission.all());
                } else {
                    JobPermission.fromCode(trimmed).ifPresent(permissions::add);
                }
            }
        }

        // 2. 支持直配或去前缀匹配 6 项固定权限码
        String prefix = properties.authorityPrefix();
        if (!prefix.isEmpty() && raw.startsWith(prefix)) {
            JobPermission.fromCode(raw.substring(prefix.length())).ifPresent(permissions::add);
        } else {
            JobPermission.fromCode(raw).ifPresent(permissions::add);
        }

        // 3. 按前缀提取可选工作组数据域白名单
        String groupPrefix = properties.workerGroupAuthorityPrefix();
        if (!groupPrefix.isEmpty() && raw.startsWith(groupPrefix)) {
            String group = raw.substring(groupPrefix.length()).trim();
            if (!group.isEmpty()) {
                allowedGroups.add(group);
            }
        }
    }

    @Override
    public String mode() {
        return "spring-security";
    }
}
