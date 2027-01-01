package io.github.atengk.job.server.token;

import io.github.atengk.job.admin.exception.AdminBadRequestException;
import io.github.atengk.job.admin.exception.AdminConflictException;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.server.ServerAuthMode;
import io.github.atengk.job.server.ServerAuthProperties;
import io.github.atengk.job.server.ServerAuthProvider;
import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 托管 {@code AccessToken} 存储、服务安全护栏与 {@link ServerAuthProvider} 协同行为测试（ADR-0014）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class ServerAccessTokenServiceAndAuthTest {

    private MutableClock clock;
    private JdbcAccessTokenStore store;
    private ServerAccessTokenService service;
    private ServerAuthProvider authProvider;
    private AccessTokenAuthContext rootCtx;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2027-01-01T00:00:00Z"));
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:tok_svc_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        DataSourceConnectionProvider connProvider = new DataSourceConnectionProvider(ds);
        H2Dialect dialect = new H2Dialect();
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(connProvider, dialect, clock, new SchemaMigrationConfig(true));
        migrator.migrate();
        migrator.applyAdditionalMigration(new ServerAuthSchemaMigrationProvider());

        store = new JdbcAccessTokenStore(connProvider, dialect, new DefaultJobJsonCodec());

        ServerAuthProperties props = new ServerAuthProperties();
        props.getAuth().setMode(ServerAuthMode.ACCESS_TOKEN);
        props.getAuth().setStaticToken("YOUR_ROOT_BOOTSTRAP_TOKEN_MIN_32_CHARS");
        props.getAuth().setStaticTokenPrincipalId("root-admin");
        props.getAuth().setStaticTokenDisplayName("Bootstrap Root");

        service = new ServerAccessTokenService(store, props, clock);
        authProvider = new ServerAuthProvider(props, store, clock);

        MockHttpServletRequest rootReq = requestWithBearer("YOUR_ROOT_BOOTSTRAP_TOKEN_MIN_32_CHARS");
        JobPrincipal rootPrincipal = authProvider.resolve(rootReq).orElseThrow();
        assertThat(authProvider.canManageAccessTokens(rootReq, rootPrincipal)).isTrue();
        rootCtx = (AccessTokenAuthContext) rootReq.getAttribute(ServerAuthProvider.REQUEST_AUTH_CONTEXT_ATTR);
        assertThat(rootCtx.bootstrapRoot()).isTrue();
    }

    @Test
    void fullLifecycleAuthThrottledLastUsedAndImmediateRevocation() {
        long expiresAt = clock.millis() + Duration.ofHours(1).toMillis();
        CreateAccessTokenResponse created = service.create(rootCtx, new CreateAccessTokenRequest(
                "demo-viewer",
                "Public Demo Viewer",
                List.of("ateng-job:read", "ateng-job:log:read"),
                List.of("demo", "sandbox"),
                false,
                "公网只读体验凭据 100%_demo",
                expiresAt
        ));

        String plain = created.plainTextToken();
        assertThat(plain).startsWith("ajk_").hasSize(47);
        assertThat(created.token().tokenPrefix()).isEqualTo(plain.substring(0, 12));
        assertThat(created.token().status()).isEqualTo(AccessTokenStatus.ACTIVE);
        assertThat(created.token().permissions()).containsExactly("ateng-job:log:read", "ateng-job:read");
        assertThat(created.token().allowedWorkerGroups()).containsExactly("demo", "sandbox");
        assertThat(created.token().canManageTokens()).isFalse();

        // 1. 校验数据库仅存哈希不存明文
        AccessTokenRecord persisted = store.findById(created.token().id()).orElseThrow();
        assertThat(persisted.tokenHash()).isEqualTo(ServerAccessTokenCrypto.sha256Hex(plain));
        assertThat(persisted.tokenHash()).doesNotContain(plain);

        // 2. 首次认证成功并记录 lastUsedAt
        long t0 = clock.millis();
        MockHttpServletRequest req1 = requestWithBearer(plain);
        JobPrincipal principal = authProvider.resolve(req1).orElseThrow();
        assertThat(principal.userId()).isEqualTo("demo-viewer");
        assertThat(principal.displayName()).isEqualTo("Public Demo Viewer");
        assertThat(principal.permissions()).containsExactlyInAnyOrder(JobPermission.READ, JobPermission.LOG_READ);
        assertThat(principal.allowedWorkerGroups()).containsExactlyInAnyOrder("demo", "sandbox");
        assertThat(authProvider.canManageAccessTokens(req1, principal)).isFalse();
        assertThat(store.findById(created.token().id()).orElseThrow().lastUsedAt()).isEqualTo(t0);

        // 3. 2 分钟内重复请求受 5 分钟节流保护，不重复写库
        clock.advance(Duration.ofMinutes(2));
        assertThat(authProvider.resolve(requestWithBearer(plain))).isPresent();
        assertThat(store.findById(created.token().id()).orElseThrow().lastUsedAt()).isEqualTo(t0);

        // 4. 超过 5 分钟再次请求时刷新 lastUsedAt
        clock.advance(Duration.ofMinutes(4));
        long t6 = clock.millis();
        assertThat(authProvider.resolve(requestWithBearer(plain))).isPresent();
        assertThat(store.findById(created.token().id()).orElseThrow().lastUsedAt()).isEqualTo(t6);

        // 5. 在线编辑不改密钥且保留原 principalId；尝试修改 principalId 必拒
        assertThatThrownBy(() -> service.update(rootCtx, created.token().id(), new UpdateAccessTokenRequest(
                "another-principal",
                "Renamed",
                List.of("ateng-job:read"),
                List.of("demo"),
                false,
                null,
                expiresAt
        ))).isInstanceOf(AdminBadRequestException.class).hasMessageContaining("principalId");

        AccessTokenItemResponse updated = service.update(rootCtx, created.token().id(), new UpdateAccessTokenRequest(
                "demo-viewer",
                "Public Demo Viewer v2",
                List.of("ateng-job:read"),
                List.of("demo"),
                false,
                "更新备注",
                expiresAt
        ));
        assertThat(updated.displayName()).isEqualTo("Public Demo Viewer v2");
        assertThat(updated.permissions()).containsExactly("ateng-job:read");
        assertThat(updated.allowedWorkerGroups()).containsExactly("demo");

        // 6. 同 principalId 支持签发第二条令牌实现无停机轮换
        CreateAccessTokenResponse rotated = service.create(rootCtx, new CreateAccessTokenRequest(
                "demo-viewer",
                "Public Demo Viewer New",
                List.of("ateng-job:read"),
                List.of("demo"),
                false,
                null,
                null
        ));
        assertThat(authProvider.resolve(requestWithBearer(rotated.plainTextToken()))).isPresent();

        // 7. 吊销旧令牌后立刻 0 秒失效，新令牌不受影响，已吊销令牌不可再次编辑
        AccessTokenItemResponse revoked = service.revoke(rootCtx, created.token().id());
        assertThat(revoked.status()).isEqualTo(AccessTokenStatus.REVOKED);
        assertThat(revoked.revokedBy()).isEqualTo("root-admin");
        assertThat(authProvider.resolve(requestWithBearer(plain))).isEmpty();
        assertThat(authProvider.resolve(requestWithBearer(rotated.plainTextToken()))).isPresent();

        assertThatThrownBy(() -> service.update(rootCtx, created.token().id(), new UpdateAccessTokenRequest(
                null, "Try Edit", List.of("ateng-job:read"), List.of(), false, null, null
        ))).isInstanceOf(AdminConflictException.class);
    }

    @Test
    void enforcesCanManageTokensHardInvariantSelfProtectionAndBootstrapRootProtection() {
        // 1. 非全权令牌禁止授予 canManageTokens
        assertThatThrownBy(() -> service.create(rootCtx, new CreateAccessTokenRequest(
                "partial-mgr", "Partial", List.of("ateng-job:read", "ateng-job:definition:write"),
                List.of(), true, null, null
        ))).isInstanceOf(AdminBadRequestException.class).hasMessageContaining("全部 6 项权限");

        // 2. 受限工作组令牌即使全权也禁止授予 canManageTokens
        assertThatThrownBy(() -> service.create(rootCtx, new CreateAccessTokenRequest(
                "scoped-mgr", "Scoped", List.of("*"),
                List.of("orders"), true, null, null
        ))).isInstanceOf(AdminBadRequestException.class).hasMessageContaining("不限制工作组");

        // 3. 空白工作组名防误提权拒绝
        assertThatThrownBy(() -> service.create(rootCtx, new CreateAccessTokenRequest(
                "bad-group", "Bad", List.of("ateng-job:read"),
                List.of("  "), false, null, null
        ))).isInstanceOf(AdminBadRequestException.class).hasMessageContaining("空白工作组");

        // 4. 未知权限码拒绝
        assertThatThrownBy(() -> service.create(rootCtx, new CreateAccessTokenRequest(
                "bad-perm", "Bad", List.of("ateng-job:unknown"),
                List.of(), false, null, null
        ))).isInstanceOf(AdminBadRequestException.class).hasMessageContaining("未知权限原子");

        // 5. 全权且不限工作组允许授予 canManageTokens
        CreateAccessTokenResponse mgrA = service.create(rootCtx, new CreateAccessTokenRequest(
                "ops-alice", "Alice", List.of("*"), List.of(), true, "平台运维 A", null
        ));
        MockHttpServletRequest aliceReq = requestWithBearer(mgrA.plainTextToken());
        JobPrincipal alicePrincipal = authProvider.resolve(aliceReq).orElseThrow();
        assertThat(authProvider.canManageAccessTokens(aliceReq, alicePrincipal)).isTrue();
        AccessTokenAuthContext aliceCtx =
                (AccessTokenAuthContext) aliceReq.getAttribute(ServerAuthProvider.REQUEST_AUTH_CONTEXT_ATTR);

        // 6. 非根管理员禁止自吊销与取消自身管理权，也禁止操作引导根令牌
        assertThatThrownBy(() -> service.revoke(aliceCtx, mgrA.token().id()))
                .isInstanceOf(AccessTokenForbiddenException.class)
                .hasMessageContaining("禁止吊销当前请求正在使用的访问令牌");

        assertThatThrownBy(() -> service.update(aliceCtx, mgrA.token().id(), new UpdateAccessTokenRequest(
                null, "Alice", List.of("*"), List.of(), false, null, null
        ))).isInstanceOf(AccessTokenForbiddenException.class)
                .hasMessageContaining("禁止取消当前请求自身令牌的管理权");

        assertThatThrownBy(() -> service.revoke(aliceCtx, ServerAccessTokenService.BOOTSTRAP_ROOT_VIRTUAL_ID))
                .isInstanceOf(AccessTokenForbiddenException.class)
                .hasMessageContaining("引导根令牌");

        // 7. 管理员可以正常签发并吊销其他令牌；普通只读令牌调用管理接口返回 403
        CreateAccessTokenResponse viewer = service.create(aliceCtx, new CreateAccessTokenRequest(
                "ops-viewer", "Viewer", List.of("ateng-job:read"), List.of("orders"), false, null, null
        ));
        MockHttpServletRequest viewerReq = requestWithBearer(viewer.plainTextToken());
        authProvider.resolve(viewerReq).orElseThrow();
        AccessTokenAuthContext viewerCtx =
                (AccessTokenAuthContext) viewerReq.getAttribute(ServerAuthProvider.REQUEST_AUTH_CONTEXT_ATTR);

        assertThatThrownBy(() -> service.list(viewerCtx, null, null, 1, 20))
                .isInstanceOf(AccessTokenForbiddenException.class);
        assertThat(service.revoke(aliceCtx, viewer.token().id()).status()).isEqualTo(AccessTokenStatus.REVOKED);
    }

    @Test
    void filtersByActiveExpiredRevokedStatusAndEscapedKeyword() {
        long shortExpire = clock.millis() + Duration.ofMinutes(10).toMillis();
        CreateAccessTokenResponse willExpire = service.create(rootCtx, new CreateAccessTokenRequest(
                "temp_100%_bot", "Temp Bot", List.of("ateng-job:read"), List.of(), false, "CI 临时凭据", shortExpire
        ));
        CreateAccessTokenResponse active = service.create(rootCtx, new CreateAccessTokenRequest(
                "steady-ops", "Steady Ops", List.of("ateng-job:read"), List.of(), false, "常驻只读", null
        ));
        CreateAccessTokenResponse revoked = service.create(rootCtx, new CreateAccessTokenRequest(
                "old-ops", "Old Ops", List.of("ateng-job:read"), List.of(), false, "已交接", null
        ));
        service.revoke(rootCtx, revoked.token().id());

        // 推进时钟至过期边界，触发 EXPIRED
        clock.advance(Duration.ofMinutes(10));
        assertThat(authProvider.resolve(requestWithBearer(willExpire.plainTextToken()))).isEmpty();

        AccessTokenListResponse activeList = service.list(rootCtx, AccessTokenStatus.ACTIVE, null, 1, 20);
        assertThat(activeList.total()).isEqualTo(1);
        assertThat(activeList.items()).extracting(AccessTokenItemResponse::id).containsExactly(active.token().id());

        AccessTokenListResponse expiredList = service.list(rootCtx, AccessTokenStatus.EXPIRED, null, 1, 20);
        assertThat(expiredList.total()).isEqualTo(1);
        assertThat(expiredList.items()).extracting(AccessTokenItemResponse::id).containsExactly(willExpire.token().id());

        AccessTokenListResponse revokedList = service.list(rootCtx, AccessTokenStatus.REVOKED, null, 1, 20);
        assertThat(revokedList.total()).isEqualTo(1);
        assertThat(revokedList.items()).extracting(AccessTokenItemResponse::id).containsExactly(revoked.token().id());

        // 验证 LIKE 特殊字符转义（% 不应匹配全部行）
        AccessTokenListResponse escapedSearch = service.list(rootCtx, null, "100%_bot", 1, 20);
        assertThat(escapedSearch.total()).isEqualTo(1);
        assertThat(escapedSearch.items().get(0).principalId()).isEqualTo("temp_100%_bot");
    }

    @Test
    void enforcesDefenseInDepthOnTamperedCanManageFlagAndZeroDelayMultiReplicaRevocation() {
        // 1. 构造被手工篡改 can_manage_tokens=true 但缺少全权/受限工作组的底层记录，验证认证读路径纵深拒授管理权
        String tamperedPlain = ServerAccessTokenCrypto.generatePlainToken();
        AccessTokenRecord tamperedRecord = new AccessTokenRecord(
                UUID.randomUUID().toString(),
                "tampered-viewer",
                "Tampered Viewer",
                ServerAccessTokenCrypto.extractPublicPrefix(tamperedPlain),
                ServerAccessTokenCrypto.sha256Hex(tamperedPlain),
                java.util.Set.of(JobPermission.READ),
                java.util.Set.of("demo"),
                true,
                "模拟绕过 API 直接改表",
                null,
                null,
                null,
                null,
                "db-admin",
                clock.millis(),
                "db-admin",
                clock.millis()
        );
        store.insert(tamperedRecord);

        MockHttpServletRequest tamperedReq = requestWithBearer(tamperedPlain);
        JobPrincipal tamperedPrincipal = authProvider.resolve(tamperedReq).orElseThrow();
        assertThat(authProvider.canManageAccessTokens(tamperedReq, tamperedPrincipal)).isFalse();

        // 2. 模拟双副本：副本 B 创建独立 ServerAuthProvider 共享同一数据库，副本 A 吊销后副本 B 0 秒失效
        ServerAuthProperties replicaProps = new ServerAuthProperties();
        replicaProps.getAuth().setMode(ServerAuthMode.ACCESS_TOKEN);
        replicaProps.getAuth().setStaticToken("YOUR_ROOT_BOOTSTRAP_TOKEN_MIN_32_CHARS");
        ServerAuthProvider replicaB = new ServerAuthProvider(replicaProps, store, clock);

        CreateAccessTokenResponse issued = service.create(rootCtx, new CreateAccessTokenRequest(
                "replica-user", "Replica User", List.of("ateng-job:read"), List.of(), false, null, null
        ));
        assertThat(replicaB.resolve(requestWithBearer(issued.plainTextToken()))).isPresent();
        service.revoke(rootCtx, issued.token().id());
        assertThat(replicaB.resolve(requestWithBearer(issued.plainTextToken()))).isEmpty();
    }

    private static MockHttpServletRequest requestWithBearer(String token) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        return req;
    }

    private static final class MutableClock extends Clock {

        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
