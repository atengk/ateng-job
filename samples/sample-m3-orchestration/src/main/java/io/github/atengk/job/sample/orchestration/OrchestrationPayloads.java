package io.github.atengk.job.sample.orchestration;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/**
 * M3 综合编排示例的参数与分片载荷不可变契约集合（自动生成 Draft 2020-12 JSON Schema 供控制台动态表单渲染）。
 *
 * @author Ateng
 * @since 2026-12-31
 */
public final class OrchestrationPayloads {

    private OrchestrationPayloads() {
    }

    /**
     * {@code DynamicSharding} 日终对账总批次入参。
     *
     * @param batchId         业务批次编号（用于全链路日志检索关键字关联）
     * @param shardCount      动态拆分的分片总数（范围 1..64）
     * @param recordsPerShard 每个分片处理的基准流水笔数
     */
    public record DailyReconcileParams(
            @NotBlank String batchId,
            @Min(1) @Max(64) int shardCount,
            @Min(10) @Max(100000) int recordsPerShard
    ) {
    }

    /**
     * {@code DynamicSharding} 单个区域对账分片载荷（由 {@code map()} 产出并由多台 {@code etl} 节点并发消费）。
     *
     * @param batchId     所属对账批次号
     * @param shardIndex  分片序号（从 0 开始）
     * @param region      区域分区标识
     * @param recordCount 本分片待核对流水条数
     * @param amountCents 本分片基准核对金额（分）
     */
    public record ReconcileShardPayload(
            String batchId,
            int shardIndex,
            String region,
            int recordCount,
            long amountCents
    ) {
    }

    /**
     * 跨微服务工作流起点 {@code batch-extract} 入参。
     *
     * @param batchId     工作流批次号（写入日志并透传至下游节点）
     * @param totalAmount 本次清结算总金额（单位：元，>= 100000 进入大额风控路径）
     * @param currency    币种代码（默认 {@code CNY}）
     * @param vip         是否重点商户批次（供 CEL 沙箱表达式组合判定）
     */
    public record BatchExtractParams(
            @NotBlank String batchId,
            @Min(1) long totalAmount,
            @NotBlank String currency,
            boolean vip
    ) {
    }

    /**
     * 风控评分节点 {@code risk-score-eval} 入参（由工作流 {@code ${nodes.extract.output.*}} 模板渲染注入）。
     */
    public record RiskScoreParams(
            @NotBlank String batchId,
            @Min(1) long totalAmount,
            boolean vip
    ) {
    }

    /**
     * 深度合规复核节点 {@code risk-compliance-review} 入参（CEL 命中高风险分支后执行）。
     */
    public record ComplianceReviewParams(
            @NotBlank String batchId,
            @Min(0) @Max(100) int riskScore,
            String level
    ) {
    }

    /**
     * 结算通道执行节点（{@code small-auto-settle} / {@code fast-settle} / {@code settlement-payout}）通用入参。
     */
    public record SettlementPayoutParams(
            @NotBlank String batchId,
            @Min(1) long totalAmount,
            String channel,
            Integer riskScore,
            String complianceTicket
    ) {
    }

    /**
     * 菱形汇聚终态报告节点 {@code settlement-final-report} 入参（{@code joinPolicy=ALL_ACTIVE_SUCCESS}）。
     */
    public record FinalReportParams(
            @NotBlank String batchId,
            @Min(1) long totalAmount,
            String payoutRef,
            String fastTrackRef,
            String smallRef
    ) {
    }
}
