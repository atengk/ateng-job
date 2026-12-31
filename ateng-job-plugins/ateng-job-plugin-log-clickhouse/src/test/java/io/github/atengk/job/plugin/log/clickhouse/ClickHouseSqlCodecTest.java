package io.github.atengk.job.plugin.log.clickhouse;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.LogSearchHit;
import io.github.atengk.job.core.model.LogSearchQuery;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ClickHouseSqlCodec} 建表 DDL、{@code JSONEachRow} 编解码、{@code param_*} 参数化防 SQL 注入
 * 与深层嵌套 JSON 防护单元测试。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class ClickHouseSqlCodecTest {

    @Test
    void buildsIdempotentMergeTreeDdlWithTenantTimePartitionOrderingAndOptionalTtl() {
        ClickHouseLogStoreConfig config = ClickHouseLogStoreConfig.builder()
                .database("ateng_logs")
                .table("job_logs")
                .ttlDays(45)
                .tenantPartitionBuckets(16)
                .build();

        String ddl = ClickHouseSqlCodec.buildCreateTableDdl(config);
        assertThat(ddl)
                .contains("CREATE TABLE IF NOT EXISTS `ateng_logs`.`job_logs`")
                .contains("ENGINE = MergeTree()")
                .contains("PARTITION BY (toYYYYMM(logged_time), cityHash64(tenant_id) % 16)")
                .contains("ORDER BY (tenant_id, execution_id, attempt, seq)")
                .contains("TTL logged_time + INTERVAL 45 DAY DELETE")
                .contains("TYPE bloom_filter");

        ClickHouseLogStoreConfig noTtl = ClickHouseLogStoreConfig.builder()
                .ttlDays(0)
                .tenantPartitionBuckets(1)
                .build();
        String noTtlDdl = ClickHouseSqlCodec.buildCreateTableDdl(noTtl);
        assertThat(noTtlDdl)
                .contains("PARTITION BY toYYYYMM(logged_time)")
                .doesNotContain("TTL ");
    }

    @Test
    void encodesJsonEachRowWithNullLevelBlankTenantNormalizationAndParsesQuoted64BitIntegers() {
        ExecutionLogEntry e1 = new ExecutionLogEntry(
                "exec-1", 1, 1L, "   ", null, 1_700_000_000_123L, "line \"quoted\"\nsecond");
        ExecutionLogEntry e2 = new ExecutionLogEntry(
                "exec-1", 1, 2L, "tenant-a", LogLevel.ERROR, -50L, "err");

        String payload = ClickHouseSqlCodec.encodeInsertJsonEachRow(List.of(
                new ClickHouseSqlCodec.LogRow(e1, null, null),
                new ClickHouseSqlCodec.LogRow(e2, "order-sync", "orders")
        ));
        String[] lines = payload.split("\n");
        assertThat(lines).hasSize(2);
        assertThat(payload).endsWith("\n");
        assertThat(lines[0])
                .contains("\"tenant_id\":\"default\"")
                .contains("\"level\":\"INFO\"")
                .contains("\"definition_key\":\"\"")
                .contains("\"worker_group\":\"\"");
        assertThat(lines[1])
                .contains("\"tenant_id\":\"tenant-a\"")
                .contains("\"definition_key\":\"order-sync\"")
                .contains("\"worker_group\":\"orders\"")
                .contains("\"logged_at\":0");

        // 模拟 ClickHouse 默认 output_format_json_quote_64bit_integers=1 输出（Int64/UInt64 为字符串）
        String rowsResp = "{\"execution_id\":\"exec-1\",\"attempt\":1,\"seq\":\"15\",\"tenant_id\":\"tenant-a\","
                + "\"level\":\"ERROR\",\"logged_at\":\"1700000000456\",\"message\":\"boom\"}\n"
                + "{\"execution_id\":\"exec-1\",\"attempt\":1,\"seq\":16,\"tenant_id\":\"\","
                + "\"level\":\"UNKNOWN\",\"logged_at\":1700000000789,\"message\":\"fallback\"}\n";
        List<ExecutionLogEntry> entries = ClickHouseSqlCodec.parseExecutionLogRows(rowsResp);
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).seq()).isEqualTo(15L);
        assertThat(entries.get(0).loggedAt()).isEqualTo(1_700_000_000_456L);
        assertThat(entries.get(0).level()).isEqualTo(LogLevel.ERROR);
        assertThat(entries.get(1).tenantId()).isEqualTo("default");
        assertThat(entries.get(1).level()).isEqualTo(LogLevel.INFO);

        assertThat(ClickHouseSqlCodec.parseCountResponse("{\"total\":\"128\"}\n")).isEqualTo(128L);
        assertThat(ClickHouseSqlCodec.parseCountResponse("\n\n  {\"total\":42}\n")).isEqualTo(42L);
    }

    @Test
    void bindsMaliciousSqlInjectionInputsStrictlyViaParameterizedQueryAndEscapesTsvSpecialChars() {
        String maliciousKeyword = "'; DROP TABLE ateng_job_execution_log; -- C:\\logs\\err";
        LogSearchQuery query = LogSearchQuery.builder()
                .tenantId("tenant-a' OR '1'='1")
                .keyword(maliciousKeyword)
                .definitionKey("def'; SELECT 1;--")
                .allowedWorkerGroups(Set.of("orders", "billing'; --"))
                .level(LogLevel.ERROR)
                .fromMs(1000L)
                .toMs(5000L)
                .page(2)
                .size(20)
                .build();

        ClickHouseLogStoreConfig config = ClickHouseLogStoreConfig.builder().build();
        ClickHouseSqlCodec.ParameterizedSql searchSql = ClickHouseSqlCodec.buildCrossExecutionSearchSql(
                config, query, Set.of("orders", "billing'; --"));

        // 任何用户可控值严禁拼入 SQL 正文，必须全部通过 {name:Type} 参数绑定
        assertThat(searchSql.sql())
                .doesNotContain("DROP TABLE")
                .doesNotContain("OR '1'='1")
                .doesNotContain("SELECT 1")
                .doesNotContain("C:\\logs\\err")
                .contains("tenant_id = {tenant_id:String}")
                .contains("definition_key = {definition_key:String}")
                .contains("worker_group IN ({wg_0:String}, {wg_1:String})")
                .contains("positionCaseInsensitiveUTF8(message, {kw_0:String}) > 0")
                .contains("ORDER BY logged_at DESC, attempt DESC, seq DESC, execution_id DESC")
                .contains("LIMIT 1 BY execution_id, attempt, seq")
                .contains("LIMIT {limit:UInt64} OFFSET {offset:UInt64}")
                .endsWith("FORMAT JSONEachRow");

        ClickHouseSqlCodec.ParameterizedSql countSql = ClickHouseSqlCodec.buildCrossExecutionCountSql(
                config, query, Set.of("orders", "billing'; --"));
        assertThat(countSql.sql())
                .startsWith("SELECT uniqExact(execution_id, attempt, seq) AS total FROM ")
                .endsWith("FORMAT JSONEachRow");

        // 空 effectiveWorkerGroups 防御性兜底为 1 = 0，绝不拼出非法 worker_group IN ()
        ClickHouseSqlCodec.ParameterizedSql emptyGroupsSql = ClickHouseSqlCodec.buildCrossExecutionSearchSql(
                config, query, Set.of());
        assertThat(emptyGroupsSql.sql())
                .contains("1 = 0")
                .doesNotContain("IN ()");

        assertThat(searchSql.params())
                .containsEntry("tenant_id", "tenant-a' OR '1'='1")
                .containsEntry("definition_key", "def'; SELECT 1;--")
                .containsEntry("wg_0", "billing'; --")
                .containsEntry("wg_1", "orders")
                .containsEntry("level", "ERROR")
                .containsEntry("from_ms", "1000")
                .containsEntry("to_ms", "5000")
                .containsEntry("limit", "20")
                .containsEntry("offset", "20");
        assertThat(searchSql.params().values()).anyMatch(v -> v.contains("C:\\logs\\err"));

        // 验证 ClickHouse HTTP param_* TSV 转义，防止反斜杠/换行/制表符导致服务端解析报错
        assertThat(ClickHouseSqlCodec.escapeHttpParamValue("C:\\new\\tab\nline\tend"))
                .isEqualTo("C:\\\\new\\\\tab\\nline\\tend");

        // 验证深层嵌套 JSON 护栏阻断 StackOverflowError
        String deepJson = "{".repeat(70) + "}".repeat(70);
        assertThatThrownBy(() -> ClickHouseSqlCodec.parseSearchHitsRows(deepJson))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("嵌套深度");

        // 验证 SearchHit 解析（含空字符串 definition_key 还原为 null）
        String hitLine = "{\"execution_id\":\"e-9\",\"tenant_id\":\"tenant-a\",\"definition_key\":\"\","
                + "\"worker_group\":\"orders\",\"attempt\":2,\"seq\":\"99\",\"level\":\"WARN\","
                + "\"logged_at\":\"1700000000999\",\"message\":\"matched\"}\n";
        List<LogSearchHit> hits = ClickHouseSqlCodec.parseSearchHitsRows(hitLine);
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).definitionKey()).isNull();
        assertThat(hits.get(0).workerGroup()).isEqualTo("orders");
        assertThat(hits.get(0).seq()).isEqualTo(99L);
    }
}
