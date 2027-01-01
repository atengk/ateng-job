package io.github.atengk.job.server;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code ateng-job-server} 独立发行壳强类型配置（前缀 {@code ateng.job.server}）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@ConfigurationProperties(prefix = "ateng.job.server")
public class ServerAuthProperties {

    private final Auth auth = new Auth();
    private final MultiTenant multiTenant = new MultiTenant();

    public Auth getAuth() {
        return auth;
    }

    public MultiTenant getMultiTenant() {
        return multiTenant;
    }

    /**
     * 独立服务端五态轻鉴权配置（{@code NONE} / {@code STATIC_TOKEN} / {@code ACCESS_TOKEN} /
     * {@code TRUSTED_HEADER} / {@code TRUSTED_HEADER_OR_ACCESS_TOKEN}）。
     */
    public static class Auth {

        private ServerAuthMode mode = ServerAuthMode.NONE;
        private String staticToken = "";
        private String staticTokenPrincipalId = "server-admin";
        private String staticTokenDisplayName = "Server Admin";
        private final TrustedHeader trustedHeader = new TrustedHeader();

        public ServerAuthMode getMode() {
            return mode;
        }

        public void setMode(ServerAuthMode mode) {
            this.mode = mode == null ? ServerAuthMode.NONE : mode;
        }

        public String getStaticToken() {
            return staticToken;
        }

        public void setStaticToken(String staticToken) {
            this.staticToken = staticToken == null ? "" : staticToken;
        }

        public String getStaticTokenPrincipalId() {
            return staticTokenPrincipalId;
        }

        public void setStaticTokenPrincipalId(String staticTokenPrincipalId) {
            this.staticTokenPrincipalId = (staticTokenPrincipalId == null || staticTokenPrincipalId.isBlank())
                    ? "server-admin"
                    : staticTokenPrincipalId.trim();
        }

        public String getStaticTokenDisplayName() {
            return staticTokenDisplayName;
        }

        public void setStaticTokenDisplayName(String staticTokenDisplayName) {
            this.staticTokenDisplayName = (staticTokenDisplayName == null || staticTokenDisplayName.isBlank())
                    ? "Server Admin"
                    : staticTokenDisplayName.trim();
        }

        public TrustedHeader getTrustedHeader() {
            return trustedHeader;
        }
    }

    /**
     * 前置网关可信请求头鉴权参数。
     */
    public static class TrustedHeader {

        private String userHeader = "X-Forwarded-User";
        private String displayNameHeader = "X-Forwarded-User-Name";
        private String permissionsHeader = "X-Forwarded-Permissions";
        private String workerGroupsHeader = "X-Forwarded-Worker-Groups";
        private String tenantHeader = "X-Forwarded-Tenant";
        private String availableTenantsHeader = "X-Forwarded-Available-Tenants";
        private List<String> defaultPermissions = new ArrayList<>(List.of("ateng-job:read"));
        private String sharedSecretHeader = "X-Ateng-Job-Proxy-Secret";
        private String sharedSecret = "";

        public String getUserHeader() {
            return userHeader;
        }

        public void setUserHeader(String userHeader) {
            this.userHeader = userHeader == null || userHeader.isBlank() ? "X-Forwarded-User" : userHeader.trim();
        }

        public String getDisplayNameHeader() {
            return displayNameHeader;
        }

        public void setDisplayNameHeader(String displayNameHeader) {
            this.displayNameHeader = displayNameHeader == null || displayNameHeader.isBlank()
                    ? "X-Forwarded-User-Name"
                    : displayNameHeader.trim();
        }

        public String getPermissionsHeader() {
            return permissionsHeader;
        }

        public void setPermissionsHeader(String permissionsHeader) {
            this.permissionsHeader = permissionsHeader == null || permissionsHeader.isBlank()
                    ? "X-Forwarded-Permissions"
                    : permissionsHeader.trim();
        }

        public String getWorkerGroupsHeader() {
            return workerGroupsHeader;
        }

        public void setWorkerGroupsHeader(String workerGroupsHeader) {
            this.workerGroupsHeader = workerGroupsHeader == null || workerGroupsHeader.isBlank()
                    ? "X-Forwarded-Worker-Groups"
                    : workerGroupsHeader.trim();
        }

        public String getTenantHeader() {
            return tenantHeader;
        }

        public void setTenantHeader(String tenantHeader) {
            this.tenantHeader = tenantHeader == null || tenantHeader.isBlank()
                    ? "X-Forwarded-Tenant"
                    : tenantHeader.trim();
        }

        public String getAvailableTenantsHeader() {
            return availableTenantsHeader;
        }

        public void setAvailableTenantsHeader(String availableTenantsHeader) {
            this.availableTenantsHeader = availableTenantsHeader == null || availableTenantsHeader.isBlank()
                    ? "X-Forwarded-Available-Tenants"
                    : availableTenantsHeader.trim();
        }

        public List<String> getDefaultPermissions() {
            return defaultPermissions;
        }

        public void setDefaultPermissions(List<String> defaultPermissions) {
            this.defaultPermissions = defaultPermissions == null ? new ArrayList<>() : new ArrayList<>(defaultPermissions);
        }

        public String getSharedSecretHeader() {
            return sharedSecretHeader;
        }

        public void setSharedSecretHeader(String sharedSecretHeader) {
            this.sharedSecretHeader = sharedSecretHeader == null || sharedSecretHeader.isBlank()
                    ? "X-Ateng-Job-Proxy-Secret"
                    : sharedSecretHeader.trim();
        }

        public String getSharedSecret() {
            return sharedSecret;
        }

        public void setSharedSecret(String sharedSecret) {
            this.sharedSecret = sharedSecret == null ? "" : sharedSecret;
        }
    }

    /**
     * 独立服务端可选多租户隔离配置。
     */
    public static class MultiTenant {

        private boolean enabled = false;
        private List<String> availableTenants = new ArrayList<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public List<String> getAvailableTenants() {
            return availableTenants;
        }

        public void setAvailableTenants(List<String> availableTenants) {
            this.availableTenants = availableTenants == null ? new ArrayList<>() : new ArrayList<>(availableTenants);
        }
    }
}
