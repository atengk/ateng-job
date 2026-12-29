package io.github.atengk.job.core.security;

import io.github.atengk.job.core.exception.NonRetryableJobException;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 内核防 SSRF 纵深护栏与 CIDR 匹配单元测试：覆盖协议白名单、回环/内网/链路本地/云元数据/多播/保留段、
 * IPv4-mapped IPv6 与 NAT64 绕过防护、多 A 记录、DNS 失败 Fail-Closed、DNS Rebinding 及白名单隔离。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class SsrfGuardTest {

    @Test
    void rejectsNonHttpSchemesAndMalformedTargets() {
        SsrfGuard guard = SsrfGuard.defaultStrict();

        for (String badUri : List.of(
                "",
                "   ",
                "file:///etc/passwd",
                "ftp://example.com/a.txt",
                "gopher://127.0.0.1:6379/_INFO",
                "jar:http://example.com/app.jar!/",
                "http:///missing-host",
                "http://bad_host_underscore/path"
        )) {
            assertThatThrownBy(() -> guard.validate(badUri))
                    .as("非法目标应被阻断: %s", badUri)
                    .isInstanceOf(SsrfBlockedException.class)
                    .isInstanceOf(NonRetryableJobException.class)
                    .satisfies(ex -> assertThat(((SsrfBlockedException) ex).getErrorCode())
                            .isEqualTo(SsrfBlockedException.ERROR_CODE));
        }
    }

    @Test
    void allowsPublicIpv4AndIpv6UnderDefaultStrictPolicy() throws Exception {
        DnsResolver resolver = host -> switch (host) {
            case "public-v4.example.com" -> List.of(ip("93.184.216.34"));
            case "public-v6.example.com" -> List.of(ip("2606:2800:220:1:248:1893:25c8:1946"));
            default -> throw new UnknownHostException(host);
        };
        SsrfGuard guard = new SsrfGuard(SsrfPolicy.defaultStrict(), resolver);

        SsrfGuard.ValidatedTarget v4 = guard.validate("https://public-v4.example.com/v1/health");
        assertThat(v4.normalizedHost()).isEqualTo("public-v4.example.com");
        assertThat(v4.resolvedAddresses()).hasSize(1);

        SsrfGuard.ValidatedTarget v6 = guard.validate("https://public-v6.example.com/v1/health");
        assertThat(v6.resolvedAddresses()).hasSize(1);
    }

    @Test
    void blocksLoopbackPrivateLinkLocalCgnatMulticastReservedAndIpv6MappedAddressesByDefault() {
        List<String> blockedIps = List.of(
                "0.0.0.0",
                "0.1.2.3",
                "127.0.0.1",
                "127.255.255.254",
                "10.0.0.1",
                "172.16.0.1",
                "172.31.255.254",
                "192.168.1.10",
                "100.64.0.1",
                "100.100.100.200",
                "169.254.1.1",
                "169.254.169.254",
                "169.254.170.2",
                "192.0.2.1",
                "198.18.0.1",
                "198.51.100.1",
                "203.0.113.1",
                "224.0.0.1",
                "240.0.0.1",
                "255.255.255.255",
                "::",
                "::1",
                "fc00::1",
                "fd12:3456:789a::1",
                "fd00:ec2::254",
                "fe80::1",
                "ff02::1",
                "2001:db8::1",
                "64:ff9b::10.0.0.1",
                "::ffff:127.0.0.1",
                "::ffff:10.0.0.8",
                "::ffff:169.254.169.254"
        );

        for (String blockedIp : blockedIps) {
            SsrfGuard guard = new SsrfGuard(SsrfPolicy.defaultStrict(), host -> List.of(ip(blockedIp)));
            assertThatThrownBy(() -> guard.validate("http://target.test/secret?apiKey=SENSITIVE_DO_NOT_LEAK"))
                    .as("默认严格策略必须阻断非公网/元数据 IP: %s", blockedIp)
                    .isInstanceOf(SsrfBlockedException.class)
                    .hasMessageNotContaining("SENSITIVE_DO_NOT_LEAK");
        }
    }

    @Test
    void cloudMetadataRemainsBlockedEvenUnderBroadAllowlistsUnlessExplicitlyDisabled() {
        SsrfPolicy broadPolicy = SsrfPolicy.builder()
                .allowCidr("0.0.0.0/0")
                .allowCidr("169.254.0.0/16")
                .allowCidr("100.64.0.0/10")
                .allowCidr("::/0")
                .allowHost("*.google.internal")
                .allowHost("metadata.google.internal")
                .allowHost("169.254.169.254")
                .allowHost("evil.svc.cluster.local")
                .build();

        // 元数据知名主机名直接硬拦截
        SsrfGuard hostnameGuard = new SsrfGuard(broadPolicy, host -> List.of(ip("93.184.216.34")));
        for (String metaHost : List.of(
                "http://metadata.google.internal/computeMetadata/v1/",
                "http://metadata.google.internal./computeMetadata/v1/",
                "http://metadata.goog/computeMetadata/v1/",
                "http://instance-data/latest/meta-data/"
        )) {
            assertThatThrownBy(() -> hostnameGuard.validate(metaHost))
                    .as("宽泛白名单下仍须阻断云元数据主机名: %s", metaHost)
                    .isInstanceOf(SsrfBlockedException.class);
        }

        // 元数据知名 IP（含 IPv4-mapped IPv6 与 NAT64）即使命中 0.0.0.0/0 或子域白名单仍硬拦截
        for (String metaIp : List.of(
                "169.254.169.254",
                "169.254.170.2",
                "100.100.100.200",
                "fd00:ec2::254",
                "::ffff:169.254.169.254",
                "64:ff9b::169.254.169.254"
        )) {
            SsrfGuard ipGuard = new SsrfGuard(broadPolicy, host -> List.of(ip(metaIp)));
            assertThatThrownBy(() -> ipGuard.validate("http://evil.svc.cluster.local/meta"))
                    .as("宽泛白名单下仍须阻断云元数据 IP: %s", metaIp)
                    .isInstanceOf(SsrfBlockedException.class);
        }

        // 仅当显式设置 blockCloudMetadata(false) 且在白名单内才放行
        SsrfPolicy explicitlyOptedOut = SsrfPolicy.builder()
                .allowCidr("169.254.169.254/32")
                .blockCloudMetadata(false)
                .build();
        SsrfGuard relaxedGuard = new SsrfGuard(explicitlyOptedOut, host -> List.of(ip("169.254.169.254")));
        assertThat(relaxedGuard.validate("http://169.254.169.254/latest/meta-data/").resolvedAddresses()).hasSize(1);
    }

    @Test
    void rejectsWildcardAllAllowHostsRule() {
        assertThatThrownBy(() -> SsrfPolicy.builder().allowHost("*"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SsrfPolicy.builder().allowHost("*."))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SsrfPolicy.builder().allowHost("api.*.internal"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void allowsTrustedInternalServicesViaExplicitCidrsAndHostsWhileBlockingOthers() throws Exception {
        SsrfPolicy policy = SsrfPolicy.builder()
                .allowCidr("10.20.0.0/16")
                .allowHost("billing.internal.local")
                .allowHost("*.svc.cluster.local")
                .build();

        DnsResolver resolver = host -> switch (host) {
            case "crm.corp" -> List.of(ip("10.20.3.4"));
            case "other.corp" -> List.of(ip("10.21.3.4"));
            case "billing.internal.local" -> List.of(ip("192.168.50.8"));
            case "orders.prod.svc.cluster.local" -> List.of(ip("172.20.0.5"));
            case "svc.cluster.local" -> List.of(ip("172.20.0.5"));
            case "evil-svc.cluster.local" -> List.of(ip("172.20.0.5"));
            default -> throw new UnknownHostException(host);
        };
        SsrfGuard guard = new SsrfGuard(policy, resolver);

        assertThat(guard.validate("http://crm.corp/api").normalizedHost()).isEqualTo("crm.corp");
        assertThat(guard.validate("http://billing.internal.local/pay").normalizedHost())
                .isEqualTo("billing.internal.local");
        assertThat(guard.validate("http://orders.prod.svc.cluster.local/run").normalizedHost())
                .isEqualTo("orders.prod.svc.cluster.local");

        assertThatThrownBy(() -> guard.validate("http://other.corp/api"))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatThrownBy(() -> guard.validate("http://svc.cluster.local/api"))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatThrownBy(() -> guard.validate("http://evil-svc.cluster.local/api"))
                .isInstanceOf(SsrfBlockedException.class);
    }

    @Test
    void blocksDualARecordWithMixedPublicAndPrivateIpAndFailsClosedOnDnsErrorsAndRebinding() throws Exception {
        // 1. 多 A 记录中混入任一私网 IP 必须整体阻断
        SsrfGuard mixedGuard = new SsrfGuard(
                SsrfPolicy.defaultStrict(),
                host -> List.of(ip("93.184.216.34"), ip("127.0.0.1"))
        );
        assertThatThrownBy(() -> mixedGuard.validate("https://dual-record.example.com/hook"))
                .isInstanceOf(SsrfBlockedException.class);

        // 2. DNS 失败或返回空列表必须 Fail-Closed 阻断
        SsrfGuard failingDns = new SsrfGuard(SsrfPolicy.defaultStrict(), host -> {
            throw new UnknownHostException("nxdomain: " + host);
        });
        assertThatThrownBy(() -> failingDns.validate("https://nx.example.com/hook"))
                .isInstanceOf(SsrfBlockedException.class);

        SsrfGuard emptyDns = new SsrfGuard(SsrfPolicy.defaultStrict(), host -> List.of());
        assertThatThrownBy(() -> emptyDns.validate("https://empty.example.com/hook"))
                .isInstanceOf(SsrfBlockedException.class);

        // 3. 模拟 DNS Rebinding：第一次解析为公网放行，第二次重绑至 10.0.0.9 实时拦截
        AtomicInteger calls = new AtomicInteger();
        SsrfGuard rebindingGuard = new SsrfGuard(SsrfPolicy.defaultStrict(), host -> {
            if (calls.incrementAndGet() == 1) {
                return List.of(ip("93.184.216.34"));
            }
            return List.of(ip("10.0.0.9"));
        });
        assertThat(rebindingGuard.validate("https://rebind.example.com/step1").resolvedAddresses()).hasSize(1);
        assertThatThrownBy(() -> rebindingGuard.validate("https://rebind.example.com/step2"))
                .isInstanceOf(SsrfBlockedException.class);
    }

    @Test
    void cidrRangeParsesIpv4Ipv6AndRejectsInvalidExpressions() throws Exception {
        CidrRange v4 = CidrRange.parse("172.16.0.0/12");
        assertThat(v4.isIpv4()).isTrue();
        assertThat(v4.matches(ip("172.16.0.1"))).isTrue();
        assertThat(v4.matches(ip("172.31.255.254"))).isTrue();
        assertThat(v4.matches(ip("172.32.0.1"))).isFalse();
        assertThat(v4.matches(ip("::ffff:172.20.1.5"))).isTrue();

        CidrRange single = CidrRange.parse("192.168.1.9");
        assertThat(single.prefixLength()).isEqualTo(32);
        assertThat(single.matches(ip("192.168.1.9"))).isTrue();
        assertThat(single.matches(ip("192.168.1.10"))).isFalse();

        CidrRange v6 = CidrRange.parse("fc00::/7");
        assertThat(v6.isIpv4()).isFalse();
        assertThat(v6.matches(ip("fd00::1"))).isTrue();
        assertThat(v6.matches(ip("2606:2800:220:1::1"))).isFalse();

        assertThatThrownBy(() -> CidrRange.parse("not-an-ip/24")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CidrRange.parse("10.0.0.1/33")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CidrRange.parse("0177.0.0.1/32")).isInstanceOf(IllegalArgumentException.class);
    }

    private static InetAddress ip(String literal) {
        byte[] bytes = CidrRange.parseIpLiteral(literal);
        assertThat(bytes).as("测试用 IP 字面量必须合法: %s", literal).isNotNull();
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
