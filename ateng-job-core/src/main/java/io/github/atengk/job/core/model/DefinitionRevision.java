package io.github.atengk.job.core.model;

import io.github.atengk.job.core.spi.JobJsonCodec;

import java.util.Objects;

/**
 * {@link JobDefinition} 受管配置 Append-Only 变更审计版本记录（对应 {@code ateng_job_definition_revision}）。
 *
 * @param id                   UUIDv7 主键
 * @param tenantId             租户隔离域标识
 * @param definitionId         所属 {@link JobDefinition#id()}
 * @param definitionKey        所属 {@link JobDefinition#definitionKey()}
 * @param revisionNo           定义内 1-based 单调递增版本号
 * @param action               变更动作类型
 * @param rollbackFromRevision 回滚源版本号（仅 {@link DefinitionRevisionAction#ROLLBACK} 时非空）
 * @param reason               可选变更原因
 * @param operator             操作人归因，可为空
 * @param snapshotJson         完整受管配置 JSON 快照（对应 {@link DefinitionRevisionSnapshot}）
 * @param diffSummary          结构化字段级 Diff 摘要 JSON（对应 {@link DefinitionRevisionDiff}），可为空
 * @param createdAt            创建 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-29
 */
public record DefinitionRevision(
        String id,
        String tenantId,
        String definitionId,
        String definitionKey,
        long revisionNo,
        DefinitionRevisionAction action,
        Long rollbackFromRevision,
        String reason,
        String operator,
        String snapshotJson,
        String diffSummary,
        long createdAt
) {

    public DefinitionRevision {
        Objects.requireNonNull(id, "id 不能为空");
        Objects.requireNonNull(tenantId, "tenantId 不能为空");
        Objects.requireNonNull(definitionId, "definitionId 不能为空");
        Objects.requireNonNull(definitionKey, "definitionKey 不能为空");
        if (revisionNo < 1L) {
            throw new IllegalArgumentException("revisionNo 必须 >= 1");
        }
        Objects.requireNonNull(action, "action 不能为空");
        Objects.requireNonNull(snapshotJson, "snapshotJson 不能为空");
    }

    /**
     * 使用指定 {@link JobJsonCodec} 解析 {@code snapshotJson} 为强类型 {@link DefinitionRevisionSnapshot}。
     *
     * @param jsonCodec JSON 编解码 SPI
     * @return 反序列化后的受管配置快照
     */
    public DefinitionRevisionSnapshot parseSnapshot(JobJsonCodec jsonCodec) {
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        return jsonCodec.fromJson(snapshotJson, DefinitionRevisionSnapshot.class);
    }

    /**
     * 使用指定 {@link JobJsonCodec} 解析 {@code diffSummary} 为强类型 {@link DefinitionRevisionDiff}；
     * 为空或空白时返回空差异。
     *
     * @param jsonCodec JSON 编解码 SPI
     * @return 结构化字段差异摘要
     */
    public DefinitionRevisionDiff parseDiff(JobJsonCodec jsonCodec) {
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        if (diffSummary == null || diffSummary.isBlank()) {
            return DefinitionRevisionDiff.empty();
        }
        DefinitionRevisionDiff parsed = jsonCodec.fromJson(diffSummary, DefinitionRevisionDiff.class);
        return parsed != null ? parsed : DefinitionRevisionDiff.empty();
    }
}
