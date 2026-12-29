package io.github.atengk.job.server.worker;

import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code /internal/worker/*} 独立机器鉴权强类型配置（前缀 {@code ateng.job.server.worker-auth}），
 * 与控制台人机鉴权（{@code ateng.job.server.auth}）彻底解耦。
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ConfigurationProperties(prefix = "ateng.job.server.worker-auth")
public class WorkerAuthProperties {

    private WorkerAuthMode mode = WorkerAuthMode.NONE;
    private String staticToken = "";
    private final Hmac hmac = new Hmac();

    public WorkerAuthMode getMode() {
        return mode;
    }

    public void setMode(WorkerAuthMode mode) {
        this.mode = mode == null ? WorkerAuthMode.NONE : mode;
    }

    public String getStaticToken() {
        return staticToken;
    }

    public void setStaticToken(String staticToken) {
        this.staticToken = staticToken == null ? "" : staticToken;
    }

    public Hmac getHmac() {
        return hmac;
    }

    /**
     * {@code HMAC_SHA256} 机器签名鉴权参数，支持全局密钥与按 {@code WorkerGroup} 隔离的独立密钥映射。
     */
    public static class Hmac {

        private String globalSecret = "";
        private Map<String, String> groupSecrets = new LinkedHashMap<>();
        private Duration maxClockSkew = Duration.ofMinutes(5);
        private int maxCachedNonces = 100_000;

        public String getGlobalSecret() {
            return globalSecret;
        }

        public void setGlobalSecret(String globalSecret) {
            this.globalSecret = globalSecret == null ? "" : globalSecret;
        }

        public Map<String, String> getGroupSecrets() {
            return groupSecrets;
        }

        public void setGroupSecrets(Map<String, String> groupSecrets) {
            this.groupSecrets = groupSecrets == null ? new LinkedHashMap<>() : new LinkedHashMap<>(groupSecrets);
        }

        public Duration getMaxClockSkew() {
            return maxClockSkew;
        }

        public void setMaxClockSkew(Duration maxClockSkew) {
            this.maxClockSkew = (maxClockSkew == null || maxClockSkew.isZero() || maxClockSkew.isNegative())
                    ? Duration.ofMinutes(5)
                    : maxClockSkew;
        }

        public int getMaxCachedNonces() {
            return maxCachedNonces;
        }

        public void setMaxCachedNonces(int maxCachedNonces) {
            this.maxCachedNonces = maxCachedNonces <= 0 ? 100_000 : maxCachedNonces;
        }
    }
}
