package io.github.atengk.job.sample.distributed;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/**
 * {@code orders} 工作组订单履约任务入参 DTO（启动期自动经 {@code victools} 生成 Draft 2020-12 JSON Schema
 * 并跨库上报至 {@code ateng-job-server} 驱动控制台动态表单）。
 *
 * @param orderNo   业务订单号（必填）
 * @param batchSize 履约批次大小（最小 1）
 * @param channel   履约渠道标识（可选，默认 {@code web}）
 * @author Ateng
 * @since 2026-12-30
 */
public record OrderFulfillmentParams(
        @NotBlank @JsonPropertyDescription("业务订单编号，例如 ORD-2026-0001") String orderNo,
        @Min(1) @JsonPropertyDescription("单次履约处理的商品明细数，最小为 1") int batchSize,
        @JsonPropertyDescription("业务下单渠道，例如 web / app / openapi") String channel
) {
}
