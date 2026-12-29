package io.github.atengk.job.plugin.log.s3;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.TenantScope;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 纯 JDK 17 零第三方依赖的 S3 冷日志 {@code .jsonl.gz} 流式编解码器。
 *
 * <p>每行承载一条紧凑 UTF-8 JSON 对象（天然兼容 {@code jq}/Athena/Spark 等离线分析工具）：
 * {@code {"executionId":"...","attempt":1,"seq":1,"tenantId":"default","level":"INFO","loggedAt":1798540800000,"message":"..."}}。
 * 流式解码期强制受限于 {@link #MAX_UNCOMPRESSED_BYTES} 防 GZIP 炸弹，并严格通过嵌套 {@code try-with-resources}
 * 释放 {@link GZIPInputStream} 原生 {@code Inflater} 资源。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class S3LogJsonlCodec {

    static final int MAX_UNCOMPRESSED_BYTES = 128 * 1024 * 1024;
    private static final int MAX_JSON_DEPTH = 32;

    private S3LogJsonlCodec() {
    }

    /**
     * 将同一 {@code (executionId, attempt)} 日志按 {@code seq ASC} 去重升序压缩为标准 UTF-8 {@code .jsonl.gz} 字节数组。
     */
    static byte[] encodeGzipJsonl(List<ExecutionLogEntry> entries) throws IOException {
        TreeMap<Long, ExecutionLogEntry> dedup = new TreeMap<>();
        if (entries != null) {
            for (ExecutionLogEntry entry : entries) {
                if (entry != null) {
                    dedup.putIfAbsent(entry.seq(), entry);
                }
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(256, dedup.size() * 64));
        try (GZIPOutputStream gzipOut = new GZIPOutputStream(baos)) {
            StringBuilder lineBuf = new StringBuilder(256);
            for (ExecutionLogEntry entry : dedup.values()) {
                lineBuf.setLength(0);
                appendEntryJsonLine(lineBuf, entry);
                gzipOut.write(lineBuf.toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        return baos.toByteArray();
    }

    /**
     * 从 GZIP 压缩 JSONL 流中按游标 {@code (attempt, afterSeq, limit)} 流式解压查询。
     *
     * <p>由于归档对象内部严格按 {@code seq ASC} 排列，满足连续 {@code limit} 条且无乱序时可提前停止解压以降低 CPU/内存开销。</p>
     */
    static List<ExecutionLogEntry> queryFromGzipStream(InputStream gzipStream,
                                                       String expectedExecutionId,
                                                       int expectedAttempt,
                                                       long afterSeq,
                                                       int limit) throws IOException {
        if (gzipStream == null || limit <= 0) {
            return List.of();
        }
        List<ExecutionLogEntry> result = new ArrayList<>(Math.min(limit, 512));
        long lastEmittedSeq = Long.MIN_VALUE;
        try (GZIPInputStream gis = new GZIPInputStream(gzipStream);
             BoundedInputStream bounded = new BoundedInputStream(gis, MAX_UNCOMPRESSED_BYTES);
             BufferedReader reader = new BufferedReader(new InputStreamReader(bounded, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                ExecutionLogEntry entry = parseJsonLine(line);
                if (entry == null) {
                    continue;
                }
                if (expectedExecutionId != null && !expectedExecutionId.equals(entry.executionId())) {
                    continue;
                }
                if (expectedAttempt > 0 && entry.attempt() != expectedAttempt) {
                    continue;
                }
                if (entry.seq() <= afterSeq || entry.seq() == lastEmittedSeq) {
                    continue;
                }
                result.add(entry);
                lastEmittedSeq = entry.seq();
                if (result.size() >= limit) {
                    break;
                }
            }
        }
        result.sort(Comparator.comparingLong(ExecutionLogEntry::seq));
        return result;
    }

    /**
     * 从 GZIP 压缩 JSONL 流中完整流式解压读取全部日志条目（用于多段归档或并发兜底幂等合并）。
     */
    static List<ExecutionLogEntry> readAllFromGzipStream(InputStream gzipStream) throws IOException {
        if (gzipStream == null) {
            return List.of();
        }
        List<ExecutionLogEntry> result = new ArrayList<>();
        try (GZIPInputStream gis = new GZIPInputStream(gzipStream);
             BoundedInputStream bounded = new BoundedInputStream(gis, MAX_UNCOMPRESSED_BYTES);
             BufferedReader reader = new BufferedReader(new InputStreamReader(bounded, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                ExecutionLogEntry entry = parseJsonLine(line);
                if (entry != null) {
                    result.add(entry);
                }
            }
        }
        return result;
    }

    static ExecutionLogEntry parseJsonLine(String line) {
        Object parsed = new JsonLineParser(line).parse();
        if (!(parsed instanceof Map<?, ?> map)) {
            return null;
        }
        String execId = asString(map.get("executionId"));
        if (execId == null || execId.isBlank()) {
            return null;
        }
        int attempt = (int) asLong(map.get("attempt"), 0L);
        long seq = asLong(map.get("seq"), 0L);
        if (attempt <= 0 || seq <= 0L) {
            return null;
        }
        String tenantId = asString(map.get("tenantId"));
        if (tenantId == null || tenantId.isBlank()) {
            tenantId = TenantScope.DEFAULT_ID;
        }
        LogLevel level = parseLogLevel(asString(map.get("level")));
        long loggedAt = asLong(map.get("loggedAt"), 0L);
        String message = map.get("message") == null ? "" : String.valueOf(map.get("message"));
        return new ExecutionLogEntry(execId, attempt, seq, tenantId, level, loggedAt, message);
    }

    private static void appendEntryJsonLine(StringBuilder sb, ExecutionLogEntry entry) {
        LogLevel safeLevel = entry.level() == null ? LogLevel.INFO : entry.level();
        String safeTenant = (entry.tenantId() == null || entry.tenantId().isBlank())
                ? TenantScope.DEFAULT_ID : entry.tenantId();
        sb.append("{\"executionId\":");
        appendJsonString(sb, entry.executionId());
        sb.append(",\"attempt\":").append(entry.attempt());
        sb.append(",\"seq\":").append(entry.seq());
        sb.append(",\"tenantId\":");
        appendJsonString(sb, safeTenant);
        sb.append(",\"level\":");
        appendJsonString(sb, safeLevel.name());
        sb.append(",\"loggedAt\":").append(entry.loggedAt());
        sb.append(",\"message\":");
        appendJsonString(sb, entry.message() == null ? "" : entry.message());
        sb.append("}\n");
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static long asLong(Object value, long fallback) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value == null) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static LogLevel parseLogLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return LogLevel.INFO;
        }
        try {
            return LogLevel.valueOf(raw.trim());
        } catch (IllegalArgumentException ex) {
            return LogLevel.INFO;
        }
    }

    /**
     * 解压字节有界流，防止恶意篡改的大压缩比对象触发堆内存溢出。
     */
    private static final class BoundedInputStream extends FilterInputStream {
        private final long maxBytes;
        private long readBytes;

        private BoundedInputStream(InputStream in, long maxBytes) {
            super(in);
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b != -1 && ++readBytes > maxBytes) {
                throw new IOException("S3 冷日志解压体积超过安全上限 " + maxBytes + " 字节");
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                readBytes += n;
                if (readBytes > maxBytes) {
                    throw new IOException("S3 冷日志解压体积超过安全上限 " + maxBytes + " 字节");
                }
            }
            return n;
        }
    }

    /**
     * 轻量纯 JDK RFC 8259 单行 JSON 解析器（内置递归深度护栏）。
     */
    private static final class JsonLineParser {
        private final String src;
        private final int len;
        private int pos;
        private int depth;

        private JsonLineParser(String src) {
            this.src = src;
            this.len = src.length();
        }

        Object parse() {
            Object val = parseValue();
            skipWhitespace();
            if (pos < len) {
                throw new IllegalArgumentException("JSON 行末尾存在非法多余字符，位置: " + pos);
            }
            return val;
        }

        private Object parseValue() {
            skipWhitespace();
            if (pos >= len) {
                throw new IllegalArgumentException("JSON 意外结束");
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber();
                    }
                    throw new IllegalArgumentException("非法 JSON 字符 '" + c + "'，位置: " + pos);
                }
            };
        }

        private Map<String, Object> parseObject() {
            if (++depth > MAX_JSON_DEPTH) {
                throw new IllegalArgumentException("JSON 嵌套深度超过安全上限 " + MAX_JSON_DEPTH);
            }
            try {
                pos++; // '{'
                Map<String, Object> map = new LinkedHashMap<>();
                skipWhitespace();
                if (pos < len && src.charAt(pos) == '}') {
                    pos++;
                    return map;
                }
                while (true) {
                    skipWhitespace();
                    if (pos >= len || src.charAt(pos) != '"') {
                        throw new IllegalArgumentException("JSON 对象键必须为字符串，位置: " + pos);
                    }
                    String key = parseString();
                    skipWhitespace();
                    if (pos >= len || src.charAt(pos) != ':') {
                        throw new IllegalArgumentException("JSON 对象缺少冒号，位置: " + pos);
                    }
                    pos++;
                    map.put(key, parseValue());
                    skipWhitespace();
                    if (pos >= len) {
                        throw new IllegalArgumentException("JSON 对象未闭合");
                    }
                    char next = src.charAt(pos);
                    if (next == '}') {
                        pos++;
                        return map;
                    }
                    if (next != ',') {
                        throw new IllegalArgumentException("JSON 对象缺少逗号或闭合括号，位置: " + pos);
                    }
                    pos++;
                }
            } finally {
                depth--;
            }
        }

        private List<Object> parseArray() {
            if (++depth > MAX_JSON_DEPTH) {
                throw new IllegalArgumentException("JSON 嵌套深度超过安全上限 " + MAX_JSON_DEPTH);
            }
            try {
                pos++; // '['
                List<Object> list = new ArrayList<>();
                skipWhitespace();
                if (pos < len && src.charAt(pos) == ']') {
                    pos++;
                    return list;
                }
                while (true) {
                    list.add(parseValue());
                    skipWhitespace();
                    if (pos >= len) {
                        throw new IllegalArgumentException("JSON 数组未闭合");
                    }
                    char next = src.charAt(pos);
                    if (next == ']') {
                        pos++;
                        return list;
                    }
                    if (next != ',') {
                        throw new IllegalArgumentException("JSON 数组缺少逗号或闭合括号，位置: " + pos);
                    }
                    pos++;
                }
            } finally {
                depth--;
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= len) {
                        throw new IllegalArgumentException("JSON 转义字符未结束");
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > len) {
                                throw new IllegalArgumentException("JSON Unicode 转义不完整");
                            }
                            int code = 0;
                            for (int k = 0; k < 4; k++) {
                                int digit = Character.digit(src.charAt(pos + k), 16);
                                if (digit < 0) {
                                    throw new IllegalArgumentException("非法 JSON Unicode 转义十六进制字符");
                                }
                                code = (code << 4) | digit;
                            }
                            sb.append((char) code);
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("非法 JSON 转义符: \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("JSON 字符串未闭合");
        }

        private Object parseLiteral(String expected, Object value) {
            if (!src.startsWith(expected, pos)) {
                throw new IllegalArgumentException("非法 JSON 字面量，位置: " + pos);
            }
            pos += expected.length();
            return value;
        }

        private Number parseNumber() {
            int start = pos;
            boolean isFloat = false;
            if (src.charAt(pos) == '-') {
                pos++;
            }
            while (pos < len) {
                char c = src.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    isFloat = true;
                    pos++;
                } else {
                    break;
                }
            }
            String token = src.substring(start, pos);
            if (isFloat) {
                return Double.parseDouble(token);
            }
            try {
                return Long.parseLong(token);
            } catch (NumberFormatException ex) {
                return Double.parseDouble(token);
            }
        }

        private void skipWhitespace() {
            while (pos < len) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }
}
