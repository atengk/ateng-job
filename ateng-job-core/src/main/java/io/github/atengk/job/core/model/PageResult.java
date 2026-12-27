package io.github.atengk.job.core.model;

import java.util.List;

/**
 * 控制面与存储层统一标准分页返回结果。
 *
 * @param page  1-based 当前页码
 * @param size  每页条数上限
 * @param total 满足条件的总记录数
 * @param items 当前页不可变记录列表
 * @param <T>   元素类型
 * @author Ateng
 * @since 2026-12-27
 */
public record PageResult<T>(int page, int size, long total, List<T> items) {

    public PageResult {
        if (page < 1) {
            throw new IllegalArgumentException("PageResult.page 必须大于等于 1");
        }
        if (size < 1) {
            throw new IllegalArgumentException("PageResult.size 必须大于等于 1");
        }
        if (total < 0) {
            throw new IllegalArgumentException("PageResult.total 不能为负数");
        }
        items = items == null ? List.of() : List.copyOf(items);
    }

    /**
     * 构造空分页结果。
     *
     * @param page 当前页码
     * @param size 每页上限
     * @param <T>  元素类型
     * @return 空结果
     */
    public static <T> PageResult<T> empty(int page, int size) {
        return new PageResult<>(Math.max(1, page), Math.max(1, size), 0L, List.of());
    }
}
