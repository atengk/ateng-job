package io.github.atengk.job.core.security;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * 防 SSRF 纵深护栏策略配置（不可变对象）。
 *
 * <p>默认采用最小权限拒绝策略：阻断回环、私有内网、链路本地、云厂商元数据、多播及保留地址段。
 * 运维可显式配置 {@code allowCidrs} 与 {@code allowHosts} 放行受信任内网微服务，
 * 但 {@code blockCloudMetadata} 默认保持 {@code true}，确保云元数据地址不会因宽泛白名单
 * （如 {@code 0.0.0.0/0}、{@code 169.254.0.0/16} 或子域通配符）被意外放通。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class SsrfPolicy {

    private static final SsrfPolicy DEFAULT_STRICT = builder().build();

    private final List<CidrRange> allowCidrs;
    private final List<String> allowHosts;
    private final boolean blockCloudMetadata;

    private SsrfPolicy(Builder builder) {
        this.allowCidrs = List.copyOf(builder.allowCidrs);
        this.allowHosts = List.copyOf(builder.allowHosts);
        this.blockCloudMetadata = builder.blockCloudMetadata;
    }

    /**
     * 返回默认严格策略（空白名单，强制阻断所有内网/本地/云元数据/多播/保留网段）。
     *
     * @return 默认严格策略实例
     */
    public static SsrfPolicy defaultStrict() {
        return DEFAULT_STRICT;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 显式放行的受信任 CIDR 白名单（默认空列表）。
     *
     * @return 不可变 CIDR 列表
     */
    public List<CidrRange> allowCidrs() {
        return allowCidrs;
    }

    /**
     * 显式放行的受信任主机名白名单（规范化小写，支持精确匹配与 {@code *.example.internal} 子域前缀匹配，默认空列表）。
     *
     * @return 不可变主机名规则列表
     */
    public List<String> allowHosts() {
        return allowHosts;
    }

    /**
     * 是否强制硬阻断云厂商元数据地址（默认 {@code true}，开启时优先级高于 {@code allowCidrs} 与 {@code allowHosts}）。
     *
     * @return 默认 {@code true}
     */
    public boolean blockCloudMetadata() {
        return blockCloudMetadata;
    }

    /**
     * 判断规范化后的主机名是否命中 {@code allowHosts} 白名单。
     *
     * @param normalizedHost 已转小写、去除方括号与末尾点号的主机名
     * @return 命中返回 {@code true}
     */
    boolean isHostAllowed(String normalizedHost) {
        if (normalizedHost == null || normalizedHost.isEmpty() || allowHosts.isEmpty()) {
            return false;
        }
        for (String rule : allowHosts) {
            if (rule.startsWith("*.")) {
                String suffix = rule.substring(1); // 包含前导 "."
                if (normalizedHost.length() > suffix.length() && normalizedHost.endsWith(suffix)) {
                    return true;
                }
            } else if (rule.equals(normalizedHost)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断解析后的 IP 是否命中 {@code allowCidrs} 白名单。
     *
     * @param address 待检测 IP
     * @return 命中返回 {@code true}
     */
    boolean isCidrAllowed(InetAddress address) {
        if (allowCidrs.isEmpty()) {
            return false;
        }
        byte[] canonical = CidrRange.canonicalAddressBytes(address);
        for (CidrRange range : allowCidrs) {
            if (range.matchesCanonicalBytes(canonical)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 规范化并校验单条 {@code allow-hosts} 规则：禁止纯通配符 {@code *} 或含非前缀通配符写法。
     */
    static String normalizeAllowHostRule(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("allow-hosts 规则不能为空白");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]") && normalized.length() > 2) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("allow-hosts 规则不能为空: " + raw);
        }
        if (normalized.equals("*") || normalized.equals("*.")) {
            throw new IllegalArgumentException("安全策略禁止使用全局通配符 '*' 作为 allow-hosts 白名单");
        }
        if (normalized.startsWith("*.")) {
            String suffix = normalized.substring(2);
            if (suffix.isEmpty() || suffix.contains("*")) {
                throw new IllegalArgumentException("非法的子域通配符 allow-hosts 规则: " + raw);
            }
            return normalized;
        }
        if (normalized.contains("*")) {
            throw new IllegalArgumentException("allow-hosts 仅支持精确主机名或 '*.domain' 前缀通配符: " + raw);
        }
        return normalized;
    }

    public static final class Builder {

        private final List<CidrRange> allowCidrs = new ArrayList<>();
        private final List<String> allowHosts = new ArrayList<>();
        private boolean blockCloudMetadata = true;

        private Builder() {
        }

        public Builder allowCidr(String cidr) {
            if (cidr != null && !cidr.isBlank()) {
                this.allowCidrs.add(CidrRange.parse(cidr));
            }
            return this;
        }

        public Builder allowCidrs(Collection<String> cidrs) {
            if (cidrs != null) {
                for (String cidr : cidrs) {
                    if (cidr != null && !cidr.isBlank()) {
                        this.allowCidrs.add(CidrRange.parse(cidr));
                    }
                }
            }
            return this;
        }

        public Builder allowHost(String hostRule) {
            if (hostRule != null && !hostRule.isBlank()) {
                this.allowHosts.add(normalizeAllowHostRule(hostRule));
            }
            return this;
        }

        public Builder allowHosts(Collection<String> hostRules) {
            if (hostRules != null) {
                for (String rule : hostRules) {
                    if (rule != null && !rule.isBlank()) {
                        this.allowHosts.add(normalizeAllowHostRule(rule));
                    }
                }
            }
            return this;
        }

        /**
         * 控制是否启用云厂商元数据硬阻断（默认 {@code true}）。
         *
         * @param blockCloudMetadata {@code true} 时即使白名单包含宽泛 CIDR 仍阻断元数据地址
         * @return 当前构建器
         */
        public Builder blockCloudMetadata(boolean blockCloudMetadata) {
            this.blockCloudMetadata = blockCloudMetadata;
            return this;
        }

        public SsrfPolicy build() {
            return new SsrfPolicy(this);
        }
    }
}
