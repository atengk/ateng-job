package io.github.atengk.job.plugin.log.es;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.LogSearchHit;
import io.github.atengk.job.core.model.LogSearchQuery;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 纯 JDK 17 零第三方 JSON SDK 的 Elasticsearch 8/9 与 OpenSearch 2/3 协议编解码器。
 *
 * <p>复用内核 {@link DefaultJobJsonCodec} 构造 {@code _index_template}、{@code _bulk} NDJSON 与
 * {@code _search} DSL（含 {@code search_after} 游标分页与跨执行全文检索过滤条件），
 * 并以统一结构解析 ES 8/9 与 OpenSearch 2/3 响应。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
final class EsJsonCodec {

    static final String FIELD_EXECUTION_ID = "execution_id";
    static final String FIELD_TENANT_ID = "tenant_id";
    static final String FIELD_DEFINITION_KEY = "definition_key";
    static final String FIELD_WORKER_GROUP = "worker_group";
    static final String FIELD_ATTEMPT = "attempt";
    static final String FIELD_SEQ = "seq";
    static final String FIELD_LEVEL = "level";
    static final String FIELD_LOGGED_AT = "logged_at";
    static final String FIELD_MESSAGE = "message";

    static final int MAX_JSON_DEPTH = 64;
    private static final int MAX_ERROR_PREVIEW_CHARS = 512;
    private static final int DEFAULT_MAX_RESULT_WINDOW = 10_000;
    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    private EsJsonCodec() {
    }

    /**
     * 待写入 {@code _bulk} 的单条结构化日志文档。
     */
    record BulkDocument(
            String indexName,
            String documentId,
            ExecutionLogEntry entry,
            String definitionKey,
            String workerGroup
    ) {
    }

    /**
     * {@code _bulk} 响应逐条状态解析结果。
     */
    record BulkResponseResult(
            boolean hasErrors,
            List<Integer> retryableIndices,
            List<Integer> permanentFailedIndices,
            String errorPreview
    ) {
    }

    /**
     * 单执行游标分页响应解析结果。
     */
    record ExecutionLogSearchPage(
            List<ExecutionLogEntry> entries,
            Object[] lastSortValues
    ) {
    }

    // =========================================================================
    // 1. 幂等索引模板（ES 8/9 & OpenSearch 2/3 通用 modern _index_template）
    // =========================================================================

    static String buildIndexTemplateJson(EsLogStoreConfig config) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(FIELD_EXECUTION_ID, Map.of("type", "keyword"));
        properties.put(FIELD_TENANT_ID, Map.of("type", "keyword"));
        properties.put(FIELD_DEFINITION_KEY, Map.of("type", "keyword"));
        properties.put(FIELD_WORKER_GROUP, Map.of("type", "keyword"));
        properties.put(FIELD_ATTEMPT, Map.of("type", "integer"));
        properties.put(FIELD_SEQ, Map.of("type", "long"));
        properties.put(FIELD_LEVEL, Map.of("type", "keyword"));
        Map<String, Object> loggedAtMapping = new LinkedHashMap<>();
        loggedAtMapping.put("type", "date");
        loggedAtMapping.put("format", "epoch_millis||strict_date_optional_time");
        properties.put(FIELD_LOGGED_AT, loggedAtMapping);
        properties.put(FIELD_MESSAGE, Map.of("type", "text"));

        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("number_of_shards", config.numberOfShards());
        settings.put("number_of_replicas", config.numberOfReplicas());
        if (config.maxSearchWindow() > DEFAULT_MAX_RESULT_WINDOW) {
            settings.put("max_result_window", config.maxSearchWindow());
        }

