package io.github.atengk.job.sample.quickstart;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 订单超时关闭任务强类型入参 DTO（自动由 {@code victools} 推导 Draft 2020-12 JSON Schema）。
 *
 * @param orderId 订单编号
 * @param reason  超时关闭原因说明
 * @author Ateng
 * @since 2026-12-27
 */
public record OrderTimeoutParam(
        @NotBlank
        @Size(max = 64)
        @JsonPropertyDescription("业务订单号")
        String orderId,
        @NotBlank
        @JsonPropertyDescription("关闭原因")
        String reason
) {
}
