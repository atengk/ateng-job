package io.github.atengk.job.transport.http;

import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 客户端连接 {@code /internal/worker/*} 使用的独立机器鉴权配置。
 *
 * <p>支持 {@code NONE}、{@code STATIC_TOKEN} 及生产推荐的 {@code HMAC_SHA256}（支持全局密钥、按
 * {@code WorkerGroup} 独立密钥映射以及显式锁定签发工作组）。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerAuthConfig {

    private final WorkerAuthMode mode;
    private final String staticToken;
    private final String hmacGlobalSecret;
    private final Map<String, String> hmacGroupSecrets;
    private final String fixedWorkerGroup;

    private WorkerAuthConfig(WorkerAuthMode mode,
                             String staticToken,
                             String hmacGlobalSecret,
                             Map<String, String> hmacGroupSecrets,
                             String fixedWorkerGroup) {
        this.mode = mode;
        this.staticToken = staticToken;
        this.hmacGlobalSecret = hmacGlobalSecret;
        this.hmacGroupSecrets = hmacGroupSecrets;
        this.fixedWorkerGroup = fixedWorkerGroup;
    }

    /**
     * 创建免鉴权配置（仅限本地开发体验）。
     */
    public static WorkerAuthConfig none() {
        return new WorkerAuthConfig(WorkerAuthMode.NONE, null, null, Map.of(), null);
    }

    /**
     * 创建独立机器静态 Bearer 令牌配置。
     *
     * @param token 非空白机器令牌
     */
    public static WorkerAuthConfig staticToken(String token) {
        String valid = requireNonBlank(token, "staticToken");
        return new WorkerAuthConfig(WorkerAuthMode.STATIC_TOKEN, valid, null, Map.of(), null);
    }

    /**
     * 创建单密钥 {@code HMAC_SHA256} 配置（请求头工作组随目标请求动态填入）。
     *
     * @param secret 非空白 HMAC 密钥
     */
    public static WorkerAuthConfig hmacSha256(String secret) {
        String valid = requireNonBlank(secret, "hmacSecret");
        return new WorkerAuthConfig(WorkerAuthMode.HMAC_SHA256, null, valid, Map.of(), null);
    }

    /**
     * 创建支持全局密钥与按 {@code WorkerGroup} 独立密钥映射的 {@code HMAC_SHA256} 配置。
     *
     * @param globalSecret 可选全局密钥（无组专属密钥时回退）
     * @param groupSecrets 可选按工作组隔离的密钥映射
     */
    public static WorkerAuthConfig hmacSha256(String globalSecret, Map<String, String> groupSecrets) {
        String cleanedGlobal = trimToNull(globalSecret);
        Map<String, String> cleanedGroups = new LinkedHashMap<>();
        if (groupSecrets != null) {
            for (Map.Entry<String, String> entry : groupSecrets.entrySet()) {
                String group = requireNonBlank(entry.getKey(), "groupSecrets.key");
                String secret = requireNonBlank(entry.getValue(), "groupSecrets[" + group + "]");
                cleanedGroups.put(group, secret);
            }
        }
        if (cleanedGlobal == null && cleanedGroups.isEmpty()) {
            throw new IllegalArgumentException("HMAC_SHA256 必须至少配置 globalSecret 或一个 groupSecrets");
        }
        return new WorkerAuthConfig(WorkerAuthMode.HMAC_SHA256, null, cleanedGlobal, Map.copyOf(cleanedGroups), null);
    }

    /**
     * 创建显式绑定固定签名工作组的 {@code HMAC_SHA256} 配置（用于单组严格隔离与安全越权测试）。
     *
     * @param authWorkerGroup 写入 {@code X-Ateng-Worker-Group} 请求头的认证工作组
     * @param secret          该工作组对应的 HMAC 密钥
     */
    public static WorkerAuthConfig hmacSha256ForGroup(String authWorkerGroup, String secret) {
        String validGroup = requireNonBlank(authWorkerGroup, "authWorkerGroup");
        String validSecret = requireNonBlank(secret, "secret");
        return new WorkerAuthConfig(
                WorkerAuthMode.HMAC_SHA256, null, null, Map.of(validGroup, validSecret), validGroup);
    }

    public WorkerAuthMode mode() {
        return mode;
    }

    public String staticToken() {
        return staticToken;
    }

    /**
     * 解析写入 {@code X-Ateng-Worker-Group} 请求头的认证工作组。
     */
    public String resolveAuthWorkerGroup(String requestedWorkerGroup) {
        if (fixedWorkerGroup != null) {
            return fixedWorkerGroup;
        }
        return requireNonBlank(requestedWorkerGroup, "workerGroup");
    }

    /**
     * 解析指定认证工作组对应的 HMAC 密钥。
     */
    public String resolveHmacSecret(String authWorkerGroup) {
        String secret = hmacGroupSecrets.get(authWorkerGroup);
        if (secret != null) {
            return secret;
        }
        if (hmacGlobalSecret != null) {
            return hmacGlobalSecret;
        }
        throw new IllegalStateException("未为工作组 [" + authWorkerGroup + "] 配置 HMAC 密钥");
    }

    private static String requireNonBlank(String value, String fieldName) {
        HttpPullTransportConfig.rejectControlChars(value, fieldName);
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            throw new IllegalArgumentException(fieldName + " 不能为空白");
        }
        return trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        HttpPullTransportConfig.rejectControlChars(value, "鉴权配置");
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    @Override
    public String toString() {
        return "WorkerAuthConfig[mode=" + mode
                + ", hasStaticToken=" + (staticToken != null)
                + ", hasGlobalSecret=" + (hmacGlobalSecret != null)
                + ", groupSecretKeys=" + hmacGroupSecrets.keySet()
                + ", fixedWorkerGroup=" + fixedWorkerGroup + "]";
    }
}
