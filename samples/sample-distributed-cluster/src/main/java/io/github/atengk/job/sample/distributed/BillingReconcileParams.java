package io.github.atengk.job.sample.distributed;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import jakarta.validation.constraints.NotBlank;

/**
 * {@code billing} 工作组账单日终对账任务入参 DTO（用于演示多 {@code WorkerGroup} 隔离与独立 Schema 上报）。
 *
 * @param accountDate 对账账期（格式 {@code YYYY-MM-DD}）
 * @param currency    结算币种（如 {@code CNY} / {@code USD}）
 * @author Ateng
 * @since 2026-12-30
 */
public record BillingReconcileParams(
        @NotBlank @JsonPropertyDescription("对账业务日期（YYYY-MM-DD）") String accountDate,
        @NotBlank @JsonPropertyDescription("结算币种代码，例如 CNY 或 USD") String currency
) {
}
