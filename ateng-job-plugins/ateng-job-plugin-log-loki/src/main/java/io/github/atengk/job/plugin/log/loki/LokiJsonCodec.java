package io.github.atengk.job.plugin.log.loki;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.TenantScope;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 纯 JDK 17 零第三方依赖的 Grafana Loki 3.0+ JSON 协议编解码器与 LogQL 构造器。
 *
 * <p>严格遵循 Loki 3.0+ Structured Metadata 规范：
 * <ul>
 *   <li>Push 载荷按低基数 {@code (service, tenant_id, worker_group)} 分组构建 {@code streams}；</li>
 *   <li>每条日志以三元组 {@code ["<tsNs>", "<line>", {"execution_id":"...","attempt":"...","seq":"...","level":"...","logged_at_ms":"..."}]} 写入，
 *       同流内纳秒时间戳严格单调递增，避免同毫秒日志碰撞或被 Loki 乱序拒收；</li>
 *   <li>QueryRange 与 Tail WebSocket 解析双向兼容 Loki 3.x 将 Structured Metadata 合并到 {@code stream} 对象
 *       或保留于 {@code values[i][2]} 的两种返回格式；</li>
 *   <li>LogQL 构造对全部外部字符串执行严格转义，杜绝 LogQL 注入。</li>
 * </ul>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class LokiJsonCodec {

    static final String LABEL_SERVICE = "service";
    static final String LABEL_TENANT_ID = "tenant_id";
    static final String LABEL_WORKER_GROUP = "worker_group";

    static final String META_EXECUTION_ID = "execution_id";
    static final String META_ATTEMPT = "attempt";
    static final String META_SEQ = "seq";
    static final String META_LEVEL = "level";
    static final String META_LOGGED_AT_MS = "logged_at_ms";
    private static final int MAX_JSON_DEPTH = 64;

    private LokiJsonCodec() {
    }

    /**
     * 单条待推送到 Loki 的结构化日志项（已绑定低基数 {@code workerGroup}）。
     */
    record PushItem(ExecutionLogEntry entry, String workerGroup) {
    }

    /**
     * 编码后的 Push JSON 及各低基数流本次生成的最高纳秒时间戳水位（用于跨批次单调推进）。
     */
    record EncodedPushPayload(String json, Map<String, Long> streamMaxTsNs) {
    }

    /**
     * Loki {@code query_range} 或 {@code tail} 解析结果快照。
     *
     * @param entries       成功还原的结构化执行日志列表
     * @param rawEntryCount 响应中包含的原始日志行数（用于判断是否触发 Loki {@code limit} 截断需继续翻页）
     * @param maxTsNs       本次响应观测到的最大纳秒时间戳（无条目时为 {@code 0L}）
     */
    record ParsedLokiBatch(List<ExecutionLogEntry> entries, int rawEntryCount, long maxTsNs) {
    }

    private record StreamKey(String tenantId, String workerGroup) {
    }

    private record TimestampedItem(long tsNs, ExecutionLogEntry entry) {
    }

    // =========================================================================
    // 1. Push JSON 编码（Loki 3.0+ Structured Metadata 三元组格式）
    // =========================================================================

    /**
     * 将待推送日志按低基数 {@code (tenant_id, worker_group)} 聚合编码为 Loki 3.0+ Push JSON。
     */
    static String encodePushPayload(String serviceLabel,
                                    String defaultWorkerGroup,
                                    List<PushItem> items) {
        return encodePushPayloadWithWatermarks(serviceLabel, defaultWorkerGroup, items, Map.of()).json();
    }

    /**
     * 结合各低基数流历史最高纳秒时间戳水位编码 Loki 3.0+ Push JSON，保障跨批次严格单调递增。
     */
    static EncodedPushPayload encodePushPayloadWithWatermarks(String serviceLabel,
                                                              String defaultWorkerGroup,
                                                              List<PushItem> items,
                                                              Map<String, Long> streamLastTsWatermarks) {
        Objects.requireNonNull(items, "items 不能为空");
        Map<StreamKey, List<ExecutionLogEntry>> grouped = new LinkedHashMap<>();
        for (PushItem item : items) {
            ExecutionLogEntry entry = item.entry();
            String tenant = LokiLogStoreConfig.sanitizeRuntimeLabelValue(entry.tenantId(), TenantScope.DEFAULT_ID);
            String workerGroup = LokiLogStoreConfig.sanitizeRuntimeLabelValue(item.workerGroup(), defaultWorkerGroup);
            grouped.computeIfAbsent(new StreamKey(tenant, workerGroup), ignored -> new ArrayList<>()).add(entry);
        }

        Map<String, Long> newWatermarks = new LinkedHashMap<>(grouped.size());
        StringBuilder sb = new StringBuilder(Math.max(128, items.size() * 192));
        sb.append("{\"streams\":[");
        boolean firstStream = true;
        for (Map.Entry<StreamKey, List<ExecutionLogEntry>> streamEntry : grouped.entrySet()) {
            if (!firstStream) {
                sb.append(',');
            }
            firstStream = false;

            StreamKey key = streamEntry.getKey();
            String streamId = streamKeyId(key.tenantId(), key.workerGroup());
            long floorTsNs = streamLastTsWatermarks == null ? 0L : streamLastTsWatermarks.getOrDefault(streamId, 0L);
            List<ExecutionLogEntry> streamItems = streamEntry.getValue();
            List<TimestampedItem> ordered = assignMonotonicTimestamps(streamItems, floorTsNs);
            if (!ordered.isEmpty()) {
                newWatermarks.put(streamId, ordered.get(ordered.size() - 1).tsNs());
            }

            sb.append("{\"stream\":{");
            appendJsonField(sb, LABEL_SERVICE, serviceLabel, true);
            appendJsonField(sb, LABEL_TENANT_ID, key.tenantId(), false);
            appendJsonField(sb, LABEL_WORKER_GROUP, key.workerGroup(), false);
            sb.append("},\"values\":[");

            for (int i = 0; i < ordered.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                TimestampedItem tsItem = ordered.get(i);
                ExecutionLogEntry entry = tsItem.entry();
                LogLevel safeLevel = entry.level() == null ? LogLevel.INFO : entry.level();
                sb.append('[');
                appendJsonString(sb, Long.toString(tsItem.tsNs()));
                sb.append(',');
                appendJsonString(sb, entry.message() == null ? "" : entry.message());
                sb.append(",{");
                appendJsonField(sb, META_EXECUTION_ID, entry.executionId(), true);
                appendJsonField(sb, META_ATTEMPT, Integer.toString(entry.attempt()), false);
                appendJsonField(sb, META_SEQ, Long.toString(entry.seq()), false);
                appendJsonField(sb, META_LEVEL, safeLevel.name(), false);
                appendJsonField(sb, META_LOGGED_AT_MS, Long.toString(entry.loggedAt()), false);
                sb.append("}]");
            }
            sb.append("]}");
        }
        sb.append("]}");
        return new EncodedPushPayload(sb.toString(), newWatermarks);
    }

    static String streamKeyId(String tenantId, String workerGroup) {
        return tenantId + '\u0000' + workerGroup;
    }

    /**
     * 为同一条低基数流中的日志分配严格单调递增的纳秒时间戳：
     * 先按 {@code (loggedAt, attempt, seq)} 稳定排序，再结合跨批次流高水位 {@code floorTsNs}
     * 与 {@code loggedAt * 1_000_000 + (seq % 1_000_000)} 确保严格递增且无碰撞。
     */
    private static List<TimestampedItem> assignMonotonicTimestamps(List<ExecutionLogEntry> entries, long floorTsNs) {
        List<ExecutionLogEntry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparingLong(ExecutionLogEntry::loggedAt)
                .thenComparingInt(ExecutionLogEntry::attempt)
                .thenComparingLong(ExecutionLogEntry::seq));

        List<TimestampedItem> result = new ArrayList<>(sorted.size());
        long lastTsNs = Math.max(0L, floorTsNs);
        for (ExecutionLogEntry entry : sorted) {
            long baseMs = Math.max(0L, entry.loggedAt());
            long baseNs = baseMs * 1_000_000L + Math.floorMod(entry.seq(), 1_000_000L);
            long monotonicNs = Math.max(baseNs, lastTsNs + 1L);
            lastTsNs = monotonicNs;
            result.add(new TimestampedItem(monotonicNs, entry));
        }
        return result;
    }

    // =========================================================================
    // 2. LogQL 查询构造（低基数选择器 + Structured Metadata 过滤 + 防注入转义）
    // =========================================================================

    /**
     * 构造 Loki 3.0+ LogQL 查询表达式。
     *
     * @param serviceLabel 低基数 {@code service} 标签值
     * @param tenantId     可选低基数 {@code tenant_id} 精确过滤（为空时不限制）
     * @param workerGroup  可选低基数 {@code worker_group} 精确过滤（为空时不限制）
     * @param executionId  目标执行实例 ID（置于 Structured Metadata 管道过滤）
     * @param attempt      可选尝试序号（{@code > 0} 时追加 {@code | attempt = "<n>"} 过滤）
     * @return 安全转义后的 LogQL 字符串
     */
    static String buildLogQl(String serviceLabel,
                             String tenantId,
                             String workerGroup,
                             String executionId,
                             int attempt) {
        StringBuilder sb = new StringBuilder(160);
        sb.append('{').append(LABEL_SERVICE).append('=');
        appendLogQlQuoted(sb, serviceLabel);
        if (tenantId != null && !tenantId.isBlank()) {
            sb.append(", ").append(LABEL_TENANT_ID).append('=');
            appendLogQlQuoted(sb, tenantId.trim());
        }
        if (workerGroup != null && !workerGroup.isBlank()) {
            sb.append(", ").append(LABEL_WORKER_GROUP).append('=');
            appendLogQlQuoted(sb, workerGroup.trim());
        }
        sb.append("} | ").append(META_EXECUTION_ID).append(" = ");
        appendLogQlQuoted(sb, executionId);
        if (attempt > 0) {
            sb.append(" | ").append(META_ATTEMPT).append(" = ");
            appendLogQlQuoted(sb, Integer.toString(attempt));
        }
        return sb.toString();
    }

    private static void appendLogQlQuoted(StringBuilder sb, String raw) {
        sb.append('"');
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (!Character.isISOControl(c)) {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // =========================================================================
    // 3. QueryRange 与 WebSocket Tail 响应解析
    // =========================================================================

    /**
     * 解析 Loki {@code /loki/api/v1/query_range} 响应 JSON。
     */
    static ParsedLokiBatch parseQueryRangeResponse(String json, String fallbackExecutionId) {
        if (json == null || json.isBlank()) {
            return new ParsedLokiBatch(List.of(), 0, 0L);
        }
        Object rootObj = new JsonParser(json).parse();
        if (!(rootObj instanceof Map<?, ?> root)) {
            throw new IllegalArgumentException("Loki query_range 响应不是合法 JSON 对象");
        }
        Object status = root.get("status");
        if (status != null && !"success".equals(String.valueOf(status))) {
            throw new IllegalStateException("Loki query_range 返回非成功状态: " + status
                    + ", error=" + root.get("error"));
        }
        Object dataObj = root.get("data");
        if (!(dataObj instanceof Map<?, ?> data)) {
            return new ParsedLokiBatch(List.of(), 0, 0L);
        }
        Object resultObj = data.get("result");
        return parseStreamsArray(resultObj, fallbackExecutionId);
    }

    /**
     * 解析 Loki {@code /loki/api/v1/tail} WebSocket 推送帧 JSON（结构 {@code {"streams":[...]}}）。
     */
    static ParsedLokiBatch parseTailMessage(String json, String fallbackExecutionId) {
        if (json == null || json.isBlank()) {
            return new ParsedLokiBatch(List.of(), 0, 0L);
        }
        Object rootObj = new JsonParser(json).parse();
        if (!(rootObj instanceof Map<?, ?> root)) {
            return new ParsedLokiBatch(List.of(), 0, 0L);
        }
        return parseStreamsArray(root.get("streams"), fallbackExecutionId);
    }

    private static ParsedLokiBatch parseStreamsArray(Object streamsObj, String fallbackExecutionId) {
        if (!(streamsObj instanceof List<?> streams) || streams.isEmpty()) {
            return new ParsedLokiBatch(List.of(), 0, 0L);
        }
        List<ExecutionLogEntry> entries = new ArrayList<>();
        int rawCount = 0;
        long maxTsNs = 0L;

        for (Object streamItem : streams) {
            if (!(streamItem instanceof Map<?, ?> streamMap)) {
                continue;
            }
            Map<String, String> labels = toStringMap(streamMap.get("stream"));
            Object valuesObj = streamMap.get("values");
            if (!(valuesObj instanceof List<?> values)) {
                continue;
            }
            for (Object rowObj : values) {
                if (!(rowObj instanceof List<?> row) || row.size() < 2) {
                    continue;
                }
                rawCount++;
                long tsNs = parseLongOrDefault(asString(row.get(0)), 0L);
                if (tsNs > maxTsNs) {
                    maxTsNs = tsNs;
                }
                String message = row.get(1) == null ? "" : String.valueOf(row.get(1));
                // 兼容 Structured Metadata 在第 3 元素对象中或由 Loki 合并进 stream 标签对象中两种形式
                Map<String, String> metadata = row.size() >= 3 ? toStringMap(row.get(2)) : Map.of();

                String execId = firstNonBlank(metadata.get(META_EXECUTION_ID), labels.get(META_EXECUTION_ID), fallbackExecutionId);
                int attempt = (int) parseLongOrDefault(
                        firstNonBlank(metadata.get(META_ATTEMPT), labels.get(META_ATTEMPT), null), 0L);
                long seq = parseLongOrDefault(
                        firstNonBlank(metadata.get(META_SEQ), labels.get(META_SEQ), null), 0L);
                if (execId == null || execId.isBlank() || attempt <= 0 || seq <= 0L) {
                    continue;
                }
                String tenantId = firstNonBlank(labels.get(LABEL_TENANT_ID), metadata.get(LABEL_TENANT_ID), TenantScope.DEFAULT_ID);
                LogLevel level = parseLogLevel(firstNonBlank(metadata.get(META_LEVEL), labels.get(META_LEVEL), "INFO"));
                long loggedAtMs = parseLongOrDefault(
                        firstNonBlank(metadata.get(META_LOGGED_AT_MS), labels.get(META_LOGGED_AT_MS), null),
                        tsNs > 0L ? tsNs / 1_000_000L : 0L);

                entries.add(new ExecutionLogEntry(execId, attempt, seq, tenantId, level, loggedAtMs, message));
            }
        }
        return new ParsedLokiBatch(entries, rawCount, maxTsNs);
    }

    private static Map<String, String> toStringMap(Object obj) {
        if (!(obj instanceof Map<?, ?> raw) || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>(raw.size());
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                map.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
        }
        return map;
    }

    private static String firstNonBlank(String a, String b, String fallback) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        return fallback;
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static long parseLongOrDefault(String value, long fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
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

    // =========================================================================
    // 4. 零依赖 JSON 字符串编码与 RFC 8259 递归下降解析器
    // =========================================================================

    private static void appendJsonField(StringBuilder sb, String key, String value, boolean first) {
        if (!first) {
            sb.append(',');
        }
        appendJsonString(sb, key);
        sb.append(':');
        appendJsonString(sb, value == null ? "" : value);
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
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static final class JsonParser {
        private final String src;
        private final int len;
        private int pos;
        private int depth;

        private JsonParser(String src) {
            this.src = src;
            this.len = src.length();
        }

        Object parse() {
            Object value = parseValue();
            skipWhitespace();
            if (pos < len) {
                throw new IllegalArgumentException("JSON 末尾存在非法多余字符，位置: " + pos);
            }
            return value;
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
                pos++; // skip '{'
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
                    Object val = parseValue();
                    map.put(key, val);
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
                pos++; // skip '['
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
            pos++; // skip '"'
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
                            int code = Integer.parseInt(src.substring(pos, pos + 4), 16);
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
