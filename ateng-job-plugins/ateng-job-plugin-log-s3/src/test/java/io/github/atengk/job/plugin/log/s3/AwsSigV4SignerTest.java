package io.github.atengk.job.plugin.log.s3;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AwsSigV4Signer} AWS 官方 S3 Signature Version 4 标准签名矢量及寻址/编码边界单元测试。
 *
 * <p>完整核对 AWS 官方 S3 SigV4 参考文档公布的三组标准签名矢量（GET Range 空载荷、
 * PUT 特殊字符路径与非空载荷、GET ListObjects 查询参数规范化排序），并覆盖 Path-Style、
 * Virtual-Hosted-Style、非默认端口、中文/空格/特殊字符 URI 编码与 STS 临时安全令牌签名。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AwsSigV4SignerTest {

    // AWS 官方 SigV4 文档公开测试矢量凭据（非真实凭据，分段拼接避免静态扫描误报）
    private static final String AWS_DOC_ACCESS_KEY = "AKIAIOSFODNN7" + "EXAMPLE";
    private static final String AWS_DOC_SECRET_KEY = "wJalrXUtnFEMI/K7MDENG/" + "bPxRfiCYEXAMPLEKEY";
    private static final Instant AWS_DOC_TIME = Instant.parse("2013-05-24T00:00:00Z");

    @Test
    void matchesOfficialAwsS3SigV4VectorForGetObjectWithRangeAndEmptyPayload() {
        AwsSigV4Signer.SignedResult signed = AwsSigV4Signer.sign(new AwsSigV4Signer.SignRequest(
                "GET",
                URI.create("https://examplebucket.s3.amazonaws.com/test.txt"),
                "us-east-1",
                AWS_DOC_ACCESS_KEY,
                AWS_DOC_SECRET_KEY,
                null,
                Map.of("Range", "bytes=0-9"),
                new byte[0],
                AWS_DOC_TIME
        ));

        assertThat(signed.amzDate()).isEqualTo("20130524T000000Z");
        assertThat(signed.payloadSha256()).isEqualTo(AwsSigV4Signer.EMPTY_PAYLOAD_SHA256);
        assertThat(signed.signedHeaders()).isEqualTo("host;range;x-amz-content-sha256;x-amz-date");
        assertThat(signed.signature())
                .isEqualTo("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41");
        assertThat(signed.authorization()).isEqualTo(
                "AWS4-HMAC-SHA256 Credential=" + AWS_DOC_ACCESS_KEY + "/20130524/us-east-1/s3/aws4_request"
                        + ", SignedHeaders=host;range;x-amz-content-sha256;x-amz-date"
                        + ", Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41");
        // 受限 Host 头不得出现在 requestHeaders 中，由 JDK HttpClient 按 URI 自动生成一致 Host
        assertThat(signed.requestHeaders()).doesNotContainKey("host");
    }

    @Test
    void matchesOfficialAwsS3SigV4VectorForPutObjectWithSpecialCharAndPayload() {
        byte[] payload = "Welcome to Amazon S3.".getBytes(StandardCharsets.UTF_8);
        AwsSigV4Signer.SignedResult signed = AwsSigV4Signer.sign(new AwsSigV4Signer.SignRequest(
                "PUT",
                URI.create("https://examplebucket.s3.amazonaws.com/test%24file.text"),
                "us-east-1",
                AWS_DOC_ACCESS_KEY,
                AWS_DOC_SECRET_KEY,
                null,
                Map.of(
                        "Date", "Fri, 24 May 2013 00:00:00 GMT",
                        "x-amz-storage-class", "REDUCED_REDUNDANCY"
                ),
                payload,
                AWS_DOC_TIME
        ));

        assertThat(signed.payloadSha256())
                .isEqualTo("44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072");
        assertThat(signed.canonicalRequest()).contains("/test%24file.text\n");
        assertThat(signed.signedHeaders())
                .isEqualTo("date;host;x-amz-content-sha256;x-amz-date;x-amz-storage-class");
        assertThat(signed.signature())
                .isEqualTo("98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd");
    }

    @Test
    void matchesOfficialAwsS3SigV4VectorForListObjectsQueryCanonicalization() {
        AwsSigV4Signer.SignedResult signed = AwsSigV4Signer.sign(new AwsSigV4Signer.SignRequest(
                "GET",
                URI.create("https://examplebucket.s3.amazonaws.com/?prefix=J&max-keys=2"),
                "us-east-1",
                AWS_DOC_ACCESS_KEY,
                AWS_DOC_SECRET_KEY,
                null,
                Map.of(),
                null,
                AWS_DOC_TIME
        ));

        // 查询参数须按参数名 ASCII 升序归一化为 max-keys=2&prefix=J
        assertThat(signed.canonicalRequest()).contains("\nmax-keys=2&prefix=J\n");
        assertThat(signed.signature())
                .isEqualTo("34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7");
    }

    @Test
    void signsPathStyleVirtualHostedSpecialUnicodePathAndStsSessionToken() {
        // Path-Style 带非默认端口与空格/中文/加号编码
        S3LogStoreConfig pathCfg = S3LogStoreConfig.builder()
                .endpoint("http://127.0.0.1:9000")
                .region("cn-hangzhou")
                .bucket("ateng-logs")
                .accessKey("test-ak")
                .secretKey("test-sk")
                .sessionToken("sts-temp-token")
                .addressingStyle(S3LogStoreConfig.AddressingStyle.PATH_STYLE)
                .build();
        URI pathUri = pathCfg.resolveUri("tenants/t 1+中文/2026/12/29/exec-1/attempt-1.jsonl.gz", "list-type=2");
        assertThat(pathUri.toString()).isEqualTo(
                "http://127.0.0.1:9000/ateng-logs/tenants/t%201%2B%E4%B8%AD%E6%96%87/2026/12/29/exec-1/attempt-1.jsonl.gz?list-type=2");

        AwsSigV4Signer.SignedResult pathSigned = AwsSigV4Signer.sign(new AwsSigV4Signer.SignRequest(
                "GET",
                pathUri,
                pathCfg.region(),
                pathCfg.accessKey(),
                pathCfg.secretKey(),
                pathCfg.sessionToken(),
                Map.of(),
                null,
                Instant.parse("2026-12-29T12:00:00Z")
        ));
        assertThat(pathSigned.canonicalRequest())
                .contains("host:127.0.0.1:9000\n")
                .contains("x-amz-security-token:sts-temp-token\n")
                .contains("/ateng-logs/tenants/t%201%2B%E4%B8%AD%E6%96%87/2026/12/29/exec-1/attempt-1.jsonl.gz\n");
        assertThat(pathSigned.signedHeaders())
                .isEqualTo("host;x-amz-content-sha256;x-amz-date;x-amz-security-token");
        assertThat(pathSigned.requestHeaders().get("x-amz-security-token")).isEqualTo("sts-temp-token");

        // Virtual-Hosted-Style 寻址自动前置 bucket 子域并省略标准 443 端口
        S3LogStoreConfig vhostCfg = S3LogStoreConfig.builder()
                .endpoint("https://oss-cn-hangzhou.aliyuncs.com:443")
                .region("oss-cn-hangzhou")
                .bucket("ateng-prod-logs")
                .accessKey("test-ak")
                .secretKey("test-sk")
                .addressingStyle(S3LogStoreConfig.AddressingStyle.VIRTUAL_HOSTED_STYLE)
                .build();
        URI vhostUri = vhostCfg.resolveUri("tenants/default/2026/12/29/exec-2/attempt-1.jsonl.gz", null);
        assertThat(vhostUri.toString())
                .isEqualTo("https://ateng-prod-logs.oss-cn-hangzhou.aliyuncs.com/tenants/default/2026/12/29/exec-2/attempt-1.jsonl.gz");
        AwsSigV4Signer.SignedResult vhostSigned = AwsSigV4Signer.sign(new AwsSigV4Signer.SignRequest(
                "PUT",
                vhostUri,
                vhostCfg.region(),
                vhostCfg.accessKey(),
                vhostCfg.secretKey(),
                null,
                Map.of("Content-Type", "application/gzip"),
                "gzip-bytes".getBytes(StandardCharsets.UTF_8),
                Instant.parse("2026-12-29T12:00:00Z")
        ));
        assertThat(vhostSigned.canonicalRequest())
                .contains("host:ateng-prod-logs.oss-cn-hangzhou.aliyuncs.com\n")
                .contains("\n/tenants/default/2026/12/29/exec-2/attempt-1.jsonl.gz\n");
    }

    @Test
    void handlesHeadDeleteDuplicateQueriesAndMultiByteUnicodeWithPercentEncodedPath() {
        // 1. HEAD / DELETE 原语 + 同名重复查询键二次按值排序 + 无值查询键（?uploads）
        AwsSigV4Signer.SignedResult headSigned = AwsSigV4Signer.sign(new AwsSigV4Signer.SignRequest(
                "HEAD",
                URI.create("https://examplebucket.s3.amazonaws.com/k?uploads&tag=b&tag=a"),
                "us-east-1",
                AWS_DOC_ACCESS_KEY,
                AWS_DOC_SECRET_KEY,
                null,
                Map.of(),
                null,
                AWS_DOC_TIME
        ));
        assertThat(headSigned.canonicalRequest()).contains("\ntag=a&tag=b&uploads=\n");

        AwsSigV4Signer.SignedResult deleteSigned = AwsSigV4Signer.sign(new AwsSigV4Signer.SignRequest(
                "DELETE",
                URI.create("https://examplebucket.s3.amazonaws.com/a/b/c.jsonl.gz"),
                "us-east-1",
                AWS_DOC_ACCESS_KEY,
                AWS_DOC_SECRET_KEY,
                null,
                Map.of(),
                null,
                AWS_DOC_TIME
        ));
        assertThat(deleteSigned.canonicalRequest()).startsWith("DELETE\n/a/b/c.jsonl.gz\n");

        // 2. 多字节 UTF-8 / Emoji 代理对与 %XX 混排 URI（防 ArrayIndexOutOfBoundsException 与代理对损坏）
        URI mixedUnicode = URI.create("https://example.com/%E4%B8%AD%E6%96%87/中中中%20%20/\uD83D\uDE80%2B1");
        AwsSigV4Signer.SignedResult unicodeSigned = AwsSigV4Signer.sign(new AwsSigV4Signer.SignRequest(
                "GET",
                mixedUnicode,
                "us-east-1",
                AWS_DOC_ACCESS_KEY,
                AWS_DOC_SECRET_KEY,
                null,
                Map.of(),
                null,
                AWS_DOC_TIME
        ));
        assertThat(unicodeSigned.canonicalRequest())
                .contains("/%E4%B8%AD%E6%96%87/%E4%B8%AD%E4%B8%AD%E4%B8%AD%20%20/%F0%9F%9A%80%2B1\n");
    }
}
