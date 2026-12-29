package io.github.atengk.job.plugin.log.s3;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * 纯 JDK 17 零第三方 SDK 的标准 AWS Signature Version 4（{@code AWS4-HMAC-SHA256}）请求签名器。
 *
 * <p>严格遵循 AWS SigV4 S3 签名规范：</p>
 * <ol>
 *   <li>支持 Path-Style 与 Virtual-Hosted-Style 寻址，按 RFC 3986 编码 URI 路径段与查询参数；</li>
 *   <li>支持空载荷与非空二进制载荷 SHA-256 摘要校验，以及可选 STS 临时安全令牌（{@code x-amz-security-token}）；</li>
 *   <li>全链路无状态、零 {@code synchronized}，天然线程安全且虚拟线程友好。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class AwsSigV4Signer {

    public static final String ALGORITHM = "AWS4-HMAC-SHA256";
    public static final String SERVICE_S3 = "s3";
    public static final String TERMINATOR = "aws4_request";
    public static final String EMPTY_PAYLOAD_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private static final DateTimeFormatter AMZ_DATE_FORMATTER =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP_FORMATTER =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();
    private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();

    private AwsSigV4Signer() {
    }

    /**
     * 待签名 S3 HTTP 请求描述。
     *
     * @param method        HTTP 方法（如 {@code GET}/{@code PUT}/{@code HEAD}/{@code DELETE}）
     * @param uri           目标请求 URI（其 {@code rawPath} 与 {@code rawQuery} 用于规范化计算）
     * @param region        目标区域（如 {@code us-east-1}）
     * @param accessKey     访问密钥 ID
     * @param secretKey     访问密钥秘钥
     * @param sessionToken  可选临时安全令牌（STS），可为空
     * @param extraHeaders  额外参与签名的请求头（如 {@code Content-Type}、{@code Content-Encoding}、{@code Range}）
     * @param payload       请求体字节数组，为空时按空载荷计算
     * @param timestamp     签名 UTC 时刻
     */
    public record SignRequest(
            String method,
            URI uri,
            String region,
            String accessKey,
            String secretKey,
            String sessionToken,
            Map<String, String> extraHeaders,
            byte[] payload,
            Instant timestamp
    ) {
    }

    /**
     * SigV4 签名结果（包含须附加到 {@code HttpRequest} 的请求头以及用于矢量校验的中间规范串）。
     *
     * @param authorization    {@code Authorization} 请求头完整值
     * @param amzDate          {@code x-amz-date} 请求头值（{@code yyyyMMdd'T'HHmmss'Z'}）
     * @param payloadSha256    {@code x-amz-content-sha256} 请求头值
     * @param signedHeaders    分号分隔的已签名请求头列表
     * @param canonicalRequest 规范请求串（用于单元测试矢量比对）
     * @param stringToSign     待签字符串（用于单元测试矢量比对）
     * @param signature        64 位小写十六进制签名摘要
     * @param requestHeaders   须直接设置到 JDK {@code HttpRequest} 的非受限请求头集合（不含受限 {@code Host}）
     */
    public record SignedResult(
            String authorization,
            String amzDate,
            String payloadSha256,
            String signedHeaders,
            String canonicalRequest,
            String stringToSign,
            String signature,
            Map<String, String> requestHeaders
    ) {
    }

    /**
     * 计算标准 AWS SigV4 签名结果。
     */
    public static SignedResult sign(SignRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        String method = requireCleanSingleLine(request.method(), "method").toUpperCase(Locale.ROOT);
        URI uri = Objects.requireNonNull(request.uri(), "uri 不能为空");
        String region = requireCleanSingleLine(request.region(), "region");
        String accessKey = requireCleanSingleLine(request.accessKey(), "accessKey");
        String secretKey = Objects.requireNonNull(request.secretKey(), "secretKey 不能为空");
        rejectControlChars(secretKey, "secretKey");
        Instant ts = request.timestamp() != null ? request.timestamp() : Instant.now();

        String amzDate = AMZ_DATE_FORMATTER.format(ts);
        String dateStamp = DATE_STAMP_FORMATTER.format(ts);
        String payloadSha256 = (request.payload() == null || request.payload().length == 0)
                ? EMPTY_PAYLOAD_SHA256
                : sha256Hex(request.payload());

        // 1. 组装规范请求头（key 小写 ASCII 排序，value trim 且合并连续空白，严格拒绝控制字符）
        TreeMap<String, String> canonicalHeaderMap = new TreeMap<>();
        canonicalHeaderMap.put("host", canonicalHost(uri));
        canonicalHeaderMap.put("x-amz-content-sha256", payloadSha256);
        canonicalHeaderMap.put("x-amz-date", amzDate);
        if (request.sessionToken() != null && !request.sessionToken().isBlank()) {
            rejectControlChars(request.sessionToken(), "sessionToken");
            canonicalHeaderMap.put("x-amz-security-token", normalizeHeaderValue(request.sessionToken()));
        }
        if (request.extraHeaders() != null) {
            for (Map.Entry<String, String> entry : request.extraHeaders().entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                rejectControlChars(entry.getKey(), "headerName");
                rejectControlChars(entry.getValue(), "headerValue");
                String lowerKey = entry.getKey().trim().toLowerCase(Locale.ROOT);
                if (lowerKey.isEmpty() || "authorization".equals(lowerKey)) {
                    continue;
                }
                canonicalHeaderMap.put(lowerKey, normalizeHeaderValue(entry.getValue()));
            }
        }

        StringBuilder canonicalHeaders = new StringBuilder(128);
        StringBuilder signedHeadersBuilder = new StringBuilder(64);
        boolean firstHeader = true;
        for (Map.Entry<String, String> entry : canonicalHeaderMap.entrySet()) {
            canonicalHeaders.append(entry.getKey()).append(':').append(entry.getValue()).append('\n');
            if (!firstHeader) {
                signedHeadersBuilder.append(';');
            }
            firstHeader = false;
            signedHeadersBuilder.append(entry.getKey());
        }
        String signedHeaders = signedHeadersBuilder.toString();

        // 2. 构造 Canonical Request
        String canonicalUri = canonicalUri(uri);
        String canonicalQuery = canonicalQueryString(uri.getRawQuery());
        String canonicalRequest = method + "\n"
                + canonicalUri + "\n"
                + canonicalQuery + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + payloadSha256;

        // 3. 构造 String to Sign
        String credentialScope = dateStamp + "/" + region + "/" + SERVICE_S3 + "/" + TERMINATOR;
        String stringToSign = ALGORITHM + "\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        // 4. 派生 4 级签名密钥并计算最终签名
        byte[] signingKey = deriveSigningKey(secretKey, dateStamp, region, SERVICE_S3);
        String signature = hexLower(hmacSha256(signingKey, stringToSign.getBytes(StandardCharsets.UTF_8)));

        String authorization = ALGORITHM
                + " Credential=" + accessKey + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;

        // 5. 组装可安全设置至 JDK HttpRequest 的头集合（排除受限 Host 头，JDK 按 URI 自动生成一致 Host）
        Map<String, String> headersToSend = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : canonicalHeaderMap.entrySet()) {
            if (!"host".equals(entry.getKey())) {
                headersToSend.put(entry.getKey(), entry.getValue());
            }
        }
        headersToSend.put("Authorization", authorization);

        return new SignedResult(
                authorization,
                amzDate,
                payloadSha256,
                signedHeaders,
                canonicalRequest,
                stringToSign,
                signature,
                Collections.unmodifiableMap(headersToSend)
        );
    }

    /**
     * 按 S3 SigV4 规范提取与 JDK {@code HttpClient} 一致的 {@code Host} 头值。
     */
    public static String canonicalHost(URI uri) {
        Objects.requireNonNull(uri, "uri 不能为空");
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException("待签名 S3 URI 缺少有效主机名: " + S3LogStoreConfig.maskUrl(uri.toString()));
        }
        String host = rawHost.toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port > 0 && !isDefaultPort(uri.getScheme(), port)) {
            return host + ":" + port;
        }
        return host;
    }

    /**
     * 将 URI 路径规范化为 SigV4 Canonical URI（空路径返回 {@code /}，保留 {@code /}，其他字符严格 RFC 3986 编码）。
     */
    public static String canonicalUri(URI uri) {
        String rawPath = uri.getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        // rawPath 已由 URI 编码；先逐段解码再按 AWS SigV4 规范重新编码，确保 %XX 大写且空格为 %20、特殊字符无歧义
        String[] segments = rawPath.split("/", -1);
        StringBuilder sb = new StringBuilder(rawPath.length() + 16);
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            if (!segments[i].isEmpty()) {
                sb.append(uriEncode(percentDecode(segments[i]), true));
            }
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    /**
     * 将原始查询串规范化为 AWS SigV4 Canonical Query String（先按编码后参数名升序，再按编码后参数值升序）。
     */
    public static String canonicalQueryString(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        List<String[]> pairs = new ArrayList<>();
        for (String part : rawQuery.split("&")) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            String rawKey = eq >= 0 ? part.substring(0, eq) : part;
            String rawVal = eq >= 0 ? part.substring(eq + 1) : "";
            pairs.add(new String[]{
                    uriEncode(percentDecode(rawKey), true),
                    uriEncode(percentDecode(rawVal), true)
            });
        }
        pairs.sort(Comparator.<String[], String>comparing(p -> p[0]).thenComparing(p -> p[1]));
        StringBuilder sb = new StringBuilder(rawQuery.length() + 16);
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append(pairs.get(i)[0]).append('=').append(pairs.get(i)[1]);
        }
        return sb.toString();
    }

    /**
     * 严格 RFC 3986 / AWS SigV4 URI 百分号编码（空格编为 {@code %20}，十六进制大写）。
     *
     * @param input       原始 UTF-8 字符串
     * @param encodeSlash 是否同时编码 {@code /}（编码单个路径段或查询参数时为 {@code true}，编码对象全路径时为 {@code false}）
     */
    public static String uriEncode(String input, boolean encodeSlash) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 16);
        for (byte b : bytes) {
            int ch = b & 0xFF;
            if ((ch >= 'A' && ch <= 'Z')
                    || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '-'
                    || ch == '_'
                    || ch == '.'
                    || ch == '~') {
                sb.append((char) ch);
            } else if (ch == '/' && !encodeSlash) {
                sb.append('/');
            } else {
                sb.append('%')
                        .append(HEX_UPPER[(ch >> 4) & 0x0F])
                        .append(HEX_UPPER[ch & 0x0F]);
            }
        }
        return sb.toString();
    }

    /**
     * 计算字节数组 SHA-256 小写十六进制摘要。
     */
    public static String sha256Hex(byte[] data) {
        if (data == null || data.length == 0) {
            return EMPTY_PAYLOAD_SHA256;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return hexLower(md.digest(data));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("JDK 缺少 SHA-256 算法", ex);
        }
    }

    private static byte[] deriveSigningKey(String secretKey, String dateStamp, String region, String service) {
        byte[] kSecret = ("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, dateStamp.getBytes(StandardCharsets.UTF_8));
        byte[] kRegion = hmacSha256(kDate, region.getBytes(StandardCharsets.UTF_8));
        byte[] kService = hmacSha256(kRegion, service.getBytes(StandardCharsets.UTF_8));
        return hmacSha256(kService, TERMINATOR.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("计算 HmacSHA256 失败", ex);
        }
    }

    private static String normalizeHeaderValue(String value) {
        String trimmed = value.trim();
        StringBuilder sb = new StringBuilder(trimmed.length());
        boolean inSpace = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == ' ' || c == '\t') {
                if (!inSpace) {
                    sb.append(' ');
                    inSpace = true;
                }
            } else {
                sb.append(c);
                inSpace = false;
            }
        }
        return sb.toString();
    }

    private static String requireCleanSingleLine(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空白");
        }
        rejectControlChars(value, name);
        return value.trim();
    }

    private static void rejectControlChars(String value, String name) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\t' && Character.isISOControl(c)) {
                throw new IllegalArgumentException(name + " 禁止包含控制字符或换行符");
            }
        }
    }

    private static String percentDecode(String encoded) {
        if (encoded.indexOf('%') < 0) {
            return encoded;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(encoded.length());
        int len = encoded.length();
        int i = 0;
        while (i < len) {
            char c = encoded.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = Character.digit(encoded.charAt(i + 1), 16);
                int lo = Character.digit(encoded.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 3;
                    continue;
                }
            }
            // 按完整 Unicode 码点提取转 UTF-8，确保 4 字节 Emoji/非 BMP 字符与多字节 UTF-8 零损坏零越界
            int codePoint = Character.codePointAt(encoded, i);
            int charCount = Character.charCount(codePoint);
            byte[] utf8 = encoded.substring(i, i + charCount).getBytes(StandardCharsets.UTF_8);
            out.write(utf8, 0, utf8.length);
            i += charCount;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static boolean isDefaultPort(String scheme, int port) {
        return ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
    }

    private static String hexLower(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            chars[i * 2] = HEX_LOWER[v >>> 4];
            chars[i * 2 + 1] = HEX_LOWER[v & 0x0F];
        }
        return new String(chars);
    }
}
