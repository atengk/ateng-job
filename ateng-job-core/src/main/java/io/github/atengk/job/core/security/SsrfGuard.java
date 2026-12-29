package io.github.atengk.job.core.security;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * 内核级纯 Java 防 SSRF 纵深护栏，供内置 {@code HttpJob}（{@code ateng.http}）及后续 Webhook 事件插件统一复用。
 *
 * <p>核心纵深防御链路：</p>
 * <ol>
 *   <li>协议白名单：仅放行 {@code http} / {@code https}，阻断 {@code file}、{@code ftp}、{@code gopher} 等任意非 HTTP 协议；</li>
 *   <li>云厂商元数据硬拦截：默认阻断 AWS/GCP/Azure/OpenStack/阿里云/腾讯云等元数据主机名与 IP（即使配置了宽泛白名单亦不可意外放通）；</li>
 *   <li>实时全量 DNS 解析：每次建连与每一次 HTTP 重定向前实时解析并校验全部返回的 IP（含 IPv4-mapped IPv6 与 NAT64 嵌入地址），
 *       防止多 A 记录混杂内网 IP 与 DNS Rebinding 绕过；</li>
 *   <li>默认拒绝非公网地址：阻断回环、RFC 1918 / ULA 内网、链路本地、CGNAT、多播、未指定及保留网段，仅在命中显式
 *       {@code allow-hosts} / {@code allow-cidrs} 时放行受信任内网服务。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class SsrfGuard {

    /**
     * 云厂商元数据知名主机名集合（默认硬拦截）。
     */
    private static final Set<String> CLOUD_METADATA_HOSTS = Set.of(
            "metadata",
            "metadata.google.internal",
            "metadata.goog",
            "instance-data",
            "instance-data.ec2.internal",
            "metadata.azure.internal",
            "metadata.tencentyun.com"
    );

    /**
     * 云厂商元数据知名 IP 地址集合（默认硬拦截，优先级高于任意 allow-cidrs / allow-hosts 白名单）。
     */
    private static final List<NamedRange> CLOUD_METADATA_RANGES = List.of(
            new NamedRange("cloud-metadata-imds", CidrRange.parse("169.254.169.254/32")),
            new NamedRange("cloud-metadata-ecs-task", CidrRange.parse("169.254.170.2/32")),
            new NamedRange("cloud-metadata-aws-dns", CidrRange.parse("169.254.169.253/32")),
            new NamedRange("cloud-metadata-aws-time", CidrRange.parse("169.254.169.123/32")),
            new NamedRange("cloud-metadata-alibaba", CidrRange.parse("100.100.100.200/32")),
            new NamedRange("cloud-metadata-tencent", CidrRange.parse("169.254.0.23/32")),
            new NamedRange("cloud-metadata-imds-v6", CidrRange.parse("fd00:ec2::254/128"))
    );

    /**
     * 默认拒绝的非公网/保留地址网段列表。
     */
    private static final List<NamedRange> DEFAULT_BLOCKED_RANGES = List.of(
            // IPv4 默认拒绝段
            new NamedRange("unspecified-v4", CidrRange.parse("0.0.0.0/8")),
            new NamedRange("private-rfc1918-10", CidrRange.parse("10.0.0.0/8")),
            new NamedRange("cgnat-rfc6598", CidrRange.parse("100.64.0.0/10")),
            new NamedRange("loopback-v4", CidrRange.parse("127.0.0.0/8")),
            new NamedRange("link-local-v4", CidrRange.parse("169.254.0.0/16")),
            new NamedRange("private-rfc1918-172", CidrRange.parse("172.16.0.0/12")),
            new NamedRange("ietf-protocol-v4", CidrRange.parse("192.0.0.0/24")),
            new NamedRange("test-net-1", CidrRange.parse("192.0.2.0/24")),
            new NamedRange("6to4-relay-anycast", CidrRange.parse("192.88.99.0/24")),
            new NamedRange("private-rfc1918-192", CidrRange.parse("192.168.0.0/16")),
            new NamedRange("benchmarking-v4", CidrRange.parse("198.18.0.0/15")),
            new NamedRange("test-net-2", CidrRange.parse("198.51.100.0/24")),
            new NamedRange("test-net-3", CidrRange.parse("203.0.113.0/24")),
            new NamedRange("multicast-v4", CidrRange.parse("224.0.0.0/4")),
            new NamedRange("reserved-broadcast-v4", CidrRange.parse("240.0.0.0/4")),
            // IPv6 默认拒绝段
            new NamedRange("unspecified-v6", CidrRange.parse("::/128")),
            new NamedRange("loopback-v6", CidrRange.parse("::1/128")),
            new NamedRange("nat64-well-known", CidrRange.parse("64:ff9b::/96")),
            new NamedRange("nat64-local", CidrRange.parse("64:ff9b:1::/48")),
            new NamedRange("discard-v6", CidrRange.parse("100::/64")),
            new NamedRange("documentation-v6", CidrRange.parse("2001:db8::/32")),
            new NamedRange("6to4-v6", CidrRange.parse("2002::/16")),
            new NamedRange("private-ula-v6", CidrRange.parse("fc00::/7")),
            new NamedRange("link-local-v6", CidrRange.parse("fe80::/10")),
            new NamedRange("site-local-v6", CidrRange.parse("fec0::/10")),
            new NamedRange("multicast-v6", CidrRange.parse("ff00::/8"))
    );

    private final SsrfPolicy policy;
    private final DnsResolver dnsResolver;

    public SsrfGuard(SsrfPolicy policy) {
        this(policy, DnsResolver.systemDefault());
    }

    public SsrfGuard(SsrfPolicy policy, DnsResolver dnsResolver) {
        this.policy = Objects.requireNonNull(policy, "policy 不能为空");
        this.dnsResolver = Objects.requireNonNull(dnsResolver, "dnsResolver 不能为空");
    }

    /**
     * 创建采用默认严格策略与系统 DNS 的防 SSRF 护栏实例。
     *
     * @return 默认严格护栏
     */
    public static SsrfGuard defaultStrict() {
        return new SsrfGuard(SsrfPolicy.defaultStrict(), DnsResolver.systemDefault());
    }

    public SsrfPolicy policy() {
        return policy;
    }

    /**
     * 校验目标 URI 字符串是否允许发起出网请求。
     *
     * @param rawUri 目标 URI 字符串
     * @return 校验通过后的目标快照（含本次实时解析出的全部 IP）
     * @throws SsrfBlockedException 目标协议、主机名、DNS 结果或任意解析 IP 命中阻断策略时抛出
     */
    public ValidatedTarget validate(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            throw new SsrfBlockedException("", "目标 URL 不能为空");
        }
        URI uri;
        try {
            uri = URI.create(rawUri.trim());
        } catch (IllegalArgumentException ex) {
            throw new SsrfBlockedException("", "目标 URL 格式非法", ex);
        }
        return validate(uri);
    }

    /**
     * 校验目标 {@link URI} 是否允许发起出网请求。
     *
     * @param uri 目标 URI
     * @return 校验通过后的目标快照（含本次实时解析出的全部 IP）
     * @throws SsrfBlockedException 命中任意防 SSRF 阻断条件时抛出
     */
    public ValidatedTarget validate(URI uri) {
        if (uri == null) {
            throw new SsrfBlockedException("", "目标 URI 不能为空");
        }
        String sanitized = sanitizeUriForMessage(uri);

        // 1. 严格限制协议仅允许 http / https
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new SsrfBlockedException(sanitized, "仅允许 http/https 协议，已拒绝协议: " + scheme);
        }

        // 2. 提取并规范化主机名（拒绝空 host 与非法 authority）
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new SsrfBlockedException(sanitized, "目标 URL 缺少有效主机名");
        }
        String hostForDns = stripBrackets(rawHost.trim());
        String normalizedHost = normalizeHost(hostForDns);
        if (normalizedHost.isEmpty()) {
            throw new SsrfBlockedException(sanitized, "目标主机名规范化后为空");
        }

        // 3. 云厂商元数据主机名硬阻断（不受 allow-hosts / allow-cidrs 放通）
        if (policy.blockCloudMetadata() && CLOUD_METADATA_HOSTS.contains(normalizedHost)) {
            throw new SsrfBlockedException(sanitized, "禁止访问云厂商元数据主机: " + normalizedHost);
        }

        // 4. 实时解析全部目标 IP（Fail-Closed：解析异常或结果为空一律拒绝）
        List<InetAddress> resolved;
        try {
            resolved = dnsResolver.resolve(hostForDns);
        } catch (UnknownHostException | SecurityException ex) {
            throw new SsrfBlockedException(sanitized, "目标主机 DNS 解析失败（Fail-Closed）: " + normalizedHost, ex);
        }
        if (resolved == null || resolved.isEmpty()) {
            throw new SsrfBlockedException(sanitized, "目标主机 DNS 解析结果为空（Fail-Closed）: " + normalizedHost);
        }

        // 5. 逐一校验全部解析 IP，杜绝多 A 记录混杂内网或云元数据地址绕过
        boolean hostAllowlisted = policy.isHostAllowed(normalizedHost);
        for (InetAddress address : resolved) {
            if (address == null) {
                throw new SsrfBlockedException(sanitized, "DNS 解析返回了空 IP 地址条目");
            }
            validateAddress(sanitized, normalizedHost, address, hostAllowlisted);
        }

        return new ValidatedTarget(uri, normalizedHost, List.copyOf(resolved));
    }

    private void validateAddress(String sanitizedTarget,
                                 String normalizedHost,
                                 InetAddress address,
                                 boolean hostAllowlisted) {
        byte[] canonical = CidrRange.canonicalAddressBytes(address);
        String ipText = CidrRange.formatAddress(canonical);

        // 5a. 云厂商元数据 IP 硬阻断（同时覆盖 IPv4-mapped IPv6 与 NAT64 内嵌 IPv4），默认不受宽泛白名单豁免
        if (policy.blockCloudMetadata()) {
            String metadataHit = matchCloudMetadata(canonical);
            if (metadataHit != null) {
                throw new SsrfBlockedException(sanitizedTarget,
                        "禁止访问云厂商元数据地址（" + metadataHit + "）: host=" + normalizedHost + ", ip=" + ipText);
            }
            byte[] nat64V4 = CidrRange.extractNat64EmbeddedIpv4(canonical);
            if (nat64V4 != null) {
                String embeddedHit = matchCloudMetadata(nat64V4);
                if (embeddedHit != null) {
                    throw new SsrfBlockedException(sanitizedTarget,
                            "禁止经由 NAT64 访问云厂商元数据地址（" + embeddedHit + "）: host=" + normalizedHost + ", ip=" + ipText);
                }
            }
        }

        // 5b. 检测是否命中默认拒绝网段（或 JDK 判定的本地/多播/站点本地地址）
        String blockedCategory = matchDefaultBlocked(canonical, address);
        if (blockedCategory == null) {
            return;
        }

        // 5c. 仅当显式命中 allow-hosts 或 allow-cidrs 白名单时放行受信任内网服务
        if (hostAllowlisted || policy.isCidrAllowed(address)) {
            return;
        }

        throw new SsrfBlockedException(sanitizedTarget,
                "目标 IP 命中默认拒绝网段（" + blockedCategory + "）且未在白名单放行: host=" + normalizedHost + ", ip=" + ipText);
    }

    private static String matchCloudMetadata(byte[] canonicalBytes) {
        for (NamedRange range : CLOUD_METADATA_RANGES) {
            if (range.cidr().matchesCanonicalBytes(canonicalBytes)) {
                return range.name();
            }
        }
        return null;
    }

    private static String matchDefaultBlocked(byte[] canonicalBytes, InetAddress rawAddress) {
        for (NamedRange range : DEFAULT_BLOCKED_RANGES) {
            if (range.cidr().matchesCanonicalBytes(canonicalBytes)) {
                return range.name();
            }
        }
        if (rawAddress.isAnyLocalAddress()
                || rawAddress.isLoopbackAddress()
                || rawAddress.isLinkLocalAddress()
                || rawAddress.isSiteLocalAddress()
                || rawAddress.isMulticastAddress()) {
            return "non-global-address";
        }
        return null;
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String normalizeHost(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        while (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        return lower;
    }

    /**
     * 构造不含用户信息与查询串的安全 URI 展示文本，避免异常消息泄露敏感查询参数。
     *
     * @param uri 原始 URI
     * @return 脱敏后的 scheme://host[:port]/path
     */
    public static String sanitizeUriForMessage(URI uri) {
        if (uri == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (uri.getScheme() != null) {
            sb.append(uri.getScheme()).append("://");
        }
        if (uri.getHost() != null) {
            sb.append(uri.getHost());
            if (uri.getPort() > 0) {
                sb.append(':').append(uri.getPort());
            }
        }
        if (uri.getRawPath() != null && !uri.getRawPath().isEmpty()) {
            sb.append(uri.getRawPath());
        }
        return sb.toString();
    }

    private record NamedRange(String name, CidrRange cidr) {
    }

    /**
     * 校验通过后的目标地址及当次实时解析得到的全部 IP 地址列表。
     *
     * @param uri               已校验 URI
     * @param normalizedHost    规范化主机名
     * @param resolvedAddresses 实时解析得到的全部 IP 地址
     */
    public record ValidatedTarget(URI uri, String normalizedHost, List<InetAddress> resolvedAddresses) {
    }
}
