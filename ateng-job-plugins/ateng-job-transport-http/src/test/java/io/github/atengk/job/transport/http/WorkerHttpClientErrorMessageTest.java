package io.github.atengk.job.transport.http;

import io.github.atengk.job.core.exception.TransportException;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link WorkerHttpClient} 异常文案与 {@link TransportException} 契约测试（#171）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class WorkerHttpClientErrorMessageTest {

    @Test
    void describesNullMessageConnectExceptionWithoutLiteralNull() {
        ConnectException noMessage = new ConnectException();
        assertThat(WorkerHttpClient.describeIoFailure(noMessage))
                .isEqualTo("ConnectException")
                .doesNotContain("null");

        ConnectException wrappedWithCauseMessage = new ConnectException();
        wrappedWithCauseMessage.initCause(new ConnectException("Connection refused"));
        assertThat(WorkerHttpClient.describeIoFailure(wrappedWithCauseMessage))
                .contains("ConnectException")
                .contains("Connection refused")
                .doesNotContain("null");

        IOException wrappedDifferentCause = new IOException((String) null, new ConnectException("Connection timed out"));
        assertThat(WorkerHttpClient.describeIoFailure(wrappedDifferentCause))
                .contains("IOException")
                .contains("ConnectException")
                .contains("Connection timed out")
                .doesNotContain("null");
    }

    @Test
    void realConnectRefusedErrorMessageContainsExceptionClassAndNeverOutputsNull() throws Exception {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        HttpPullTransportConfig config = HttpPullTransportConfig.builder("http://127.0.0.1:" + unusedPort)
                .connectTimeout(Duration.ofSeconds(2))
                .requestTimeout(Duration.ofSeconds(2))
                .maxRetries(0)
                .build();
        WorkerHttpClient client = new WorkerHttpClient(config);

        assertThatThrownBy(() -> client.postJson(
                WorkerProtocolPaths.HANDLERS_REGISTER,
                "default",
                Map.of("nodeId", "n1"),
                Void.class,
                Duration.ofSeconds(2),
                false,
                false,
                null
        ))
                .isInstanceOf(HttpTransportException.class)
                .isInstanceOf(TransportException.class)
                .satisfies(ex -> {
                    HttpTransportException httpEx = (HttpTransportException) ex;
                    assertThat(httpEx.httpStatus()).isZero();
                    assertThat(httpEx.statusCode()).isZero();
                    assertThat(httpEx.isRetryable()).isTrue();
                    assertThat(httpEx.getMessage())
                            .contains("网络失败:")
                            .doesNotContain("网络失败: null")
                            .contains("ConnectException");
                });
    }
}
