package io.github.atengk.job.admin.dto;

import java.util.List;

/**
 * 排除日历批量 JSON 导入结果响应体（{@code POST /calendars/import}）。
 *
 * @param tenantId 实际导入的目标租户域（普通租户或 {@code global}）
 * @param total    本批提交条目总数
 * @param created  新建条数
 * @param updated  覆盖更新条数
 * @param skipped  因 {@code overwrite=false} 且同键已存在而跳过的条数
 * @param items    已落库生效的日历详情列表
 * @author Ateng
 * @since 2026-12-29
 */
public record ImportCalendarsResponse(
        String tenantId,
        int total,
        int created,
        int updated,
        int skipped,
        List<ExclusionCalendarResponse> items
) {

    public ImportCalendarsResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
