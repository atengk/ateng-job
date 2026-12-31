package io.github.atengk.job.plugin.log.clickhouse;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.LogSearchHit;
import io.github.atengk.job.core.model.LogSearchQuery;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 纯 JDK 17 零第三方 SDK 的 ClickHouse DDL、{@code JSONEachRow} 与 {@code param_*} 参数化 SQL 编解码器。
 *
 * <p>核心安全与兼容约束：</p>
 * <ul>
 *   <li><strong>零 SQL 拼接注入</strong>：全部运行时用户输入均通过 ClickHouse 原生 HTTP 参数占位符
 *       （{@code {name:Type}} + URL {@code param_<name>}）传递，并对 {@code param_*} 做 TabSeparated 转义，
 *       彻底免疫引号、分号、注释符与反斜杠转义异常；</li>
 *   <li><strong>64 位整数兼容与防爆栈</strong>：兼容 ClickHouse 默认 {@code output_format_json_quote_64bit_integers=1}
 *       输出的引号整数，反序列化外部每行 JSON 前执行线性 O(n) 嵌套深度校验阻断 {@link StackOverflowError}；</li>
 *   <li><strong>零 Nullable 歧义</strong>：写入 {@code JSONEachRow} 时将可空列统一归一化为空串/默认值，
 *       解析命中结果时还原语义。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-31
 */
final class ClickHouseSqlCodec {

    static final String COL_TENANT_ID = "tenant_id";
    static final String COL_EXECUTION_ID = "execution_id";
    static final String COL_DEFINITION_KEY = "definition_key";
    static final String COL_WORKER_GROUP = "worker_group";
    static final String COL_ATTEMPT = "attempt";
    static final String COL_SEQ = "seq";
    static final String COL_LEVEL = "level";
    static final String COL_LOGGED_AT = "logged_at";
    static final String COL_MESSAGE = "message";

    static final int MAX_JSON_DEPTH = 64;
    private static final int MAX_KEYWORD_TOKENS = 16;
    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    private ClickHouseSqlCodec() {
    }

    /**
     * 待写入 ClickHouse {@code JSONEachRow} 的单条日志行。
     */
    record LogRow(
            ExecutionLogEntry entry,
            String definitionKey,
            String workerGroup
    ) {
    }

    /**
     * 参数化 SQL 语句及其待经由 HTTP {@code param_*} 绑定的参数表（键不含 {@code param_} 前缀）。
     */
    record ParameterizedSql(
            String sql,
            Map<String, String> params
    ) {
    }

    // =========================================================================
    // 1. 幂等 MergeTree 建表 DDL 与 INSERT 语句
    // =========================================================================

    static String buildCreateTableDdl(ClickHouseLogStoreConfig config) {
        StringBuilder ddl = new StringBuilder(512);
        ddl.append("CREATE TABLE IF NOT EXISTS ").append(config.qualifiedTable()).append(" (\n")
                .append("  `tenant_id` LowCardinality(String),\n")
                .append("  `execution_id` String,\n")
                .append("  `definition_key` LowCardinality(String),\n")
                .append("  `worker_group` LowCardinality(String),\n")
                .append("  `attempt` Int32,\n")
                .append("  `seq` Int64,\n")
                .append("  `level` LowCardinality(String),\n")
                .append("  `logged_at` Int64,\n")
                .append("  `logged_time` DateTime('UTC') MATERIALIZED toDateTime(intDiv(greatest(logged_at, 0), 1000), 'UTC'),\n")
                .append("  `message` String,\n")
                .append("  INDEX idx_execution_id (`execution_id`) TYPE bloom_filter(0.01) GRANULARITY 1,\n")
                .append("  INDEX idx_message (`message`) TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 4\n")
                .append(") ENGINE = MergeTree()\n");
        if (config.tenantPartitionBuckets() == 1) {
            ddl.append("PARTITION BY toYYYYMM(logged_time)\n");
        } else {
            ddl.append("PARTITION BY (toYYYYMM(logged_time), cityHash64(tenant_id) % ")
                    .append(config.tenantPartitionBuckets()).append(")\n");
        }
        ddl.append("ORDER BY (tenant_id, execution_id, attempt, seq)\n");
        if (config.ttlDays() > 0) {
            ddl.append("TTL logged_time + INTERVAL ").append(config.ttlDays()).append(" DAY DELETE\n");
        }
        ddl.append("SETTINGS index_granularity = 8192");
        return ddl.toString();
    }

    static String buildInsertQuery(ClickHouseLogStoreConfig config) {
        return "INSERT INTO " + config.qualifiedTable()
                + " (`tenant_id`, `execution_id`, `definition_key`, `worker_group`, "
                + "`attempt`, `seq`, `level`, `logged_at`, `message`) FORMAT JSONEachRow";
    }

