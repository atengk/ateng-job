package io.github.atengk.job.admin.dto;

import java.util.List;

/**
 * 年度节假日 / 业务排除日历批量 JSON 导入请求体（{@code POST /calendars/import}）。
 *
 * @param overwrite 同键已存在时是否覆盖更新（缺省 {@code true}；为 {@code false} 时跳过已有项）
 * @param global    是否导入至平台级 {@code global} 公共域（为 {@code true} 时须具备 {@code ateng-job:tenant:admin}）
 * @param calendars 待导入的排除日历清单（单批 1..500 条）
 * @author Ateng
 * @since 2026-12-29
 */
public record ImportCalendarsRequest(
        Boolean overwrite,
        Boolean global,
        List<CalendarExportResponse.CalendarBundleItem> calendars
) {
}
