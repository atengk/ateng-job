package io.github.atengk.job.server.token;

import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import org.springframework.context.SmartLifecycle;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 独立 {@code ateng-job-server} 专属 {@code SERVER_AUTH_V001} 迁移生命周期协调器（ADR-0014）。
 *
 * <p>运行相位设置为 {@code DEFAULT_PHASE - 900}：紧随 {@code AtengJobLifecycle}（{@code DEFAULT_PHASE - 1000}）
 * 完成核心表迁移之后、早于嵌入式 Web 容器接收首条 HTTP 请求之前幂等建立 {@code ateng_job_access_token} 表；
 * 当 {@code ateng.job.schema.auto-migrate=false} 时自动跳过 DDL，保持 DBA 手动变更流程纯净。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public final class ServerAuthSchemaLifecycle implements SmartLifecycle {

    private final JdbcSchemaMigrator schemaMigrator;
    private final ServerAuthSchemaMigrationProvider migrationProvider;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public ServerAuthSchemaLifecycle(JdbcSchemaMigrator schemaMigrator,
                                     ServerAuthSchemaMigrationProvider migrationProvider) {
        this.schemaMigrator = Objects.requireNonNull(schemaMigrator, "schemaMigrator 不能为空");
        this.migrationProvider = Objects.requireNonNull(migrationProvider, "migrationProvider 不能为空");
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            schemaMigrator.applyAdditionalMigration(migrationProvider);
        } catch (Throwable ex) {
            running.set(false);
            throw ex;
        }
    }

    @Override
    public void stop() {
        running.set(false);
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE - 900;
    }
}