    // =========================================================================
    // 2. JSONEachRow 批写编码
    // =========================================================================

    static String encodeInsertJsonEachRow(List<LogRow> rows) {
        StringBuilder sb = new StringBuilder(rows.size() * 224);
        for (LogRow row : rows) {
            ExecutionLogEntry entry = row.entry();
            Map<String, Object> record = new LinkedHashMap<>(9);
            String tenantId = (entry.tenantId() == null || entry.tenantId().isBlank())
                    ? TenantScope.DEFAULT_ID
                    : entry.tenantId();
            record.put(COL_TENANT_ID, tenantId);
            record.put(COL_EXECUTION_ID, entry.executionId());
            record.put(COL_DEFINITION_KEY, row.definitionKey() == null ? "" : row.definitionKey());
            record.put(COL_WORKER_GROUP, row.workerGroup() == null ? "" : row.workerGroup());
            record.put(COL_ATTEMPT, entry.attempt());
            record.put(COL_SEQ, entry.seq());
            record.put(COL_LEVEL, entry.level() == null ? LogLevel.INFO.name() : entry.level().name());
            record.put(COL_LOGGED_AT, Math.max(0L, entry.loggedAt()));
            record.put(COL_MESSAGE, entry.message() == null ? "" : entry.message());
            sb.append(JSON.toJson(record)).append('\n');
        }
        return sb.toString();
    }

    // =========================================================================
    // 3. 参数化查询 SQL 构造（query / tail / search / count）
    // =========================================================================

    static ParameterizedSql buildExecutionQuerySql(ClickHouseLogStoreConfig config,
                                                   String executionId,
                                                   int attempt,
                                                   long afterSeq,
                                                   int limit) {
        String sql = "SELECT execution_id, attempt, seq, tenant_id, level, logged_at, message FROM "
                + config.qualifiedTable()
                + " WHERE execution_id = {execution_id:String}"
                + " AND attempt = {attempt:Int32}"
                + " AND seq > {after_seq:Int64}"
                + " ORDER BY seq ASC"
                + " LIMIT {limit:UInt64}"
                + " FORMAT JSONEachRow";
        Map<String, String> params = new LinkedHashMap<>(4);
        params.put("execution_id", executionId);
        params.put("attempt", Integer.toString(attempt));
        params.put("after_seq", Long.toString(afterSeq));
        params.put("limit", Integer.toString(limit));
        return new ParameterizedSql(sql, Collections.unmodifiableMap(params));
    }

    static ParameterizedSql buildTailQuerySql(ClickHouseLogStoreConfig config,
                                              String executionId,
                                              int cursorAttempt,
                                              long cursorSeq,
                                              int limit) {
        String sql = "SELECT execution_id, attempt, seq, tenant_id, level, logged_at, message FROM "
                + config.qualifiedTable()
                + " WHERE execution_id = {execution_id:String}"
                + " AND (attempt > {cursor_attempt:Int32}"
                + " OR (attempt = {cursor_attempt:Int32} AND seq > {cursor_seq:Int64}))"
                + " ORDER BY attempt ASC, seq ASC"
                + " LIMIT {limit:UInt64}"
                + " FORMAT JSONEachRow";
        Map<String, String> params = new LinkedHashMap<>(4);
        params.put("execution_id", executionId);
        params.put("cursor_attempt", Integer.toString(cursorAttempt));
        params.put("cursor_seq", Long.toString(cursorSeq));
        params.put("limit", Integer.toString(limit));
        return new ParameterizedSql(sql, Collections.unmodifiableMap(params));
    }

    static ParameterizedSql buildCrossExecutionSearchSql(ClickHouseLogStoreConfig config,
                                                         LogSearchQuery query,
                                                         Set<String> effectiveWorkerGroups) {
        Map<String, String> params = new LinkedHashMap<>();
        String whereClause = buildCrossExecutionWhereClause(query, effectiveWorkerGroups, params);
        long offset = (long) (query.page() - 1) * query.size();
        params.put("limit", Integer.toString(query.size()));
        params.put("offset", Long.toString(offset));

        String sql = "SELECT execution_id, tenant_id, definition_key, worker_group, "
                + "attempt, seq, level, logged_at, message FROM "
                + config.qualifiedTable()
                + " WHERE " + whereClause
                + " ORDER BY logged_at DESC, attempt DESC, seq DESC, execution_id DESC"
                + " LIMIT 1 BY execution_id, attempt, seq"
                + " LIMIT {limit:UInt64} OFFSET {offset:UInt64}"
                + " FORMAT JSONEachRow";
        return new ParameterizedSql(sql, Collections.unmodifiableMap(params));
    }

