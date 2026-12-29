package io.github.atengk.job.core.security;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Objects;

/**
 * 纯 JDK 17 的 IPv4 / IPv6 CIDR 网段匹配器，零 DNS 解析副作用并支持 IPv4-mapped IPv6 地址归一化。
 *
 * <p>用于防 SSRF 纵深护栏的默认拒绝网段、云元数据硬拒绝网段与显式 {@code allow-cidrs} 白名单匹配。
 * 对 {@code ::ffff:a.b.c.d} 形式的 IPv4-mapped IPv6 地址在匹配前自动解包为 4 字节 IPv4，
 * 防止攻击者借助 IPv6 映射写法绕过 IPv4 阻断规则。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class CidrRange {

    private static final int IPV4_BYTES = 4;
    private static final int IPV6_BYTES = 16;

    private final String original;
    private final byte[] networkBytes;
    private final int prefixLength;

    private CidrRange(String original, byte[] networkBytes, int prefixLength) {
        this.original = original;
        this.networkBytes = networkBytes;
        this.prefixLength = prefixLength;
    }

    /**
     * 解析 IPv4 / IPv6 CIDR 表达式或单 IP 字面量（不触发任何 DNS 查询）。
     *
     * <p>未显式指定前缀长度时，IPv4 默认按 {@code /32}、IPv6 默认按 {@code /128} 解析。</p>
     *
     * @param cidr CIDR 字符串（例如 {@code 10.0.0.0/8}、{@code 192.168.1.10}、{@code fc00::/7}）
     * @return 解析后的不可变 {@link CidrRange}
     * @throws IllegalArgumentException 表达式格式非法或前缀越界时抛出
     */
    public static CidrRange parse(String cidr) {
        if (cidr == null || cidr.isBlank()) {
            throw new IllegalArgumentException("CIDR 表达式不能为空");
        }
        String trimmed = cidr.trim();
        String ipPart;
        String prefixPart = null;
        int slash = trimmed.indexOf('/');
        if (slash >= 0) {
            if (trimmed.indexOf('/', slash + 1) >= 0) {
                throw new IllegalArgumentException("非法 CIDR 表达式（包含多个斜杠）: " + cidr);
            }
            ipPart = trimmed.substring(0, slash).trim();
            prefixPart = trimmed.substring(slash + 1).trim();
        } else {
            ipPart = trimmed;
        }

        // 兼容带方括号的 IPv6 写法（如 [fd00:ec2::254]/128）
        if (ipPart.startsWith("[") && ipPart.endsWith("]") && ipPart.length() > 2) {
            ipPart = ipPart.substring(1, ipPart.length() - 1);
        }

        byte[] parsedBytes = parseIpLiteral(ipPart);
        if (parsedBytes == null) {
            throw new IllegalArgumentException("非法 IP 字面量，无法解析为 CIDR: " + cidr);
        }

        int maxBits = parsedBytes.length * 8;
        int prefix;
        if (prefixPart == null) {
            prefix = maxBits;
        } else {
            if (prefixPart.isEmpty()) {
                throw new IllegalArgumentException("CIDR 前缀长度不能为空: " + cidr);
            }
            try {
                prefix = Integer.parseInt(prefixPart);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("CIDR 前缀长度必须为整数: " + cidr, ex);
            }
            if (prefix < 0 || prefix > maxBits) {
                throw new IllegalArgumentException("CIDR 前缀长度越界（允许 0.." + maxBits + "）: " + cidr);
            }
        }

        // 若 CIDR 本身是 IPv4-mapped IPv6（如 ::ffff:10.0.0.0/104），统一解包为等价 IPv4 网段
        if (parsedBytes.length == IPV6_BYTES && prefix >= 96 && isIpv4MappedPrefix(parsedBytes)) {
            byte[] v4 = Arrays.copyOfRange(parsedBytes, 12, 16);
            int v4Prefix = prefix - 96;
            applyMask(v4, v4Prefix);
            return new CidrRange(trimmed, v4, v4Prefix);
        }

        applyMask(parsedBytes, prefix);
        return new CidrRange(trimmed, parsedBytes, prefix);
    }

    /**
     * 判断给定 {@link InetAddress} 是否落入本 CIDR 网段内。
     *
     * @param address 待检测地址
     * @return 命中返回 {@code true}
     */
    public boolean matches(InetAddress address) {
        Objects.requireNonNull(address, "address 不能为空");
        return matchesCanonicalBytes(canonicalAddressBytes(address));
    }

    /**
     * 按已归一化的地址字节数组执行掩码匹配。
     *
     * @param candidateBytes 4 字节 IPv4 或 16 字节 IPv6 地址
     * @return 命中返回 {@code true}
     */
    boolean matchesCanonicalBytes(byte[] candidateBytes) {
        if (candidateBytes == null || candidateBytes.length != networkBytes.length) {
            return false;
        }
        int fullBytes = prefixLength / 8;
        int remainingBits = prefixLength % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (candidateBytes[i] != networkBytes[i]) {
                return false;
            }
        }
        if (remainingBits > 0) {
            int mask = (0xFF << (8 - remainingBits)) & 0xFF;
            return (candidateBytes[fullBytes] & mask) == (networkBytes[fullBytes] & mask);
        }
        return true;
    }

    /**
     * 获取原始 CIDR 文本表示。
     *
     * @return CIDR 字符串
     */
    public String original() {
        return original;
    }

    /**
     * 获取 CIDR 前缀位数（IPv4 为 0..32，IPv6 为 0..128）。
     *
     * @return 前缀位数
     */
    public int prefixLength() {
        return prefixLength;
    }

    /**
     * 是否为 IPv4 网段。
     *
     * @return IPv4 返回 {@code true}，IPv6 返回 {@code false}
     */
    public boolean isIpv4() {
        return networkBytes.length == IPV4_BYTES;
    }

    /**
     * 提取 {@link InetAddress} 的规范字节表示：将 {@code ::ffff:a.b.c.d} 统一解包为 4 字节 IPv4。
     *
     * @param address 原始地址
     * @return 4 字节（IPv4）或 16 字节（IPv6）
     */
    static byte[] canonicalAddressBytes(InetAddress address) {
        byte[] raw = address.getAddress();
        if (raw.length == IPV6_BYTES && isIpv4MappedPrefix(raw)) {
            return Arrays.copyOfRange(raw, 12, 16);
        }
        return raw;
    }

    /**
     * 检测 IPv6 地址是否使用了 NAT64 知名转换前缀（{@code 64:ff9b::/96}），
     * 若是则返回其末尾内嵌的 4 字节 IPv4 地址，供云元数据硬阻断二次校验。
     *
     * @param canonicalBytes 规范地址字节数组
     * @return 内嵌 4 字节 IPv4 地址，非 NAT64 前缀返回 {@code null}
     */
    static byte[] extractNat64EmbeddedIpv4(byte[] canonicalBytes) {
        if (canonicalBytes == null || canonicalBytes.length != IPV6_BYTES) {
            return null;
        }
        if (canonicalBytes[0] == 0x00 && canonicalBytes[1] == 0x64
                && canonicalBytes[2] == (byte) 0xff && canonicalBytes[3] == (byte) 0x9b) {
            for (int i = 4; i < 12; i++) {
                if (canonicalBytes[i] != 0) {
                    return null;
                }
            }
            return Arrays.copyOfRange(canonicalBytes, 12, 16);
        }
        return null;
    }

    /**
     * 将规范地址字节格式化为可读 IP 字符串，不触发反向 DNS 解析。
     *
     * @param canonicalBytes 4 字节或 16 字节地址
     * @return IP 文本
     */
    static String formatAddress(byte[] canonicalBytes) {
        try {
            return InetAddress.getByAddress(canonicalBytes).getHostAddress();
        } catch (UnknownHostException ex) {
            throw new IllegalStateException("非法 IP 字节长度: " + canonicalBytes.length, ex);
        }
    }

    /**
     * 纯字符串解析标准十进制点分 IPv4 或冒号分隔 IPv6 字面量，绝不触发 DNS 查询。
     *
     * @param literal 待解析 IP 字符串
     * @return 4 字节或 16 字节数组；非合法 IP 字面量时返回 {@code null}
     */
    static byte[] parseIpLiteral(String literal) {
        if (literal == null || literal.isEmpty()) {
            return null;
        }
        // 去除 IPv6 作用域后缀（如 fe80::1%eth0）
        int zoneIdx = literal.indexOf('%');
        String cleaned = zoneIdx >= 0 ? literal.substring(0, zoneIdx) : literal;
        if (cleaned.isEmpty()) {
            return null;
        }
        if (cleaned.indexOf(':') >= 0) {
            return parseIpv6Literal(cleaned);
        }
        return parseIpv4Literal(cleaned);
    }

    private static byte[] parseIpv4Literal(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != IPV4_BYTES) {
            return null;
        }
        byte[] bytes = new byte[IPV4_BYTES];
        for (int i = 0; i < IPV4_BYTES; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            // 拒绝前导零写法（避免与八进制歧义，如 0177.0.0.1）
            if (part.length() > 1 && part.charAt(0) == '0') {
                return null;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                value = value * 10 + (c - '0');
            }
            if (value > 255) {
                return null;
            }
            bytes[i] = (byte) value;
        }
        return bytes;
    }

    private static byte[] parseIpv6Literal(String text) {
        // 1. 拆分最多一处 "::" 零压缩片段
        int doubleColon = text.indexOf("::");
        if (doubleColon >= 0 && text.indexOf("::", doubleColon + 2) >= 0) {
            return null;
        }

        String headStr = doubleColon >= 0 ? text.substring(0, doubleColon) : text;
        String tailStr = doubleColon >= 0 ? text.substring(doubleColon + 2) : null;

        // 2. 处理尾部可能内嵌的 IPv4（例如 ::ffff:169.254.169.254）
        byte[] embeddedIpv4 = null;
        if (tailStr != null && tailStr.indexOf('.') >= 0) {
            int lastColon = tailStr.lastIndexOf(':');
            String v4Part = lastColon >= 0 ? tailStr.substring(lastColon + 1) : tailStr;
            embeddedIpv4 = parseIpv4Literal(v4Part);
            if (embeddedIpv4 == null) {
                return null;
            }
            tailStr = lastColon >= 0 ? tailStr.substring(0, lastColon) : "";
        } else if (tailStr == null && headStr.indexOf('.') >= 0) {
            int lastColon = headStr.lastIndexOf(':');
            if (lastColon < 0) {
                return null;
            }
            embeddedIpv4 = parseIpv4Literal(headStr.substring(lastColon + 1));
            if (embeddedIpv4 == null) {
                return null;
            }
            headStr = headStr.substring(0, lastColon);
        }

        int[] headGroups = parseHexGroups(headStr);
        int[] tailGroups = tailStr == null ? new int[0] : parseHexGroups(tailStr);
        if (headGroups == null || tailGroups == null) {
            return null;
        }

        int targetGroups = embeddedIpv4 != null ? 6 : 8;
        int totalExplicit = headGroups.length + tailGroups.length;
        if (doubleColon >= 0) {
            if (totalExplicit > targetGroups) {
                return null;
            }
        } else if (totalExplicit != targetGroups) {
            return null;
        }

        // 3. 拼装为 16 字节完整 IPv6
        byte[] result = new byte[IPV6_BYTES];
        int bytePos = 0;
        for (int group : headGroups) {
            result[bytePos++] = (byte) ((group >>> 8) & 0xFF);
            result[bytePos++] = (byte) (group & 0xFF);
        }
        int zeroGroups = targetGroups - totalExplicit;
        bytePos += zeroGroups * 2;
        for (int group : tailGroups) {
            result[bytePos++] = (byte) ((group >>> 8) & 0xFF);
            result[bytePos++] = (byte) (group & 0xFF);
        }
        if (embeddedIpv4 != null) {
            System.arraycopy(embeddedIpv4, 0, result, 12, IPV4_BYTES);
        }
        return result;
    }

    private static int[] parseHexGroups(String segment) {
        if (segment == null || segment.isEmpty()) {
            return new int[0];
        }
        String[] parts = segment.split(":", -1);
        int[] groups = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 4) {
                return null;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                int digit = Character.digit(part.charAt(j), 16);
                if (digit < 0) {
                    return null;
                }
                value = (value << 4) | digit;
            }
            groups[i] = value;
        }
        return groups;
    }

    private static boolean isIpv4MappedPrefix(byte[] ipv6Bytes) {
        for (int i = 0; i < 10; i++) {
            if (ipv6Bytes[i] != 0) {
                return false;
            }
        }
        return ipv6Bytes[10] == (byte) 0xFF && ipv6Bytes[11] == (byte) 0xFF;
    }

    private static void applyMask(byte[] bytes, int prefixLength) {
        int fullBytes = prefixLength / 8;
        int remainingBits = prefixLength % 8;
        if (fullBytes < bytes.length) {
            if (remainingBits > 0) {
                int mask = (0xFF << (8 - remainingBits)) & 0xFF;
                bytes[fullBytes] = (byte) (bytes[fullBytes] & mask);
                for (int i = fullBytes + 1; i < bytes.length; i++) {
                    bytes[i] = 0;
                }
            } else {
                for (int i = fullBytes; i < bytes.length; i++) {
                    bytes[i] = 0;
                }
            }
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof CidrRange other)) {
            return false;
        }
        return prefixLength == other.prefixLength && Arrays.equals(networkBytes, other.networkBytes);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(networkBytes) + prefixLength;
    }

    @Override
    public String toString() {
        return original;
    }
}
