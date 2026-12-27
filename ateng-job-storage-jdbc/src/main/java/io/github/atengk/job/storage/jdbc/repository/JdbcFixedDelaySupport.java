package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 共享的 {@code FIXED_DELAY} 终态回填辅助类。
 *
 * <p>仅对 {@code trigger_source = 'SCHEDULED'} 且 {@code next_fire_at IS NULL} 的启用定义
 * 在终态结算同事务内按 {@code finishedAt + delayMs} 原子回填下一次触发时间。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcFixedDelaySupport {

    private static final String LOAD_FIXED_DELAY_TARGET_SQL = """
            SELECT e.definition_id, e.trigger_source, d.trigger_type, d.trigger_config, d.enabled, d.next_fire_at
            FROM ateng_job_execution e
            INNER JOIN ateng_job_definition d ON d.id = e.definition_id
            WHERE e.id = ?
            """;

    private static final String REARM_FIXED_DELAY_SQL = """
            UPDATE ateng_job_definition
            SET next_fire_at = ?, version = version + 1, updated_at = ?
            WHERE id = ? AND trigger_type = 'FIXED_DELAY' AND enabled = 1 AND next_fire_at IS NULL
            """;

    private JdbcFixedDelaySupport() {
    }

    public static void rearmIfNeeded(Connection conn,
                                     TriggerScheduleCalculator scheduleCalculator,
                                     String executionId,
                                     long finishedAt) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(LOAD_FIXED_DELAY_TARGET_SQL)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return;
                }
                if (!TriggerSource.SCHEDULED.name().equals(rs.getString("trigger_source"))) {
                    return;
                }
                TriggerType triggerType = TriggerType.valueOf(rs.getString("trigger_type"));
                if (triggerType != TriggerType.FIXED_DELAY || rs.getInt("enabled") != 1) {
                    return;
                }
                if (JdbcSupport.getNullableLong(rs, "next_fire_at") != null) {
                    return;
                }
                Long nextFireAt = scheduleCalculator.computeNextAfterCompletion(
                        triggerType, rs.getString("trigger_config"), finishedAt);
                if (nextFireAt == null) {
                    return;
                }
                String definitionId = rs.getString("definition_id");
                try (PreparedStatement updatePs = conn.prepareStatement(REARM_FIXED_DELAY_SQL)) {
                    updatePs.setLong(1, nextFireAt);
                    updatePs.setLong(2, finishedAt);
                    updatePs.setString(3, definitionId);
                    updatePs.executeUpdate();
                }
            }
        }
    }
}