    static ParameterizedSql buildCrossExecutionCountSql(ClickHouseLogStoreConfig config,
                                                        LogSearchQuery query,
                                                        Set<String> effectiveWorkerGroups) {
        Map<String, String> params = new LinkedHashMap<>();
        String whereClause = buildCrossExecutionWhereClause(query, effectiveWorkerGroups, params);
        String sql = "SELECT uniqExact(execution_id, attempt, seq) AS total FROM "
                + config.qualifiedTable()
                + " WHERE " + whereClause
                + " FORMAT JSONEachRow";
        return new ParameterizedSql(sql, Collections.unmodifiableMap(params));
    }

    private static String buildCrossExecutionWhereClause(LogSearchQuery query,
                                                         Set<String> effectiveWorkerGroups,
                                                         Map<String, String> params) {
        List<String> predicates = new ArrayList<>(8);
        predicates.add("tenant_id = {tenant_id:String}");
        params.put("tenant_id", query.tenantId());

        if (effectiveWorkerGroups != null) {
            if (effectiveWorkerGroups.isEmpty()) {
                // 防御性兜底：严禁构造非法 SQL `worker_group IN ()`
                predicates.add("1 = 0");
            } else if (effectiveWorkerGroups.size() == 1) {
                predicates.add("worker_group = {worker_group:String}");
                params.put("worker_group", effectiveWorkerGroups.iterator().next());
            } else {
                List<String> sortedGroups = effectiveWorkerGroups.stream().sorted().toList();
                StringBuilder inClause = new StringBuilder("worker_group IN (");
                for (int i = 0; i < sortedGroups.size(); i++) {
                    if (i > 0) {
                        inClause.append(", ");
                    }
                    String paramName = "wg_" + i;
                    inClause.append('{').append(paramName).append(":String}");
                    params.put(paramName, sortedGroups.get(i));
                }
                inClause.append(')');
                predicates.add(inClause.toString());
            }
        } else if (query.workerGroup() != null) {
            predicates.add("worker_group = {worker_group:String}");
            params.put("worker_group", query.workerGroup());
        }

        if (query.definitionKey() != null) {
            predicates.add("definition_key = {definition_key:String}");
            params.put("definition_key", query.definitionKey());
        }
        if (query.level() != null) {
            predicates.add("level = {level:String}");
            params.put("level", query.level().name());
        }
        if (query.fromMs() != null) {
            predicates.add("logged_at >= {from_ms:Int64}");
            params.put("from_ms", Long.toString(query.fromMs()));
        }
        if (query.toMs() != null) {
            predicates.add("logged_at <= {to_ms:Int64}");
            params.put("to_ms", Long.toString(query.toMs()));
        }
        if (query.keyword() != null) {
            List<String> tokens = splitKeywordTokens(query.keyword());
            for (int i = 0; i < tokens.size(); i++) {
                String paramName = "kw_" + i;
                predicates.add("positionCaseInsensitiveUTF8(message, {" + paramName + ":String}) > 0");
                params.put(paramName, tokens.get(i));
            }
        }
        return String.join(" AND ", predicates);
    }

    private static List<String> splitKeywordTokens(String keyword) {
        Set<String> unique = new LinkedHashSet<>();
        for (String part : keyword.trim().split("\\s+")) {
            if (!part.isEmpty()) {
                unique.add(part);
                if (unique.size() >= MAX_KEYWORD_TOKENS) {
                    break;
                }
            }
        }
        return List.copyOf(unique);
    }

    /**
     * 对 ClickHouse HTTP {@code param_<name>} 字符串参数值执行 TabSeparated 转义，
     * 防止参数中含反斜杠、换行符或制表符时触发服务端 {@code readEscapedString} 解析偏差或异常。
     */
    static String escapeHttpParamValue(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\0' -> out.append("\\0");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    // =========================================================================
    // 4. JSONEachRow 响应安全解析（含 64 位引号整数与 64 层深度护栏）
    // =========================================================================

    static List<ExecutionLogEntry> parseExecutionLogRows(String jsonEachRow) {
        List<Map<String, Object>> rows = parseJsonEachRowObjects(jsonEachRow);
        if (rows.isEmpty()) {
            return List.of();
        }
        List<ExecutionLogEntry> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            ParsedLogFields base = extractBaseLogFields(row);
            if (base == null) {
                continue;
            }
            result.add(new ExecutionLogEntry(
                    base.executionId(), base.attempt(), base.seq(),
                    base.tenantId(), base.level(), base.loggedAt(), base.message()));
        }
        return List.copyOf(result);
    }

