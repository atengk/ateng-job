package io.github.atengk.job.plugin.log.es;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.LogSearchHit;
import io.github.atengk.job.core.model.LogSearchQuery;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link EsJsonCodec} 索引模板、{@code _bulk} NDJSON、部分失败响应解析与跨执行全文检索 DSL 单元测试。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class EsJsonCodecTest {

    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    @Test
    @SuppressWarnings("unchecked")
    void buildsCompatibleIndexTemplateAndBulkNdjsonAndParsesPartialBulkErrors() {
        EsLogStoreConfig config = EsLogStoreConfig.builder()
                .indexPrefix("job-logs")
                .numberOfShards(2)
                .numberOfReplicas(1)
                .build();

        String templateJson = EsJsonCodec.buildIndexTemplateJson(config);
        Map<String, Object> tpl = JSON.fromJson(templateJson, Map.class);
        assertThat(tpl.get("index_patterns")).isEqualTo(List.of("job-logs-*"));
        Map<String, Object> templateBody = (Map<String, Object>) tpl.get("template");
        Map<String, Object> mappings = (Map<String, Object>) templateBody.get("mappings");
        Map<String, Object> props = (Map<String, Object>) mappings.get("properties");
        assertThat(props).containsKeys("execution_id", "tenant_id", "definition_key", "worker_group",
                "attempt", "seq", "level", "logged_at", "message");

        ExecutionLogEntry e1 = new ExecutionLogEntry("exec-1", 1, 1L, "tenant-a", LogLevel.INFO, 1_700_000_000_000L, "hello\nworld");
        ExecutionLogEntry e2 = new ExecutionLogEntry("exec-1", 1, 2L, "tenant-a", LogLevel.ERROR, 1_700_000_001_000L, "timeout \"db\"");
        String ndjson = EsJsonCodec.encodeBulkNdjson(List.of(
                new EsJsonCodec.BulkDocument("job-logs-2023.11.14", "exec-1:1:1", e1, "order-sync", "orders"),
                new EsJsonCodec.BulkDocument("job-logs-2023.11.14", "exec-1:1:2", e2, "order-sync", "orders")
        ));
        String[] lines = ndjson.split("\n");
        assertThat(lines).hasSize(4);
        assertThat(ndjson).endsWith("\n");
        assertThat(lines[0]).contains("\"_index\":\"job-logs-2023.11.14\"").contains("\"_id\":\"exec-1:1:1\"");
        assertThat(lines[1]).contains("\"definition_key\":\"order-sync\"").contains("\"worker_group\":\"orders\"");

        String partialBulkResp = """
                {
                  "took": 4,
                  "errors": true,
                  "items": [
                    {"index": {"_id": "exec-1:1:1", "status": 201}},
                    {"index": {"_id": "exec-1:1:2", "status": 429, "error": {"type": "es_rejected_execution_exception"}}},
                    {"index": {"_id": "exec-1:1:3", "status": 400, "error": {"type": "mapper_parsing_exception"}}}
                  ]
                }
                """;
        EsJsonCodec.BulkResponseResult parsed = EsJsonCodec.parseBulkResponse(partialBulkResp, 3);
        assertThat(parsed.hasErrors()).isTrue();
        assertThat(parsed.retryableIndices()).containsExactly(1);
        assertThat(parsed.permanentFailedIndices()).containsExactly(2);
        assertThat(parsed.errorPreview()).contains("429");
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsCrossExecutionSearchDslAndParsesHits() {
        LogSearchQuery query = LogSearchQuery.builder()
                .tenantId("tenant-x")
                .keyword("connection timeout")
                .definitionKey("billing-settle")
                .allowedWorkerGroups(List.of("billing", "orders"))
                .level(LogLevel.ERROR)
                .fromMs(1000L)
                .toMs(5000L)
                .page(2)
                .size(20)
                .build();

        String dsl = EsJsonCodec.buildCrossExecutionSearchJson(query, Set.of("billing", "orders"));
        Map<String, Object> parsedDsl = JSON.fromJson(dsl, Map.class);
        assertThat(((Number) parsedDsl.get("from")).intValue()).isEqualTo(20);
        assertThat(((Number) parsedDsl.get("size")).intValue()).isEqualTo(20);
        assertThat(parsedDsl.get("track_total_hits")).isEqualTo(true);
        assertThat(dsl)
                .contains("\"tenant_id\":\"tenant-x\"")
                .contains("\"definition_key\":\"billing-settle\"")
                .contains("\"level\":\"ERROR\"")
                .contains("\"terms\":{\"worker_group\":[\"billing\",\"orders\"]}")
                .contains("\"gte\":1000")
                .contains("\"lte\":5000")
                .contains("\"query\":\"connection timeout\"")
                .contains("\"operator\":\"and\"");
        List<Map<String, Object>> sortClauses = (List<Map<String, Object>>) parsedDsl.get("sort");
        assertThat(sortClauses).hasSize(4);
        assertThat(sortClauses.get(3)).containsKey("execution_id");
        assertThat((Map<String, Object>) sortClauses.get(3).get("execution_id"))
                .containsEntry("order", "desc")
                .containsEntry("unmapped_type", "keyword");

        String searchResp = """
                {
                  "hits": {
                    "total": {"value": 42, "relation": "eq"},
                    "hits": [
                      {
                        "_source": {
                          "execution_id": "exec-99",
                          "tenant_id": "tenant-x",
                          "definition_key": "billing-settle",
                          "worker_group": "billing",
                          "attempt": 2,
                          "seq": 15,
                          "level": "ERROR",
                          "logged_at": 3000,
                          "message": "upstream connection timeout"
                        }
                      }
                    ]
                  }
                }
                """;
        PageResult<LogSearchHit> page = EsJsonCodec.parseCrossExecutionSearchResponse(searchResp, 2, 20);
        assertThat(page.total()).isEqualTo(42L);
        assertThat(page.page()).isEqualTo(2);
        assertThat(page.size()).isEqualTo(20);
        assertThat(page.items()).hasSize(1);
        LogSearchHit hit = page.items().get(0);
        assertThat(hit.executionId()).isEqualTo("exec-99");
        assertThat(hit.tenantId()).isEqualTo("tenant-x");
        assertThat(hit.definitionKey()).isEqualTo("billing-settle");
        assertThat(hit.workerGroup()).isEqualTo("billing");
        assertThat(hit.attempt()).isEqualTo(2);
        assertThat(hit.seq()).isEqualTo(15L);
        assertThat(hit.level()).isEqualTo(LogLevel.ERROR);
        assertThat(hit.loggedAt()).isEqualTo(3000L);
        assertThat(hit.message()).isEqualTo("upstream connection timeout");
    }

    @Test
    @SuppressWarnings("unchecked")
    void guardsNullLevelBlankTenantLargeSearchWindowMalformedBulkAndDeepJsonNesting() {
        // 1. maxSearchWindow > 10000 时模板自动同步 index.max_result_window
        EsLogStoreConfig largeWindowCfg = EsLogStoreConfig.builder()
                .indexPrefix("deep-logs")
                .maxSearchWindow(25_000)
                .build();
        Map<String, Object> tpl = JSON.fromJson(EsJsonCodec.buildIndexTemplateJson(largeWindowCfg), Map.class);
        Map<String, Object> settings = (Map<String, Object>) ((Map<String, Object>) tpl.get("template")).get("settings");
        assertThat(((Number) settings.get("max_result_window")).intValue()).isEqualTo(25_000);

        // 2. level == null 兜底 INFO，空白 tenantId 归一化为 default
        ExecutionLogEntry raw = new ExecutionLogEntry("exec-null", 1, 1L, "   ", null, 1_700_000_000_000L, "hello");
        String ndjson = EsJsonCodec.encodeBulkNdjson(List.of(
                new EsJsonCodec.BulkDocument("deep-logs-2023.11.14", "exec-null:1:1", raw, null, null)));
        assertThat(ndjson).contains("\"tenant_id\":\"default\"").contains("\"level\":\"INFO\"");

        // 3. 残缺 _bulk 错误响应：缺失 items 或含 error 但缺 status 均按可重试失败计，绝不误计成功
        EsJsonCodec.BulkResponseResult missingItems = EsJsonCodec.parseBulkResponse("{\"errors\":true}", 3);
        assertThat(missingItems.hasErrors()).isTrue();
        assertThat(missingItems.retryableIndices()).containsExactly(0, 1, 2);
        assertThat(missingItems.errorPreview()).contains("missing items");

        String longMsg = "x".repeat(800);
        String missingStatusResp = "{\"errors\":true,\"items\":["
                + "{\"index\":{\"error\":{\"reason\":\"" + longMsg + "\"}}}"
                + "]}";
        EsJsonCodec.BulkResponseResult missingStatus = EsJsonCodec.parseBulkResponse(missingStatusResp, 2);
        assertThat(missingStatus.retryableIndices()).containsExactly(0, 1);
        assertThat(missingStatus.errorPreview().length()).isLessThanOrEqualTo(515);

        // 4. 超过 MAX_JSON_DEPTH(64) 的恶意/异常深层嵌套 JSON 快速失败，阻断 StackOverflowError
        String deepJson = "{".repeat(70) + "}".repeat(70);
        assertThatThrownBy(() -> EsJsonCodec.parseBulkResponse(deepJson, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("嵌套深度");
    }
}
