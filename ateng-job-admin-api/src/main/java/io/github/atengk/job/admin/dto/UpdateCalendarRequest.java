package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.ExclusionCalendarRules;

/**
 * 控制面乐观锁更新 {@code ExclusionCalendar} 请求体（{@code PUT /calendars/{key}}）。
 *
 * @param displayName 新展示名称，为空保留原值
 * @param description 新说明，为 {@code null} 保留原值，空白清空
 * @param zoneId      新显式 IANA 时区 ID，为空保留原值
 * @param rules       新结构化排除规则对象（与 {@code rulesJson} 二选一，优先 {@code rules}）
 * @param rulesJson   新结构化排除规则 JSON 字符串
 * @param version     乐观锁版本号（必填）
 * @param global      是否操作平台级 {@code global} 公共域（为 {@code true} 时须具备 {@code ateng-job:tenant:admin}）
 * @author Ateng
 * @since 2026-12-29
 */
public record UpdateCalendarRequest(
        String displayName,
        String description,
        String zoneId,
        ExclusionCalendarRules rules,
        String rulesJson,
        Long version,
        Boolean global
) {
}