    static List<LogSearchHit> parseSearchHitsRows(String jsonEachRow) {
        List<Map<String, Object>> rows = parseJsonEachRowObjects(jsonEachRow);
        if (rows.isEmpty()) {
            return List.of();
        }
        List<LogSearchHit> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            ParsedLogFields base = extractBaseLogFields(row);
            if (base == null) {
                continue;
            }
            String definitionKey = emptyToNull(asString(row.get(COL_DEFINITION_KEY)));
            String workerGroup = emptyToNull(asString(row.get(COL_WORKER_GROUP)));
            items.add(new LogSearchHit(
                    base.executionId(), base.tenantId(), definitionKey, workerGroup,
                    base.attempt(), base.seq(), base.level(), base.loggedAt(), base.message()
            ));
        }
        return List.copyOf(items);
    }

    static long parseCountResponse(String jsonEachRow) {
        if (jsonEachRow == null || jsonEachRow.isBlank()) {
            return 0L;
        }
        int start = 0;
        int len = jsonEachRow.length();
        while (start < len) {
            int nl = jsonEachRow.indexOf('\n', start);
            String line = (nl < 0 ? jsonEachRow.substring(start) : jsonEachRow.substring(start, nl)).trim();
            start = nl < 0 ? len : nl + 1;
            if (line.isEmpty()) {
                continue;
            }
            Map<String, Object> row = parseJsonObjectBounded(line);
            if (row == null) {
                return 0L;
            }
            Object rawTotal = row.get("total");
            if (rawTotal == null && !row.isEmpty()) {
                rawTotal = row.values().iterator().next();
            }
            return Math.max(0L, asLong(rawTotal, 0L));
        }
        return 0L;
    }

    private record ParsedLogFields(
            String executionId,
            int attempt,
            long seq,
            String tenantId,
            LogLevel level,
            long loggedAt,
            String message
    ) {
    }

    private static List<Map<String, Object>> parseJsonEachRowObjects(String jsonEachRow) {
        if (jsonEachRow == null || jsonEachRow.isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        int start = 0;
        int len = jsonEachRow.length();
        while (start < len) {
            int nl = jsonEachRow.indexOf('\n', start);
            String line = (nl < 0 ? jsonEachRow.substring(start) : jsonEachRow.substring(start, nl)).trim();
            start = nl < 0 ? len : nl + 1;
            if (line.isEmpty()) {
                continue;
            }
            Map<String, Object> row = parseJsonObjectBounded(line);
            if (row != null) {
                rows.add(row);
            }
        }
        return rows;
    }

    private static ParsedLogFields extractBaseLogFields(Map<String, Object> row) {
        String executionId = asString(row.get(COL_EXECUTION_ID));
        int attempt = asInt(row.get(COL_ATTEMPT), 0);
        long seq = asLong(row.get(COL_SEQ), 0L);
        if (executionId == null || executionId.isBlank() || attempt <= 0 || seq <= 0L) {
            return null;
        }
        String tenantId = asString(row.get(COL_TENANT_ID));
        if (tenantId == null || tenantId.isBlank()) {
            tenantId = TenantScope.DEFAULT_ID;
        }
        LogLevel level = parseLogLevel(asString(row.get(COL_LEVEL)));
        long loggedAt = asLong(row.get(COL_LOGGED_AT), 0L);
        String message = asString(row.get(COL_MESSAGE));
        return new ParsedLogFields(executionId, attempt, seq, tenantId, level, loggedAt, message == null ? "" : message);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonObjectBounded(String json) {
        validateMaxJsonDepth(json, MAX_JSON_DEPTH);
        return JSON.fromJson(json, Map.class);
    }

    /**
     * 在递归反序列化外部 ClickHouse HTTP 响应前线性校验 JSON 嵌套深度，杜绝恶意/异常深层嵌套触发 {@link StackOverflowError}。
     */
    static void validateMaxJsonDepth(String json, int maxDepth) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        int len = json.length();
        for (int i = 0; i < len; i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{' || c == '[') {
                depth++;
                if (depth > maxDepth) {
                    throw new IllegalArgumentException(
                            "ClickHouse 响应 JSON 嵌套深度超过安全上限 " + maxDepth);
                }
            } else if (c == '}' || c == ']') {
                if (depth > 0) {
                    depth--;
                }
            }
        }
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String emptyToNull(String value) {
        return (value == null || value.isBlank()) ? null : value;
    }

    private static int asInt(Object value, int fallback) {
        if (value instanceof Number num) {
            return num.intValue();
        }
        if (value instanceof String str && !str.isBlank()) {
            try {
                return Integer.parseInt(str.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static long asLong(Object value, long fallback) {
        if (value instanceof Number num) {
            return num.longValue();
        }
        if (value instanceof String str && !str.isBlank()) {
            try {
                return Long.parseLong(str.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static LogLevel parseLogLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return LogLevel.INFO;
        }
        try {
            return LogLevel.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return LogLevel.INFO;
        }
    }
}
