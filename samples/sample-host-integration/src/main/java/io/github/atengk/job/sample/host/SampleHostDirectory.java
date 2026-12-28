package io.github.atengk.job.sample.host;

import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 纯内存宿主账号与短期令牌目录（严守 zero-table 红线，绝不自建用户或 RBAC 数据库表）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@Component
public class SampleHostDirectory {

    /**
     * 示例宿主用户档案。
     *
     * @param userId       用户唯一标识
     * @param displayName  显示名称
     * @param tenantId     默认所属租户域
     * @param authorities  宿主角色/权限集合（供 Spring Security 与 Sa-Token 统一映射）
     * @param workerGroups 允许访问的工作组集合（空集合表示不限制）
     */
    public record HostUser(
            String userId,
            String displayName,
            String tenantId,
            List<String> authorities,
            List<String> workerGroups
    ) {
    }

    /**
     * 短期内存态令牌记录。
     */
    public record IssuedToken(String token, String userId, long expiresAtMillis) {
    }

    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, HostUser> users = new LinkedHashMap<>();
    private final Map<String, IssuedToken> activeTokens = new ConcurrentHashMap<>();

    public SampleHostDirectory() {
        users.put("platform-admin", new HostUser(
                "platform-admin",
                "平台管理员",
                "tenant-alpha",
                List.of("ROLE_JOB_ADMIN"),
                List.of()
        ));
        users.put("orders-operator", new HostUser(
                "orders-operator",
                "订单运维员",
                "tenant-alpha",
                List.of("ROLE_JOB_OPS", "ateng-job:log:read", "ateng-job:group:orders"),
                List.of("orders")
        ));
        users.put("billing-viewer", new HostUser(
                "billing-viewer",
                "账单只读访客",
                "tenant-beta",
                List.of("ROLE_JOB_VIEWER", "ateng-job:group:billing"),
                List.of("billing")
        ));
    }

    public Collection<HostUser> listUsers() {
        return List.copyOf(users.values());
    }

    public Optional<HostUser> findUser(String userId) {
        return Optional.ofNullable(users.get(userId));
    }

    public IssuedToken issueToken(String userId, int ttlSeconds) {
        HostUser user = findUser(userId)
                .orElseThrow(() -> new IllegalArgumentException("未知示例用户: " + userId));
        int boundedTtl = Math.max(5, Math.min(ttlSeconds, 3600));
        byte[] raw = new byte[24];
        secureRandom.nextBytes(raw);
        String token = "host-" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        long expiresAt = Instant.now().plusSeconds(boundedTtl).toEpochMilli();
        IssuedToken issued = new IssuedToken(token, user.userId(), expiresAt);
        activeTokens.put(token, issued);
        return issued;
    }

    public Optional<HostUser> resolveValidToken(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        IssuedToken record = activeTokens.get(token.trim());
        if (record == null) {
            return Optional.empty();
        }
        if (record.expiresAtMillis() <= Instant.now().toEpochMilli()) {
            activeTokens.remove(token.trim());
            return Optional.empty();
        }
        return findUser(record.userId());
    }

    public boolean revokeToken(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        return activeTokens.remove(token.trim()) != null;
    }
}
