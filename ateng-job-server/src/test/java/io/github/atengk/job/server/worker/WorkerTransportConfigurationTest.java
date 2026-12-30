package io.github.atengk.job.server.worker;

import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;
import io.github.atengk.job.transport.http.protocol.WorkerHmacSigner;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link WorkerTransportConfiguration} 按工作组环境变量映射 HMAC 密钥的两阶段解析与启动守卫去重单元测试。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class WorkerTransportConfigurationTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-30T08:00:00Z");

    @Test
    void registersHyphenAliasAlongsidePrimaryKeyForUnderscoreEnvVar() {
        WorkerAuthProperties source = new WorkerAuthProperties();
        source.setMode(WorkerAuthMode.HMAC_SHA256);

        MockEnvironment env = new MockEnvironment()
                .withProperty("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_ORDERS", "YOUR_ORDERS_SECRET_32_CHARS_0001")
                .withProperty("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS", "YOUR_COMBO_SECRET_32_CHARS_00001")
                .withProperty("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_ORDER_PAY_WORKERS", "YOUR_PAY_SECRET_32_CHARS_0000001")
                .withProperty("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_BLANK_GROUP", "   ")
                .withProperty("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_", "YOUR_IGNORED_EMPTY_SUFFIX_SECRET");

        WorkerTransportConfiguration.ResolvedWorkerAuth resolved =
                WorkerTransportConfiguration.resolveWorkerAuth(source, env);
        Map<String, String> groupSecrets = resolved.properties().getHmac().getGroupSecrets();

        assertThat(groupSecrets)
                .containsEntry("orders", "YOUR_ORDERS_SECRET_32_CHARS_0001")
                .containsEntry("combo_workers", "YOUR_COMBO_SECRET_32_CHARS_00001")
                .containsEntry("combo-workers", "YOUR_COMBO_SECRET_32_CHARS_00001")
                .containsEntry("order_pay_workers", "YOUR_PAY_SECRET_32_CHARS_0000001")
                .containsEntry("order-pay-workers", "YOUR_PAY_SECRET_32_CHARS_0000001")
                .doesNotContainKeys("blank_group", "blank-group", "");
        assertThat(resolved.envHyphenAliases())
                .containsExactlyEntriesOf(Map.of(
                        "combo_workers", "combo-workers",
                        "order_pay_workers", "order-pay-workers"
                ));

        // 结合 WorkerMachineAuthenticator 验证连字符工作组与原下划线工作组均可验签放行，未授权工作组保持 403 拦截
        WorkerMachineAuthenticator authenticator =
                new WorkerMachineAuthenticator(resolved.properties(), Clock.fixed(BASE_TIME, ZoneOffset.UTC));
        long nowMs = BASE_TIME.toEpochMilli();
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

        for (String group : List.of("combo-workers", "combo_workers")) {
            String sig = WorkerHmacSigner.sign(
                    "YOUR_COMBO_SECRET_32_CHARS_00001", "POST", WorkerProtocolPaths.CLAIM, nowMs, "n-" + group, group, body);
            AuthenticatedWorker auth = authenticator.authenticate(
                    "POST", WorkerProtocolPaths.CLAIM, null, String.valueOf(nowMs), "n-" + group, group, sig, body);
            assertThat(auth.boundWorkerGroup()).isEqualTo(group);
        }

        String unknownSig = WorkerHmacSigner.sign(
                "YOUR_COMBO_SECRET_32_CHARS_00001", "POST", WorkerProtocolPaths.CLAIM, nowMs, "n-unknown", "unknown-group", body);
        assertThatThrownBy(() -> authenticator.authenticate(
                "POST", WorkerProtocolPaths.CLAIM, null, String.valueOf(nowMs), "n-unknown", "unknown-group", unknownSig, body))
                .isInstanceOf(WorkerRequestException.class)
                .satisfies(ex -> {
                    WorkerRequestException wre = (WorkerRequestException) ex;
                    assertThat(wre.status()).isEqualTo(403);
                    assertThat(wre.code()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                });
    }

    @Test
    void canonicalHyphenGroupSecretWinsOverEnvAliasWithoutBlockingUnderscoreKey() {
        WorkerAuthProperties source = new WorkerAuthProperties();
        source.setMode(WorkerAuthMode.HMAC_SHA256);
        source.getHmac().setGroupSecrets(Map.of("combo-workers", "YOUR_EXACT_HYPHEN_SECRET_32_CHARS"));

        MockEnvironment env = new MockEnvironment()
                .withProperty("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS",
                        "YOUR_ENV_UNDERSCORE_SECRET_32_CHARS");

        WorkerTransportConfiguration.ResolvedWorkerAuth resolved =
                WorkerTransportConfiguration.resolveWorkerAuth(source, env);

        assertThat(resolved.properties().getHmac().getGroupSecrets())
                .containsEntry("combo-workers", "YOUR_EXACT_HYPHEN_SECRET_32_CHARS")
                .containsEntry("combo_workers", "YOUR_ENV_UNDERSCORE_SECRET_32_CHARS");
        assertThat(resolved.envHyphenAliases()).isEmpty();
    }

    @Test
    void canonicalUnderscoreGroupSecretShadowsEnvVarAndSkipsStaleHyphenAlias() {
        WorkerAuthProperties source = new WorkerAuthProperties();
        source.setMode(WorkerAuthMode.HMAC_SHA256);
        source.getHmac().setGroupSecrets(Map.of("combo_workers", "YOUR_ROTATED_UNDERSCORE_SECRET_32"));

        MockEnvironment env = new MockEnvironment()
                .withProperty("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS",
                        "YOUR_STALE_OLD_ENV_SECRET_32_CHARS");

        WorkerTransportConfiguration.ResolvedWorkerAuth resolved =
                WorkerTransportConfiguration.resolveWorkerAuth(source, env);

        assertThat(resolved.properties().getHmac().getGroupSecrets())
                .containsExactlyEntriesOf(Map.of("combo_workers", "YOUR_ROTATED_UNDERSCORE_SECRET_32"));
        assertThat(resolved.properties().getHmac().getGroupSecrets()).doesNotContainKey("combo-workers");
        assertThat(resolved.envHyphenAliases()).isEmpty();
    }

    @Test
    void exactHyphenEnvVarBeatsDerivedAliasRegardlessOfPropertyOrder() {
        WorkerAuthProperties source = new WorkerAuthProperties();
        source.setMode(WorkerAuthMode.HMAC_SHA256);

        // 1. 下划线键排在精确连字符键之前
        Map<String, Object> underscoreFirst = new LinkedHashMap<>();
        underscoreFirst.put("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS",
                "YOUR_UNDERSCORE_ENV_SECRET_32_CH");
        underscoreFirst.put("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO-WORKERS",
                "YOUR_EXACT_HYPHEN_ENV_SECRET_32C");
        MockEnvironment env1 = new MockEnvironment();
        env1.getPropertySources().addFirst(new MapPropertySource("order1", underscoreFirst));

        WorkerTransportConfiguration.ResolvedWorkerAuth resolved1 =
                WorkerTransportConfiguration.resolveWorkerAuth(source, env1);
        assertThat(resolved1.properties().getHmac().getGroupSecrets())
                .containsEntry("combo_workers", "YOUR_UNDERSCORE_ENV_SECRET_32_CH")
                .containsEntry("combo-workers", "YOUR_EXACT_HYPHEN_ENV_SECRET_32C");
        assertThat(resolved1.envHyphenAliases()).isEmpty();

        // 2. 精确连字符键排在下划线键之前
        Map<String, Object> hyphenFirst = new LinkedHashMap<>();
        hyphenFirst.put("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO-WORKERS",
                "YOUR_EXACT_HYPHEN_ENV_SECRET_32C");
        hyphenFirst.put("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS",
                "YOUR_UNDERSCORE_ENV_SECRET_32_CH");
        MockEnvironment env2 = new MockEnvironment();
        env2.getPropertySources().addFirst(new MapPropertySource("order2", hyphenFirst));

        WorkerTransportConfiguration.ResolvedWorkerAuth resolved2 =
                WorkerTransportConfiguration.resolveWorkerAuth(source, env2);
        assertThat(resolved2.properties().getHmac().getGroupSecrets())
                .containsEntry("combo_workers", "YOUR_UNDERSCORE_ENV_SECRET_32_CH")
                .containsEntry("combo-workers", "YOUR_EXACT_HYPHEN_ENV_SECRET_32C");
        assertThat(resolved2.envHyphenAliases()).isEmpty();
    }

    @Test
    void higherPriorityPropertySourceWinsForSameEnvKey() {
        WorkerAuthProperties source = new WorkerAuthProperties();
        source.setMode(WorkerAuthMode.HMAC_SHA256);

        MockEnvironment env = new MockEnvironment();
        env.getPropertySources().addLast(new MapPropertySource("low", Map.of(
                "ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS",
                "YOUR_LOW_PRIORITY_SECRET_32_CHARS"
        )));
        env.getPropertySources().addFirst(new MapPropertySource("high", Map.of(
                "ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS",
                "YOUR_HIGH_PRIORITY_SECRET_32_CHAR"
        )));

        WorkerAuthProperties effective = WorkerTransportConfiguration.resolveEffectiveAuthProperties(source, env);
        assertThat(effective.getHmac().getGroupSecrets())
                .containsEntry("combo_workers", "YOUR_HIGH_PRIORITY_SECRET_32_CHAR")
                .containsEntry("combo-workers", "YOUR_HIGH_PRIORITY_SECRET_32_CHAR");
    }

    @Test
    void collectWeakGroupSecretLabelsDeduplicatesDerivedAliasAndPreservesDistinctGroups() {
        WorkerAuthProperties envOnlySource = new WorkerAuthProperties();
        envOnlySource.setMode(WorkerAuthMode.HMAC_SHA256);
        MockEnvironment envWithWeakAndStrong = new MockEnvironment()
                .withProperty("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS", "short-secret")
                .withProperty("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_STRONG_GROUP",
                        "YOUR_STRONG_HMAC_SECRET_32_CHARS");

        WorkerTransportConfiguration.ResolvedWorkerAuth resolvedSingle =
                WorkerTransportConfiguration.resolveWorkerAuth(envOnlySource, envWithWeakAndStrong);
        assertThat(WorkerTransportConfiguration.collectWeakGroupSecretLabels(resolvedSingle))
                .containsExactly("combo_workers（及别名 combo-workers）");

        // 若规范属性显式配置了独立的弱连字符密钥，则两个独立来源各自保留告警
        WorkerAuthProperties distinctSource = new WorkerAuthProperties();
        distinctSource.setMode(WorkerAuthMode.HMAC_SHA256);
        distinctSource.getHmac().setGroupSecrets(Map.of("combo-workers", "short-hyphen"));
        MockEnvironment envDistinct = new MockEnvironment()
                .withProperty("ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS", "short-under");

        WorkerTransportConfiguration.ResolvedWorkerAuth resolvedDistinct =
                WorkerTransportConfiguration.resolveWorkerAuth(distinctSource, envDistinct);
        assertThat(WorkerTransportConfiguration.collectWeakGroupSecretLabels(resolvedDistinct))
                .containsExactly("combo-workers", "combo_workers");
    }
}
