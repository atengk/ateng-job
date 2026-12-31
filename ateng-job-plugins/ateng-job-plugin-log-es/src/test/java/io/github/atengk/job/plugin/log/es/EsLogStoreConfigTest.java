package io.github.atengk.job.plugin.log.es;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link EsLogStoreConfig} 配置校验、鉴权头编码、索引滚动派生与凭据脱敏单元测试。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class EsLogStoreConfigTest {

    @Test
    void buildsDefaultsAndDerivesDailyOrStaticIndexNamesAndAuthHeaders() throws Exception {
        EsLogStoreConfig daily = EsLogStoreConfig.builder()
                .endpoints(List.of("http://127.0.0.1:9200/", "https://es2.internal:9200///"))
                .basicAuth("elastic", "s3cr3t-pass")
                .indexPrefix("custom_logs")
                .sslContext(SSLContext.getDefault())
                .build();

        assertThat(daily.endpoints()).containsExactly("http://127.0.0.1:9200", "https://es2.internal:9200");
        assertThat(daily.resolveWriteIndex(Instant.parse("2026-12-31T08:15:00Z").toEpochMilli()))
                .isEqualTo("custom_logs-2026.12.31");
        assertThat(daily.queryIndexPattern()).isEqualTo("custom_logs-*");
        assertThat(daily.templateIndexPatterns()).containsExactly("custom_logs-*");
        assertThat(daily.templateName()).isEqualTo("custom_logs-template");
        assertThat(daily.authorizationHeaderValue()).isEqualTo(
                "Basic " + Base64.getEncoder().encodeToString("elastic:s3cr3t-pass".getBytes(StandardCharsets.UTF_8)));
        assertThat(daily.toString()).doesNotContain("s3cr3t-pass").contains("customTls=true");

        EsLogStoreConfig apiKeyPair = EsLogStoreConfig.builder()
                .endpoint("https://es.internal:9200")
                .apiKeyAuth("key-id-1", "key-secret-xyz")
                .indexRolloverMode(EsLogStoreConfig.IndexRolloverMode.NONE)
                .build();
        assertThat(apiKeyPair.resolveWriteIndex(1_700_000_000_000L)).isEqualTo("ateng-job-logs");
        assertThat(apiKeyPair.queryIndexPattern()).isEqualTo("ateng-job-logs");
        assertThat(apiKeyPair.authorizationHeaderValue()).isEqualTo(
                "ApiKey " + Base64.getEncoder().encodeToString("key-id-1:key-secret-xyz".getBytes(StandardCharsets.UTF_8)));
        assertThat(apiKeyPair.toString()).doesNotContain("key-secret-xyz");

        EsLogStoreConfig encodedApiKey = EsLogStoreConfig.builder()
                .endpoint("https://es.internal:9200")
                .apiKeyAuth("ZW5jb2RlZC1hcGkta2V5")
                .build();
        assertThat(encodedApiKey.authorizationHeaderValue()).isEqualTo("ApiKey ZW5jb2RlZC1hcGkta2V5");

        EsLogStoreConfig bearer = EsLogStoreConfig.builder()
                .endpoint("https://os.internal:9200")
                .bearerAuth("jwt-token-val")
                .build();
        assertThat(bearer.authorizationHeaderValue()).isEqualTo("Bearer jwt-token-val");
        assertThat(bearer.toString()).doesNotContain("jwt-token-val");
    }

    @Test
    void rejectsInvalidEndpointsEmbeddedCredentialsMissingAuthAndOutOfRangeQuotas() {
        assertThatThrownBy(() -> EsLogStoreConfig.builder().endpoint(" ").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EsLogStoreConfig.builder().endpoint("ftp://127.0.0.1:9200").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EsLogStoreConfig.builder()
                .endpoint("http://elastic:secret@127.0.0.1:9200").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("***@127.0.0.1:9200")
                .hasMessageNotContaining("secret");
        assertThatThrownBy(() -> EsLogStoreConfig.builder()
                .endpoint("http://127.0.0.1:9200?token=raw-secret").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("raw-secret");

        assertThatThrownBy(() -> EsLogStoreConfig.builder().authMode(EsLogStoreConfig.AuthMode.BASIC).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EsLogStoreConfig.builder().authMode(EsLogStoreConfig.AuthMode.API_KEY).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EsLogStoreConfig.builder().authMode(EsLogStoreConfig.AuthMode.BEARER).build())
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> EsLogStoreConfig.builder().indexPrefix("Upper_Case").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EsLogStoreConfig.builder().queueCapacity(4).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EsLogStoreConfig.builder().bulkBatchSize(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EsLogStoreConfig.builder().bulkFlushInterval(Duration.ofMillis(1)).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EsLogStoreConfig.builder().maxBulkRetries(11).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EsLogStoreConfig.builder().maxLinesPerExecution(0).build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
