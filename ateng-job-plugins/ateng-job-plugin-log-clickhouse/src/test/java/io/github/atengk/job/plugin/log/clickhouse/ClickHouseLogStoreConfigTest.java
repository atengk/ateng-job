package io.github.atengk.job.plugin.log.clickhouse;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ClickHouseLogStoreConfig} 配置合法性、鉴权头构造、安全标识符防注入与凭据脱敏单元测试。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class ClickHouseLogStoreConfigTest {

    @Test
    void buildsNormalizedDefaultsAndMultiEndpointsAndAuthHeaders() {
        ClickHouseLogStoreConfig defaults = ClickHouseLogStoreConfig.builder().build();
        assertThat(defaults.endpoints()).containsExactly("http://127.0.0.1:8123");
        assertThat(defaults.database()).isEqualTo("default");
        assertThat(defaults.table()).isEqualTo("ateng_job_execution_log");
        assertThat(defaults.qualifiedTable()).isEqualTo("`default`.`ateng_job_execution_log`");
        assertThat(defaults.authMode()).isEqualTo(ClickHouseLogStoreConfig.AuthMode.NONE);
        assertThat(defaults.autoCreateTable()).isTrue();
        assertThat(defaults.ttlDays()).isEqualTo(30);
        assertThat(defaults.tenantPartitionBuckets()).isEqualTo(16);
        assertThat(defaults.gzipEnabled()).isTrue();
        assertThat(defaults.maxLinesPerExecution()).isEqualTo(50_000);
        assertThat(defaults.authorizationHeaderValue()).isNull();
        assertThat(defaults.clickHouseUserHeaderValue()).isNull();
        assertThat(defaults.clickHouseKeyHeaderValue()).isNull();

        ClickHouseLogStoreConfig basic = ClickHouseLogStoreConfig.builder()
                .endpoints(List.of("http://ch-1:8123/, https://ch-2:8443///", "http://ch-1:8123"))
                .database("ateng_logs")
                .table("job_exec_logs")
                .basicAuth("ch_writer", "super-secret-pass")
                .ttlDays(90)
                .tenantPartitionBuckets(8)
                .build();
        assertThat(basic.endpoints()).containsExactly("http://ch-1:8123", "https://ch-2:8443");
        assertThat(basic.qualifiedTable()).isEqualTo("`ateng_logs`.`job_exec_logs`");
        String expectedBasic = "Basic " + Base64.getEncoder()
                .encodeToString("ch_writer:super-secret-pass".getBytes(StandardCharsets.UTF_8));
        assertThat(basic.authorizationHeaderValue()).isEqualTo(expectedBasic);
        assertThat(basic.toString()).doesNotContain("super-secret-pass");

        ClickHouseLogStoreConfig keyAuth = ClickHouseLogStoreConfig.builder()
                .endpoint("https://ch-cloud.internal:8443")
                .clickHouseKeyAuth("svc_job", "ch-key-token-999")
                .build();
        assertThat(keyAuth.authMode()).isEqualTo(ClickHouseLogStoreConfig.AuthMode.CLICKHOUSE_KEY);
        assertThat(keyAuth.authorizationHeaderValue()).isNull();
        assertThat(keyAuth.clickHouseUserHeaderValue()).isEqualTo("svc_job");
        assertThat(keyAuth.clickHouseKeyHeaderValue()).isEqualTo("ch-key-token-999");
        assertThat(keyAuth.toString()).doesNotContain("ch-key-token-999");
    }

    @Test
    void rejectsInvalidEndpointsSqlIdentifiersAuthAndOutOfRangeValues() {
        assertThatThrownBy(() -> ClickHouseLogStoreConfig.builder()
                .endpoint("http://user:pass@127.0.0.1:8123")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("禁止内嵌凭据")
                .hasMessageNotContaining("pass");

        assertThatThrownBy(() -> ClickHouseLogStoreConfig.builder()
                .endpoint("http://127.0.0.1:8123/?password=secret")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能包含查询参数")
                .hasMessageNotContaining("secret");

        assertThatThrownBy(() -> ClickHouseLogStoreConfig.builder()
                .endpoint("ftp://127.0.0.1:8123")
                .build())
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> ClickHouseLogStoreConfig.builder()
                .database("default; DROP TABLE x")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("database");

        assertThatThrownBy(() -> ClickHouseLogStoreConfig.builder()
                .table("logs` UNION SELECT 1")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("table");

        assertThatThrownBy(() -> ClickHouseLogStoreConfig.builder()
                .basicAuth("bad:user", "pass")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("冒号");

        assertThatThrownBy(() -> ClickHouseLogStoreConfig.builder()
                .authMode(ClickHouseLogStoreConfig.AuthMode.CLICKHOUSE_KEY)
                .username("default")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("clickHouseKey");

        assertThatThrownBy(() -> ClickHouseLogStoreConfig.builder()
                .ttlDays(-1)
                .build())
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> ClickHouseLogStoreConfig.builder()
                .tenantPartitionBuckets(0)
                .build())
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> ClickHouseLogStoreConfig.builder()
                .bulkFlushInterval(Duration.ofMillis(5))
                .build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
