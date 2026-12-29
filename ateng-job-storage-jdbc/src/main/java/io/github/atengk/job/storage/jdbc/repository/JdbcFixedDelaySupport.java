package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.calendar.ExclusionCalendarEvaluator;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.JobJsonCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 共享的 {@code FIXED_DELAY} 终态回填辅助类。
 *
 * <p>仅对 {@code trigger_source = 'SCHEDULED'} 且 {@code next_fire_at IS NULL} 的启用定义
 * 在终态结算同事务内按 {@code finishedAt + delayMs}（叠加可选 {@code ExclusionCalendar} 跳过排除窗口）
 * 原子回填下一次触发时间；若命中 366 天 / 1000 次探查上限则记录告警日志并保持暂停。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcFixedDelaySupport {

    private static final Logger log = LoggerFactory.getLogger(JdbcFixedDelaySupport.class);

    private static final String LOAD_FIXED_DELAY_TARGET_SQL = """
            SELECT e.definition_id, e.trigger_source,
                   d.tenant_id, d.definition_key, d.trigger_type, d.trigger_config,
                   d.calendar_key, d.enabled, d.next_fire_at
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
                                     JobJsonCodec jsonCodec,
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
                String tenantId = rs.getString("tenant_id");
                String definitionKey = rs.getString("definition_key");
                String calendarKey = rs.getString("calendar_key");
                ExclusionCalendarEvaluator evaluator = JdbcCalendarSupport.resolveEvaluator(
                        conn, tenantId, calendarKey, jsonCodec).orElse(null);

                TriggerScheduleCalculator.ProbeResult probe = scheduleCalculator.probeNextAfterCompletion(
                        triggerType, rs.getString("trigger_config"), finishedAt, evaluator);
                if (probe.limitExceeded()) {
                    log.warn("ateng-job FIXED_DELAY 终态回填命中排除日历 366 天 / 1000 次探查上限，已暂停自动推进: "
                            + "tenantId={}, definitionKey={}, calendarKey={}", tenantId, definitionKey, calendarKey);
                }
                if (probe.nextFireAt() == null) {
                    return;
                }
                String definitionId = rs.getString("definition_id");
                try (PreparedStatement updatePs = conn.prepareStatement(REARM_FIXED_DELAY_SQL)) {
                    updatePs.setLong(1, probe.nextFireAt());
                    updatePs.setLong(2, finishedAt);
                    updatePs.setString(3, definitionId);
                    updatePs.executeUpdate();
                }
            }
        }
    }
}
