package io.github.atengk.job.server.worker;

import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;
import io.github.atengk.job.transport.http.protocol.WorkerHmacSigner;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 2 服务端独立机器鉴权（{@code NONE}/{@code STATIC_TOKEN}/{@code HMAC_SHA256}）安全单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class WorkerMachineAuthenticatorTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-29T06:00:00Z");

    @Test
    void noneModeAllowsRequestsWithoutBindingWorkerGroup() {
        WorkerAuthProperties props = new WorkerAuthProperties();
        WorkerMachineAuthenticator auth = new WorkerMachineAuthenticator(props, Clock.fixed(BASE_TIME, ZoneOffset.UTC));

        AuthenticatedWorker worker = auth.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, null, null, null, null, null, new byte[0]);
        assertThat(worker.mode()).isEqualTo(WorkerAuthMode.NONE);
        assertThat(worker.boundWorkerGroup()).isNull();
        worker.requireAllowedWorkerGroup("orders");
    }

    @Test
    void staticTokenModeFailsFastWhenBlankAndValidatesBearerToken() {
        WorkerAuthProperties blank = new WorkerAuthProperties();
        blank.setMode(WorkerAuthMode.STATIC_TOKEN);
        blank.setStaticToken("  ");
        assertThatThrownBy(() -> new WorkerMachineAuthenticator(blank, Clock.fixed(BASE_TIME, ZoneOffset.UTC)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("STATIC_TOKEN");

        WorkerAuthProperties props = new WorkerAuthProperties();
        props.setMode(WorkerAuthMode.STATIC_TOKEN);
        props.setStaticToken("YOUR_WORKER_STATIC_TOKEN_123456");
        WorkerMachineAuthenticator auth = new WorkerMachineAuthenticator(props, Clock.fixed(BASE_TIME, ZoneOffset.UTC));

        assertThatThrownBy(() -> auth.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, null, null, null, null, null, new byte[0]))
                .isInstanceOf(WorkerRequestException.class)
                .extracting(ex -> ((WorkerRequestException) ex).status())
                .isEqualTo(401);

        assertThatThrownBy(() -> auth.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, "Bearer WRONG_TOKEN", null, null, null, null, new byte[0]))
                .isInstanceOf(WorkerRequestException.class)
                .extracting(ex -> ((WorkerRequestException) ex).status())
                .isEqualTo(401);

        AuthenticatedWorker ok = auth.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, "Bearer YOUR_WORKER_STATIC_TOKEN_123456",
                null, null, null, null, new byte[0]);
        assertThat(ok.mode()).isEqualTo(WorkerAuthMode.STATIC_TOKEN);
    }

    @Test
    void hmacModeFailsFastWithoutAnySecretAndEnforcesGroupIsolationAndAntiReplay() {
        WorkerAuthProperties empty = new WorkerAuthProperties();
        empty.setMode(WorkerAuthMode.HMAC_SHA256);
        assertThatThrownBy(() -> new WorkerMachineAuthenticator(empty, Clock.fixed(BASE_TIME, ZoneOffset.UTC)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HMAC_SHA256");

        WorkerAuthProperties props = new WorkerAuthProperties();
        props.setMode(WorkerAuthMode.HMAC_SHA256);
        props.getHmac().setGlobalSecret("YOUR_GLOBAL_HMAC_SECRET_123456");
        props.getHmac().setGroupSecrets(Map.of(
                "orders", "YOUR_ORDERS_GROUP_SECRET_123456",
                "billing", "YOUR_BILLING_GROUP_SECRET_123456"
        ));
        props.getHmac().setMaxClockSkew(Duration.ofSeconds(60));
        WorkerMachineAuthenticator auth = new WorkerMachineAuthenticator(props, Clock.fixed(BASE_TIME, ZoneOffset.UTC));

        byte[] body = "{\"workerGroup\":\"orders\"}".getBytes(StandardCharsets.UTF_8);
        long nowMs = BASE_TIME.toEpochMilli();
        String sig = WorkerHmacSigner.sign(
                "YOUR_ORDERS_GROUP_SECRET_123456", "POST", WorkerProtocolPaths.CLAIM, nowMs, "nonce-1", "orders", body);

        // 1. 合法签名放行并强绑定 orders 工作组
        AuthenticatedWorker authenticated = auth.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, null,
                String.valueOf(nowMs), "nonce-1", "orders", sig, body);
        assertThat(authenticated.mode()).isEqualTo(WorkerAuthMode.HMAC_SHA256);
        assertThat(authenticated.boundWorkerGroup()).isEqualTo("orders");
        authenticated.requireAllowedWorkerGroup("orders");

        // 2. 已认证 orders 主体尝试越权操作 billing 组 -> 403 WORKER_GROUP_FORBIDDEN
        assertThatThrownBy(() -> authenticated.requireAllowedWorkerGroup("billing"))
                .isInstanceOf(WorkerRequestException.class)
                .satisfies(ex -> {
                    WorkerRequestException wre = (WorkerRequestException) ex;
                    assertThat(wre.status()).isEqualTo(403);
                    assertThat(wre.code()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                });

        // 3. 同一 Nonce 在时间窗内重放 -> 401 AUTH_NONCE_REPLAYED
        assertThatThrownBy(() -> auth.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, null,
                String.valueOf(nowMs), "nonce-1", "orders", sig, body))
                .isInstanceOf(WorkerRequestException.class)
                .satisfies(ex -> {
                    WorkerRequestException wre = (WorkerRequestException) ex;
                    assertThat(wre.status()).isEqualTo(401);
                    assertThat(wre.code()).isEqualTo("AUTH_NONCE_REPLAYED");
                });

        // 4. 篡改请求体 -> 401 AUTH_INVALID_SIGNATURE
        assertThatThrownBy(() -> auth.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, null,
                String.valueOf(nowMs), "nonce-2", "orders", sig,
                "{\"workerGroup\":\"billing\"}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(WorkerRequestException.class)
                .satisfies(ex -> {
                    WorkerRequestException wre = (WorkerRequestException) ex;
                    assertThat(wre.status()).isEqualTo(401);
                    assertThat(wre.code()).isEqualTo("AUTH_INVALID_SIGNATURE");
                });

        // 5. 过期时间戳重放 -> 401 AUTH_TIMESTAMP_EXPIRED
        long expiredTs = nowMs - Duration.ofSeconds(120).toMillis();
        String expiredSig = WorkerHmacSigner.sign(
                "YOUR_ORDERS_GROUP_SECRET_123456", "POST", WorkerProtocolPaths.CLAIM,
                expiredTs, "nonce-expired", "orders", body);
        assertThatThrownBy(() -> auth.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, null,
                String.valueOf(expiredTs), "nonce-expired", "orders", expiredSig, body))
                .isInstanceOf(WorkerRequestException.class)
                .satisfies(ex -> {
                    WorkerRequestException wre = (WorkerRequestException) ex;
                    assertThat(wre.status()).isEqualTo(401);
                    assertThat(wre.code()).isEqualTo("AUTH_TIMESTAMP_EXPIRED");
                });

        // 6. 已配置专属密钥的组（orders）严禁回退使用 global-secret
        String globalSigForOrders = WorkerHmacSigner.sign(
                "YOUR_GLOBAL_HMAC_SECRET_123456", "POST", WorkerProtocolPaths.CLAIM,
                nowMs, "nonce-global-abuse", "orders", body);
        assertThatThrownBy(() -> auth.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, null,
                String.valueOf(nowMs), "nonce-global-abuse", "orders", globalSigForOrders, body))
                .isInstanceOf(WorkerRequestException.class)
                .satisfies(ex -> {
                    WorkerRequestException wre = (WorkerRequestException) ex;
                    assertThat(wre.status()).isEqualTo(401);
                    assertThat(wre.code()).isEqualTo("AUTH_INVALID_SIGNATURE");
                });

        // 7. 未配专属密钥的组（analytics）允许回退 global-secret 并强绑定 analytics
        String analyticsSig = WorkerHmacSigner.sign(
                "YOUR_GLOBAL_HMAC_SECRET_123456", "POST", WorkerProtocolPaths.CLAIM,
                nowMs, "nonce-analytics", "analytics", body);
        AuthenticatedWorker analytics = auth.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, null,
                String.valueOf(nowMs), "nonce-analytics", "analytics", analyticsSig, body);
        assertThat(analytics.boundWorkerGroup()).isEqualTo("analytics");

        // 8. 负时间戳与极值 Long.MIN_VALUE 防减法溢出绕过 -> 401 AUTH_TIMESTAMP_EXPIRED
        for (long badTs : new long[]{0L, -1L, Long.MIN_VALUE}) {
            String badTsSig = WorkerHmacSigner.sign(
                    "YOUR_ORDERS_GROUP_SECRET_123456", "POST", WorkerProtocolPaths.CLAIM,
                    badTs, "nonce-bad-ts-" + badTs, "orders", body);
            assertThatThrownBy(() -> auth.authenticate(
                    "POST", WorkerProtocolPaths.CLAIM, null,
                    String.valueOf(badTs), "nonce-bad-ts-" + badTs, "orders", badTsSig, body))
                    .isInstanceOf(WorkerRequestException.class)
                    .satisfies(ex -> {
                        WorkerRequestException wre = (WorkerRequestException) ex;
                        assertThat(wre.status()).isEqualTo(401);
                        assertThat(wre.code()).isEqualTo("AUTH_TIMESTAMP_EXPIRED");
                    });
        }
    }
}
