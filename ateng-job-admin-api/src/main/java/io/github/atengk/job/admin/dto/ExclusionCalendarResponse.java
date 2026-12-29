package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.calendar.ExclusionCalendarEvaluator;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.spi.JobJsonCodec;

/**
 * 控制面 {@code ExclusionCalendar} 响应 DTO。
 *
 * @param id                         主键 UUIDv7
 * @param tenantId                   所属租户隔离域（含 {@code default} 与平台公共域 {@code global}）
 * @param calendarKey                排除日历业务键
 * @param displayName                展示名称
 * @param description                业务说明，可为空
 * @param zoneId                     显式 IANA 时区 ID
 * @param rules                      结构化排除规则对象
 * @param rulesJson                  归一化后的排除规则 JSON 文本
 * @param readOnly                   当前请求主体对该日历是否仅具只读权限（如普通租户查看 {@code global} 日历）
 * @param referencingDefinitionCount 当前有效引用该日历的 {@code JobDefinition} 数量
 * @param updatedBy                  最近修改操作人
 * @param version                    乐观锁版本号
 * @param createdAt                  创建 UTC 毫秒时间戳
 * @param updatedAt                  更新 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-29
 */
public record ExclusionCalendarResponse(
        String id,
        String tenantId,
        String calendarKey,
        String displayName,
        String description,
        String zoneId,
        ExclusionCalendarRules rules,
        String rulesJson,
        boolean readOnly,
        long referencingDefinitionCount,
        String updatedBy,
        long version,
        long createdAt,
        long updatedAt
) {

    public static ExclusionCalendarResponse from(ExclusionCalendar calendar,
                                                 JobJsonCodec jsonCodec,
                                                 boolean readOnly,
                                                 long referencingDefinitionCount) {
        ExclusionCalendarRules parsedRules = ExclusionCalendarEvaluator.parseRulesJson(calendar.rulesJson(), jsonCodec);
        return new ExclusionCalendarResponse(
                calendar.id(),
                calendar.tenantId(),
                calendar.calendarKey(),
                calendar.displayName(),
                calendar.description(),
                calendar.zoneId(),
                parsedRules,
                calendar.rulesJson(),
                readOnly,
                referencingDefinitionCount,
                calendar.updatedBy(),
                calendar.version(),
                calendar.createdAt(),
                calendar.updatedAt()
        );
    }
}
