package io.github.atengk.job.plugin.log.s3;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link S3LogStoreConfig} 寻址校验、对象键路径规范与凭据脱敏单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class S3LogStoreConfigTest {

    @Test
    void buildsArchiveAndSegmentKeysAndMasksAllSecrets() {
        S3LogStoreConfig cfg = S3LogStoreConfig.builder()
                .endpoint("https://s3.us-east-1.amazonaws.com/")
                .region("us-east-1")
                .bucket("ateng-job-logs")
                .keyPrefix("/prod-env/")
                .accessKey("ak-secret-123")
                .secretKey("sk-top-secret-456")
                .sessionToken("sts-top-secret-789")
                .addressingStyle(S3LogStoreConfig.AddressingStyle.VIRTUAL_HOSTED_STYLE)
                .build();

        long ts = Instant.parse("2026-12-29T08:15:30Z").toEpochMilli();
        assertThat(cfg.buildArchiveObjectKey("tenant-a", ts, "exec-100", 2))
                .isEqualTo("prod-env/tenants/tenant-a/2026/12/29/exec-100/attempt-2.jsonl.gz");
        assertThat(cfg.buildSegmentObjectKey("tenant-a", ts, "exec-100", 2, 1L, 10_000L))
                .isEqualTo("prod-env/tenants/tenant-a/2026/12/29/exec-100/attempt-2.part-0000000001-0000010000.jsonl.gz");
        // 清洗路径穿越字符
        assertThat(cfg.buildArchiveObjectKey("../evil/tenant", ts, "exec-1", 1))
                .doesNotContain("..")
                .contains("tenants/__evil_tenant/2026/12/29/exec-1/attempt-1.jsonl.gz");

        assertThat(cfg.toString())
                .doesNotContain("ak-secret-123")
                .doesNotContain("sk-top-secret-456")
                .doesNotContain("sts-top-secret-789");
    }

    @Test
    void rejectsIncompatibleVirtualHostedEndpointsEmbeddedCredentialsAndInvalidBounds() {
        // 纯 IP 不允许配置 VIRTUAL_HOSTED_STYLE
        assertThatThrownBy(() -> S3LogStoreConfig.builder()
                .endpoint("http://127.0.0.1:9000")
                .bucket("ateng-logs")
                .accessKey("ak")
                .secretKey("sk")
                .addressingStyle(S3LogStoreConfig.AddressingStyle.VIRTUAL_HOSTED_STYLE)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PATH_STYLE");

        // 带内嵌凭据或查询参数须脱敏后拦截
        assertThatThrownBy(() -> S3LogStoreConfig.builder()
                .endpoint("https://user:never-expose@s3.internal:9000?token=HIDE_ME")
                .bucket("ateng-logs")
                .accessKey("ak")
                .secretKey("sk")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("never-expose")
                .hasMessageNotContaining("HIDE_ME")
                .hasMessageContaining("***@");

        // 非法桶名与控制字符拦截
        assertThatThrownBy(() -> S3LogStoreConfig.builder()
                .bucket("INVALID_UPPER")
                .accessKey("ak")
                .secretKey("sk")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> S3LogStoreConfig.builder()
                .bucket("valid-bucket")
                .accessKey("ak\r\n")
                .secretKey("sk")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> S3LogStoreConfig.builder()
                .bucket("valid-bucket")
                .accessKey("ak")
                .secretKey("sk")
                .retryInitialBackoff(Duration.ofNanos(100))
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> S3LogStoreConfig.builder()
                .region("us-east-1<evil>")
                .bucket("valid-bucket")
                .accessKey("ak")
                .secretKey("sk")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> S3LogStoreConfig.builder()
                .keyPrefix("prod/./sub")
                .bucket("valid-bucket")
                .accessKey("ak")
                .secretKey("sk")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
