package io.github.atengk.job.core.model;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 跨 {@code JobExecution} 全文日志检索查询条件，供 {@code SearchableJobLogStore} 实现消费。
 *
 * @param tenantId            目标租户隔离域标识（必填）
 * @param keyword             全文检索关键词，可为空
 * @param definitionKey       限定任务定义键，可为空
 * @param workerGroup         限定工作组名称，可为空
 * @param allowedWorkerGroups 调用方被授权的工作组白名单；为 {@code null} 表示不限制数据域，为空集合表示无任何授权组
 * @param level               限定日志级别，可为空
 * @param fromMs              起始 UTC 毫秒时间戳（含），可为空
 * @param toMs                截止 UTC 毫秒时间戳（含），可为空
 * @param page                1-based 页码，默认 {@code 1}
 * @param size                单页返回上限（1..200），默认 {@code 50}
 * @author Ateng
 * @since 2026-12-30
 */
public record LogSearchQuery(
        String tenantId,
        String keyword,
        String definitionKey,
        String workerGroup,
        Set<String> allowedWorkerGroups,
        LogLevel level,
        Long fromMs,
        Long toMs,
        int page,
        int size
) {

    public static final int DEFAULT_PAGE = 1;
    public static final int DEFAULT_SIZE = 50;
    public static final int MAX_SIZE = 200;

    public LogSearchQuery {
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        keyword = JobInputValidator.trimToNull(keyword);
        definitionKey = JobInputValidator.validateOptionalWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        workerGroup = JobInputValidator.validateOptionalWithinLength(
                workerGroup, "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        if (allowedWorkerGroups != null) {
            Set<String> normalized = new LinkedHashSet<>();
            for (String group : allowedWorkerGroups) {
                String trimmed = JobInputValidator.trimToNull(group);
                if (trimmed != null) {
                    normalized.add(trimmed);
                }
            }
            allowedWorkerGroups = Collections.unmodifiableSet(normalized);
        }
        if (fromMs != null && toMs != null && fromMs > toMs) {
            throw new IllegalArgumentException("LogSearchQuery.fromMs 不能大于 toMs");
        }
        if (page < 1) {
            throw new IllegalArgumentException("LogSearchQuery.page 必须大于等于 1");
        }
        if (size < 1 || size > MAX_SIZE) {
            throw new IllegalArgumentException("LogSearchQuery.size 必须在 1.." + MAX_SIZE + " 之间");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private String tenantId = TenantScope.DEFAULT_ID;
        private String keyword;
        private String definitionKey;
        private String workerGroup;
        private Set<String> allowedWorkerGroups;
        private LogLevel level;
        private Long fromMs;
        private Long toMs;
        private int page = DEFAULT_PAGE;
        private int size = DEFAULT_SIZE;

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder keyword(String keyword) {
            this.keyword = keyword;
            return this;
        }

        public Builder definitionKey(String definitionKey) {
            this.definitionKey = definitionKey;
            return this;
        }

        public Builder workerGroup(String workerGroup) {
            this.workerGroup = workerGroup;
            return this;
        }

        public Builder allowedWorkerGroups(Collection<String> allowedWorkerGroups) {
            this.allowedWorkerGroups = allowedWorkerGroups == null ? null : new LinkedHashSet<>(allowedWorkerGroups);
            return this;
        }

        public Builder level(LogLevel level) {
            this.level = level;
            return this;
        }

        public Builder fromMs(Long fromMs) {
            this.fromMs = fromMs;
            return this;
        }

        public Builder toMs(Long toMs) {
            this.toMs = toMs;
            return this;
        }

        public Builder page(int page) {
            this.page = page;
            return this;
        }

        public Builder size(int size) {
            this.size = size;
            return this;
        }

        public LogSearchQuery build() {
            return new LogSearchQuery(
                    tenantId, keyword, definitionKey, workerGroup, allowedWorkerGroups,
                    level, fromMs, toMs, page, size
            );
        }
    }
}