        Map<String, Object> templateBody = new LinkedHashMap<>();
        templateBody.put("settings", settings);
        templateBody.put("mappings", Map.of("properties", properties));

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("index_patterns", config.templateIndexPatterns());
        root.put("priority", 200);
        root.put("template", templateBody);
        return JSON.toJson(root);
    }

    // =========================================================================
    // 2. _bulk NDJSON 编码与逐项响应解析
    // =========================================================================

    static String encodeBulkNdjson(List<BulkDocument> docs) {
        StringBuilder sb = new StringBuilder(docs.size() * 256);
        for (BulkDocument doc : docs) {
            Map<String, Object> actionMeta = new LinkedHashMap<>(2);
            actionMeta.put("_index", doc.indexName());
            actionMeta.put("_id", doc.documentId());
            sb.append(JSON.toJson(Map.of("index", actionMeta))).append('\n');

            ExecutionLogEntry entry = doc.entry();
            Map<String, Object> source = new LinkedHashMap<>(9);
            source.put(FIELD_EXECUTION_ID, entry.executionId());
            String normalizedTenantId = (entry.tenantId() == null || entry.tenantId().isBlank())
                    ? TenantScope.DEFAULT_ID
                    : entry.tenantId();
            source.put(FIELD_TENANT_ID, normalizedTenantId);
            if (doc.definitionKey() != null && !doc.definitionKey().isBlank()) {
                source.put(FIELD_DEFINITION_KEY, doc.definitionKey());
            }
            if (doc.workerGroup() != null && !doc.workerGroup().isBlank()) {
                source.put(FIELD_WORKER_GROUP, doc.workerGroup());
            }
            source.put(FIELD_ATTEMPT, entry.attempt());
            source.put(FIELD_SEQ, entry.seq());
            source.put(FIELD_LEVEL, entry.level() == null ? LogLevel.INFO.name() : entry.level().name());
            source.put(FIELD_LOGGED_AT, entry.loggedAt());
            source.put(FIELD_MESSAGE, entry.message() == null ? "" : entry.message());
            sb.append(JSON.toJson(source)).append('\n');
        }
        return sb.toString();
    }

    static BulkResponseResult parseBulkResponse(String responseJson, int expectedCount) {
        if (responseJson == null || responseJson.isBlank()) {
            return new BulkResponseResult(false, List.of(), List.of(), "");
        }
        Map<String, Object> root = parseJsonObjectBounded(responseJson);
        if (root == null) {
            return new BulkResponseResult(false, List.of(), List.of(), "");
        }
        boolean errors = Boolean.TRUE.equals(root.get("errors"));
        if (!errors) {
            return new BulkResponseResult(false, List.of(), List.of(), "");
        }
        List<Integer> retryable = new ArrayList<>();
        List<Integer> permanent = new ArrayList<>();
        String firstErrorPreview = "";
        int parsedItemsCount = 0;
        Object rawItems = root.get("items");
        if (rawItems instanceof List<?> items) {
            parsedItemsCount = Math.min(items.size(), expectedCount);
            for (int i = 0; i < parsedItemsCount; i++) {
                Object itemObj = items.get(i);
                if (!(itemObj instanceof Map<?, ?> itemMap)) {
                    retryable.add(i);
                    if (firstErrorPreview.isEmpty()) {
                        firstErrorPreview = "malformed bulk item at index " + i;
                    }
                    continue;
                }
                Object opObj = itemMap.get("index");
                if (opObj == null && !itemMap.isEmpty()) {
                    opObj = itemMap.values().iterator().next();
                }
                if (!(opObj instanceof Map<?, ?> opMap)) {
                    retryable.add(i);
                    if (firstErrorPreview.isEmpty()) {
                        firstErrorPreview = "malformed bulk op at index " + i;
                    }
                    continue;
                }
                boolean hasErrorField = opMap.get("error") != null;
                int status = asInt(opMap.get("status"), hasErrorField ? 500 : 200);
                if (status >= 200 && status < 300 && !hasErrorField) {
                    continue;
                }
                if (firstErrorPreview.isEmpty()) {
                    firstErrorPreview = truncatePreview(
                            "status=" + status + ", error=" + String.valueOf(opMap.get("error")));
                }
                if (status == 429 || status >= 500 || (status >= 200 && status < 300)) {
                    retryable.add(i);
                } else {
                    permanent.add(i);
                }
            }
        }
        // 响应声明 errors=true 但 items 缺失或长度不足时，缺失下标统一归入可重试失败，杜绝误算成功
        if (parsedItemsCount < expectedCount) {
            for (int i = parsedItemsCount; i < expectedCount; i++) {
                retryable.add(i);
            }
            if (firstErrorPreview.isEmpty()) {
                firstErrorPreview = "bulk response missing items: expected=" + expectedCount
                        + ", actual=" + parsedItemsCount;
            }
        }
        return new BulkResponseResult(true, List.copyOf(retryable), List.copyOf(permanent), firstErrorPreview);
    }

    // =========================================================================
    // 3. 单执行游标分页与实时 tail _search DSL 构造
    // =========================================================================

    static String buildExecutionQueryJson(String executionId,
                                          int attempt,
                                          long afterSeq,
                                          int size,
                                          Object[] searchAfter) {
        List<Object> filters = new ArrayList<>(3);
        filters.add(Map.of("term", Map.of(FIELD_EXECUTION_ID, executionId)));
        filters.add(Map.of("term", Map.of(FIELD_ATTEMPT, attempt)));
        if (searchAfter == null && afterSeq > 0L) {
            filters.add(Map.of("range", Map.of(FIELD_SEQ, Map.of("gt", afterSeq))));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", size);
        body.put("track_total_hits", false);
        body.put("query", Map.of("bool", Map.of("filter", filters)));
        body.put("sort", List.of(
                Map.of(FIELD_ATTEMPT, Map.of("order", "asc", "unmapped_type", "integer")),
                Map.of(FIELD_SEQ, Map.of("order", "asc", "unmapped_type", "long"))
        ));
        if (searchAfter != null && searchAfter.length == 2) {
            body.put("search_after", List.of(searchAfter[0], searchAfter[1]));
        } else if (afterSeq > 0L) {
            body.put("search_after", List.of(attempt, afterSeq));
        }
        return JSON.toJson(body);
    }

    static String buildTailQueryJson(String executionId,
                                     int afterAttempt,
                                     long afterSeq,
                                     int size) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", size);
        body.put("track_total_hits", false);
        body.put("query", Map.of("bool", Map.of(
                "filter", List.of(Map.of("term", Map.of(FIELD_EXECUTION_ID, executionId)))
        )));
        body.put("sort", List.of(
                Map.of(FIELD_ATTEMPT, Map.of("order", "asc", "unmapped_type", "integer")),
                Map.of(FIELD_SEQ, Map.of("order", "asc", "unmapped_type", "long"))
        ));
        if (afterAttempt > 0) {
            body.put("search_after", List.of(afterAttempt, Math.max(0L, afterSeq)));
        }
        return JSON.toJson(body);
    }

    // =========================================================================
    // 4. 跨执行全文检索 _search DSL 构造
    // =========================================================================

    static String buildCrossExecutionSearchJson(LogSearchQuery query, Set<String> effectiveWorkerGroups) {
        List<Object> filters = new ArrayList<>(6);
        filters.add(Map.of("term", Map.of(FIELD_TENANT_ID, query.tenantId())));

        if (effectiveWorkerGroups != null) {
            if (effectiveWorkerGroups.size() == 1) {
                filters.add(Map.of("term", Map.of(FIELD_WORKER_GROUP, effectiveWorkerGroups.iterator().next())));
            } else {
                // 排序生成稳定 terms 数组顺序，最大化 Elasticsearch/OpenSearch Filter Cache 命中率
                filters.add(Map.of("terms", Map.of(FIELD_WORKER_GROUP,
                        effectiveWorkerGroups.stream().sorted().toList())));
            }
        } else if (query.workerGroup() != null) {
            filters.add(Map.of("term", Map.of(FIELD_WORKER_GROUP, query.workerGroup())));
        }

        if (query.definitionKey() != null) {
            filters.add(Map.of("term", Map.of(FIELD_DEFINITION_KEY, query.definitionKey())));
        }
        if (query.level() != null) {
            filters.add(Map.of("term", Map.of(FIELD_LEVEL, query.level().name())));
        }
        if (query.fromMs() != null || query.toMs() != null) {
            Map<String, Object> range = new LinkedHashMap<>(2);
            if (query.fromMs() != null) {
                range.put("gte", query.fromMs());
            }
            if (query.toMs() != null) {
                range.put("lte", query.toMs());
            }
            filters.add(Map.of("range", Map.of(FIELD_LOGGED_AT, range)));
        }

        Map<String, Object> boolQuery = new LinkedHashMap<>(2);
        boolQuery.put("filter", filters);
        if (query.keyword() != null) {
            Map<String, Object> matchSpec = new LinkedHashMap<>(2);
            matchSpec.put("query", query.keyword());
            matchSpec.put("operator", "and");
            boolQuery.put("must", List.of(Map.of("match", Map.of(FIELD_MESSAGE, matchSpec))));
        }

        int from = (query.page() - 1) * query.size();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("from", from);
        body.put("size", query.size());
        body.put("track_total_hits", true);
        body.put("query", Map.of("bool", boolQuery));
        body.put("sort", List.of(
                Map.of(FIELD_LOGGED_AT, Map.of("order", "desc", "unmapped_type", "date")),
                Map.of(FIELD_ATTEMPT, Map.of("order", "desc", "unmapped_type", "integer")),
                Map.of(FIELD_SEQ, Map.of("order", "desc", "unmapped_type", "long")),
                Map.of(FIELD_EXECUTION_ID, Map.of("order", "desc", "unmapped_type", "keyword"))
        ));
        return JSON.toJson(body);
    }

    // =========================================================================
    // 5. _search 响应解析
    // =========================================================================

    static ExecutionLogSearchPage parseExecutionLogsResponse(String responseJson) {
        if (responseJson == null || responseJson.isBlank()) {
            return new ExecutionLogSearchPage(List.of(), null);
        }
        Map<String, Object> root = parseJsonObjectBounded(responseJson);
        List<?> hits = extractHitList(root);
        if (hits.isEmpty()) {
            return new ExecutionLogSearchPage(List.of(), null);
        }
        List<ExecutionLogEntry> entries = new ArrayList<>(hits.size());
        Object[] lastSort = null;
        for (Object hitObj : hits) {
            if (!(hitObj instanceof Map<?, ?> hitMap)) {
                continue;
            }
            if (hitMap.get("sort") instanceof List<?> sortList && sortList.size() >= 2) {
                lastSort = new Object[]{asInt(sortList.get(0), 1), asLong(sortList.get(1), 0L)};
            }
            if (!(hitMap.get("_source") instanceof Map<?, ?> source)) {
                continue;
            }
            String executionId = asString(source.get(FIELD_EXECUTION_ID));
            int attempt = asInt(source.get(FIELD_ATTEMPT), 0);
            long seq = asLong(source.get(FIELD_SEQ), 0L);
            if (executionId == null || executionId.isBlank() || attempt <= 0 || seq <= 0L) {
                continue;
            }
            String tenantId = asString(source.get(FIELD_TENANT_ID));
            if (tenantId == null || tenantId.isBlank()) {
                tenantId = TenantScope.DEFAULT_ID;
            }
            LogLevel level = parseLogLevel(asString(source.get(FIELD_LEVEL)));
            long loggedAt = asLong(source.get(FIELD_LOGGED_AT), 0L);
            String message = asString(source.get(FIELD_MESSAGE));
            entries.add(new ExecutionLogEntry(
                    executionId, attempt, seq, tenantId, level, loggedAt, message == null ? "" : message));
        }
        return new ExecutionLogSearchPage(List.copyOf(entries), lastSort);
    }

    static PageResult<LogSearchHit> parseCrossExecutionSearchResponse(String responseJson, int page, int size) {
        if (responseJson == null || responseJson.isBlank()) {
            return new PageResult<>(page, size, 0L, List.of());
        }
        Map<String, Object> root = parseJsonObjectBounded(responseJson);
        long total = extractTotalHits(root);
        List<?> hits = extractHitList(root);
        if (hits.isEmpty()) {
            return new PageResult<>(page, size, total, List.of());
        }
        List<LogSearchHit> items = new ArrayList<>(hits.size());
        for (Object hitObj : hits) {
            if (!(hitObj instanceof Map<?, ?> hitMap)) {
                continue;
            }
            if (!(hitMap.get("_source") instanceof Map<?, ?> source)) {
                continue;
            }
            String executionId = asString(source.get(FIELD_EXECUTION_ID));
            int attempt = asInt(source.get(FIELD_ATTEMPT), 0);
            long seq = asLong(source.get(FIELD_SEQ), 0L);
            if (executionId == null || executionId.isBlank() || attempt <= 0 || seq <= 0L) {
                continue;
            }
            String tenantId = asString(source.get(FIELD_TENANT_ID));
            if (tenantId == null || tenantId.isBlank()) {
                tenantId = TenantScope.DEFAULT_ID;
            }
            String definitionKey = emptyToNull(asString(source.get(FIELD_DEFINITION_KEY)));
            String workerGroup = emptyToNull(asString(source.get(FIELD_WORKER_GROUP)));
            LogLevel level = parseLogLevel(asString(source.get(FIELD_LEVEL)));
            long loggedAt = asLong(source.get(FIELD_LOGGED_AT), 0L);
            String message = asString(source.get(FIELD_MESSAGE));
            items.add(new LogSearchHit(
                    executionId, tenantId, definitionKey, workerGroup,
                    attempt, seq, level, loggedAt, message == null ? "" : message
            ));
        }
        return new PageResult<>(page, size, total, List.copyOf(items));
    }

    private static List<?> extractHitList(Map<String, Object> root) {
        if (root == null) {
            return List.of();
        }
        Object hitsObj = root.get("hits");
        if (hitsObj instanceof Map<?, ?> hitsMap && hitsMap.get("hits") instanceof List<?> list) {
            return list;
        }
        return List.of();
    }

    private static long extractTotalHits(Map<String, Object> root) {
        if (root == null) {
            return 0L;
        }
        Object hitsObj = root.get("hits");
        if (!(hitsObj instanceof Map<?, ?> hitsMap)) {
            return 0L;
        }
        Object totalObj = hitsMap.get("total");
        if (totalObj instanceof Number num) {
            return num.longValue();
        }
        if (totalObj instanceof Map<?, ?> totalMap) {
            return asLong(totalMap.get("value"), 0L);
        }
        return 0L;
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonObjectBounded(String json) {
        validateMaxJsonDepth(json, MAX_JSON_DEPTH);
        return JSON.fromJson(json, Map.class);
    }

    /**
     * 在递归反序列化外部 HTTP 响应前线性校验 JSON 嵌套深度，杜绝恶意/异常深层嵌套触发 {@link StackOverflowError}。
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
                            "ES/OpenSearch 响应 JSON 嵌套深度超过安全上限 " + maxDepth);
                }
            } else if (c == '}' || c == ']') {
                if (depth > 0) {
                    depth--;
                }
            }
        }
    }

    private static String truncatePreview(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        return text.length() <= MAX_ERROR_PREVIEW_CHARS
                ? text
                : text.substring(0, MAX_ERROR_PREVIEW_CHARS) + "...";
    }

    private static LogLevel parseLogLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return LogLevel.INFO;
        }
        try {
            return LogLevel.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return LogLevel.INFO;
        }
    }
}
