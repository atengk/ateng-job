package io.github.atengk.job.core.model;

import io.github.atengk.job.core.spi.JobJsonCodec;

import java.util.Objects;

/**
 * 待与 {@link JobDefinition} 写操作在同一数据库事务内原子追加的 {@link DefinitionRevision} 草稿载体。
 *
 * <p>版本号 {@code revisionNo} 由持久化层在持有定义行写锁的同一事务内单调分配，确保并发写入下
 * {@code (definition_id, revision_no)} 严格有序且零间隙竞争。</p>
 *
 * @param id                   UUIDv7 主键
 * @param action               变更动作类型
 * @param rollbackFromRevision 回滚源版本号（仅 {@link DefinitionRevisionAction#ROLLBACK} 时非空）
 * @param reason               可选变更原因
 * @param operator             操作人归因，可为空
 * @param snapshotJson         完整受管配置 JSON 快照
 * @param diffSummary          结构化字段级 Diff 摘要 JSON
 * @param createdAt            创建 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-29
 */
public record DefinitionRevisionDraft(
        String id,
        DefinitionRevisionAction action,
        Long rollbackFromRevision,
        String reason,
        String operator,
        String snapshotJson,
        String diffSummary,
        long createdAt
) {

    public DefinitionRevisionDraft {
        Objects.requireNonNull(id, "id 不能为空");
        Objects.requireNonNull(action, "action 不能为空");
        Objects.requireNonNull(snapshotJson, "snapshotJson 不能为空");
    }

    /**
     * 基于变更前后 {@link JobDefinition} 构建待落库修订草稿。
     *
     * @param id                   UUIDv7 修订主键
     * @param action               变更动作
     * @param rollbackFromRevision 回滚源版本号，非回滚传 {@code null}
     * @param reason               可选变更原因
     * @param operator             操作人归因
     * @param before               变更前定义（建档时为 {@code null}）
     * @param after                变更后定义（非空）
     * @param createdAt            创建 UTC 毫秒时间戳
     * @param jsonCodec            JSON 编解码 SPI
     * @return 修订草稿
     */
    public static DefinitionRevisionDraft of(String id,
                                             DefinitionRevisionAction action,
                                             Long rollbackFromRevision,
                                             String reason,
                                             String operator,
                                             JobDefinition before,
                                             JobDefinition after,
                                             long createdAt,
                                             JobJsonCodec jsonCodec) {
        Objects.requireNonNull(after, "after 定义不能为空");
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        DefinitionRevisionSnapshot beforeSnap = before == null ? null : DefinitionRevisionSnapshot.from(before);
        DefinitionRevisionSnapshot afterSnap = DefinitionRevisionSnapshot.from(after);
        DefinitionRevisionDiff diff = DefinitionRevisionSnapshot.diff(beforeSnap, afterSnap);
        return new DefinitionRevisionDraft(
                id,
                action,
                rollbackFromRevision,
                JobInputValidator.validateOptionalWithinLength(
                        reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH),
                JobInputValidator.validateOptionalWithinLength(
                        operator, "operator", JobInputValidator.MAX_ACTOR_LENGTH),
                jsonCodec.toJson(afterSnap),
                jsonCodec.toJson(diff),
                createdAt
        );
    }

    /**
     * 结合目标定义与分配好的 {@code revisionNo} 物化为完整 {@link DefinitionRevision}。
     */
    public DefinitionRevision materialize(String tenantId,
                                          String definitionId,
                                          String definitionKey,
                                          long revisionNo) {
        return new DefinitionRevision(
                id,
                tenantId,
                definitionId,
                definitionKey,
                revisionNo,
                action,
                rollbackFromRevision,
                reason,
                operator,
                snapshotJson,
                diffSummary,
                createdAt
        );
    }
}
