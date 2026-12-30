package io.github.atengk.job.core.model;

import java.time.Duration;
import java.time.ZoneId;
import java.util.Objects;

/**
 * 基于乐观锁版本更新受管 {@link JobDefinition} 的强类型请求。
 *
 * <p>除必填的 {@code definitionKey} 与 {@code expectedVersion} 外，其余字段传入 {@code null} 表示保留当前持久化值；
 * 对于可清空文本字段（{@code description}、{@code defaultParams}、{@code paramsSchema}、{@code calendarKey}），
 * 传入空字符串或空白将显式清空为 {@code null}。</p>
 *
 * @param tenantId              租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
 * @param definitionKey         租户内唯一定义键（非空）
 * @param expectedVersion       预期乐观锁版本号
 * @param workerGroup           目标工作组（可空，非空时覆盖）
 * @param handlerName           绑定的处理器名称（可空，非空时覆盖）
 * @param displayName           展示名称（可空，非空时覆盖）
 * @param description           业务说明（{@code null} 保留，空白清空）
 * @param triggerType           触发类型（可空）
 * @param triggerConfig         触发配置 JSON（可空）
 * @param defaultParams         默认 JSON 入参快照（{@code null} 保留，空白清空）
 * @param paramsSchema          入参 JSON Schema（{@code null} 保留，空白清空）
 * @param overlappingPolicy     并发重叠裁决策略（可空）
 * @param misfirePolicy         漏跑补偿策略（可空）
 * @param misfireThresholdMs    漏跑判定阈值（毫秒，可空）
 * @param maxConcurrency        定义级最大并发数（可空）
 * @param maxQueueSize          排队队列上限（可空）
 * @param maxRetries            业务异常自动重试上限（可空）
 * @param retryBackoffMs        退避重试基准间隔（毫秒，可空）
 * @param failoverMaxRetries    宕机租约回收自愈重试上限（可空）
 * @param timeoutMs             单次执行硬超时（毫秒，可空）
 * @param enabled               启停状态（可空）
 * @param alertFailureThreshold 告警连续失败阈值（可空）
 * @param alertCooldownMs       告警冷却窗口（毫秒，可空）
 * @param calendarKey           排除日历标识（{@code null} 保留，空白清空）
 * @param updatedBy             更新操作人标识（可空）
 * @param executionMode               执行分发模式（可空，非空时覆盖）
 * @param reason                      可选变更审计原因（可空，最长 512 字符）
 * @param shardMaxConcurrency         动态切片单父作业最大并行分片数（可空，非空时覆盖）
 * @param shardFailFast               动态切片快速止损开关（可空，非空时覆盖）
 * @param shardReduceOnPartialFailure 动态切片部分失败后仍触发 Reduce 开关（可空，非空时覆盖）
 * @author Ateng
 * @since 2026-12-28
 */
public record UpdateJobDefinitionRequest(
        String tenantId,
        String definitionKey,
        long expectedVersion,
        String workerGroup,
        String handlerName,
        String displayName,
        String description,
        TriggerType triggerType,
        String triggerConfig,
        String defaultParams,
        String paramsSchema,
        OverlappingPolicy overlappingPolicy,
        MisfirePolicy misfirePolicy,
        Long misfireThresholdMs,
        Integer maxConcurrency,
        Integer maxQueueSize,
        Integer maxRetries,
        Long retryBackoffMs,
        Integer failoverMaxRetries,
        Long timeoutMs,
        Boolean enabled,
        Integer alertFailureThreshold,
        Long alertCooldownMs,
        String calendarKey,
        String updatedBy,
        ExecutionMode executionMode,
        String reason,
        Integer shardMaxConcurrency,
        Boolean shardFailFast,
        Boolean shardReduceOnPartialFailure
) {

    public UpdateJobDefinitionRequest {
        definitionKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        if (expectedVersion < 0L) {
            throw new io.github.atengk.job.core.exception.JobValidationException(
                    io.github.atengk.job.core.exception.JobValidationException.CODE_INVALID_ARGUMENT,
                    "expectedVersion 不能为负数");
        }
        if (workerGroup != null) {
            JobInputValidator.validateOptionalWithinLength(
                    workerGroup, "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        }
        if (handlerName != null) {
            JobInputValidator.validateOptionalWithinLength(
                    handlerName, "handlerName", JobInputValidator.MAX_HANDLER_NAME_LENGTH);
        }
        if (displayName != null) {
            JobInputValidator.validateOptionalWithinLength(
                    displayName, "displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
        }
        if (description != null) {
            JobInputValidator.validateOptionalWithinLength(
                    description, "description", JobInputValidator.MAX_DESCRIPTION_LENGTH);
        }
        if (calendarKey != null) {
            JobInputValidator.validateOptionalWithinLength(
                    calendarKey, "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        }
        updatedBy = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
        reason = JobInputValidator.validateOptionalWithinLength(
                reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH);
    }

    /**
     * 向后兼容 27 参构造器（不修改动态切片策略字段）。
     */
    public UpdateJobDefinitionRequest(
            String tenantId,
            String definitionKey,
            long expectedVersion,
            String workerGroup,
            String handlerName,
            String displayName,
            String description,
            TriggerType triggerType,
            String triggerConfig,
            String defaultParams,
            String paramsSchema,
            OverlappingPolicy overlappingPolicy,
            MisfirePolicy misfirePolicy,
            Long misfireThresholdMs,
            Integer maxConcurrency,
            Integer maxQueueSize,
            Integer maxRetries,
            Long retryBackoffMs,
            Integer failoverMaxRetries,
            Long timeoutMs,
            Boolean enabled,
            Integer alertFailureThreshold,
            Long alertCooldownMs,
            String calendarKey,
            String updatedBy,
            ExecutionMode executionMode,
            String reason
    ) {
        this(
                tenantId, definitionKey, expectedVersion, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs,
                calendarKey, updatedBy, executionMode, reason,
                null, null, null
        );
    }

    /**
     * 向后兼容 26 参构造器（缺省 {@code reason = null} 及动态切片配置）。
     */
    public UpdateJobDefinitionRequest(
            String tenantId,
            String definitionKey,
            long expectedVersion,
            String workerGroup,
            String handlerName,
            String displayName,
            String description,
            TriggerType triggerType,
            String triggerConfig,
            String defaultParams,
            String paramsSchema,
            OverlappingPolicy overlappingPolicy,
            MisfirePolicy misfirePolicy,
            Long misfireThresholdMs,
            Integer maxConcurrency,
            Integer maxQueueSize,
            Integer maxRetries,
            Long retryBackoffMs,
            Integer failoverMaxRetries,
            Long timeoutMs,
            Boolean enabled,
            Integer alertFailureThreshold,
            Long alertCooldownMs,
            String calendarKey,
            String updatedBy,
            ExecutionMode executionMode
    ) {
        this(
                tenantId, definitionKey, expectedVersion, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs,
                calendarKey, updatedBy, executionMode, null
        );
    }

    /**
     * 向后兼容 25 参构造器（不修改 {@code executionMode}、{@code reason = null}）。
     */
    public UpdateJobDefinitionRequest(
            String tenantId,
            String definitionKey,
            long expectedVersion,
            String workerGroup,
            String handlerName,
            String displayName,
            String description,
            TriggerType triggerType,
            String triggerConfig,
            String defaultParams,
            String paramsSchema,
            OverlappingPolicy overlappingPolicy,
            MisfirePolicy misfirePolicy,
            Long misfireThresholdMs,
            Integer maxConcurrency,
            Integer maxQueueSize,
            Integer maxRetries,
            Long retryBackoffMs,
            Integer failoverMaxRetries,
            Long timeoutMs,
            Boolean enabled,
            Integer alertFailureThreshold,
            Long alertCooldownMs,
            String calendarKey,
            String updatedBy
    ) {
        this(
                tenantId, definitionKey, expectedVersion, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs,
                calendarKey, updatedBy, null, null
        );
    }

    /**
     * 创建流式构建器，强制声明乐观锁预期版本号。
     *
     * @param definitionKey   租户内唯一定义键
     * @param expectedVersion 预期乐观锁版本号
     * @return 构建器实例
     */
    public static Builder builder(String definitionKey, long expectedVersion) {
        return new Builder(definitionKey, expectedVersion);
    }

    /**
     * {@link UpdateJobDefinitionRequest} 流式构建器。
     */
    public static final class Builder {
        private final String definitionKey;
        private final long expectedVersion;
        private String tenantId = TenantScope.DEFAULT_ID;
        private String workerGroup;
        private String handlerName;
        private String displayName;
        private String description;
        private TriggerType triggerType;
        private String triggerConfig;
        private String defaultParams;
        private String paramsSchema;
        private OverlappingPolicy overlappingPolicy;
        private MisfirePolicy misfirePolicy;
        private Long misfireThresholdMs;
        private Integer maxConcurrency;
        private Integer maxQueueSize;
        private Integer maxRetries;
        private Long retryBackoffMs;
        private Integer failoverMaxRetries;
        private Long timeoutMs;
        private Boolean enabled;
        private Integer alertFailureThreshold;
        private Long alertCooldownMs;
        private String calendarKey;
        private String updatedBy;
        private ExecutionMode executionMode;
        private String reason;
        private Integer shardMaxConcurrency;
        private Boolean shardFailFast;
        private Boolean shardReduceOnPartialFailure;

        private Builder(String definitionKey, long expectedVersion) {
            this.definitionKey = definitionKey;
            this.expectedVersion = expectedVersion;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder workerGroup(String workerGroup) {
            this.workerGroup = workerGroup;
            return this;
        }

        public Builder handlerName(String handlerName) {
            this.handlerName = handlerName;
            return this;
        }

        public Builder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder triggerType(TriggerType triggerType) {
            this.triggerType = triggerType;
            return this;
        }

        public Builder triggerConfig(String triggerConfig) {
            this.triggerConfig = triggerConfig;
            return this;
        }

        public Builder cron(String expression) {
            return cron(expression, ZoneId.of("UTC"));
        }

        public Builder cron(String expression, ZoneId zoneId) {
            Objects.requireNonNull(zoneId, "zoneId 不能为空");
            return cron(expression, zoneId.getId());
        }

        public Builder cron(String expression, String zoneId) {
            this.triggerType = TriggerType.CRON;
            this.triggerConfig = TriggerConfig.toJsonString(new TriggerConfig(expression, zoneId, null, null));
            return this;
        }

        public Builder fixedRate(Duration interval) {
            Objects.requireNonNull(interval, "interval 不能为空");
            return fixedRateMs(interval.toMillis());
        }

        public Builder fixedRateMs(long intervalMs) {
            this.triggerType = TriggerType.FIXED_RATE;
            this.triggerConfig = TriggerConfig.toJsonString(new TriggerConfig(null, null, intervalMs, null));
            return this;
        }

        public Builder fixedDelay(Duration delay) {
            Objects.requireNonNull(delay, "delay 不能为空");
            return fixedDelayMs(delay.toMillis());
        }

        public Builder fixedDelayMs(long delayMs) {
            this.triggerType = TriggerType.FIXED_DELAY;
            this.triggerConfig = TriggerConfig.toJsonString(new TriggerConfig(null, null, null, delayMs));
            return this;
        }

        public Builder manual() {
            this.triggerType = TriggerType.MANUAL;
            this.triggerConfig = null;
            return this;
        }

        public Builder oneShot() {
            this.triggerType = TriggerType.ONE_SHOT;
            this.triggerConfig = null;
            return this;
        }

        public Builder defaultParams(String defaultParams) {
            this.defaultParams = defaultParams;
            return this;
        }

        public Builder paramsSchema(String paramsSchema) {
            this.paramsSchema = paramsSchema;
            return this;
        }

        public Builder overlappingPolicy(OverlappingPolicy overlappingPolicy) {
            this.overlappingPolicy = overlappingPolicy;
            return this;
        }

        public Builder misfirePolicy(MisfirePolicy misfirePolicy) {
            this.misfirePolicy = misfirePolicy;
            return this;
        }

        public Builder misfireThresholdMs(Long misfireThresholdMs) {
            this.misfireThresholdMs = misfireThresholdMs;
            return this;
        }

        public Builder maxConcurrency(Integer maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
            return this;
        }

        public Builder maxQueueSize(Integer maxQueueSize) {
            this.maxQueueSize = maxQueueSize;
            return this;
        }

        public Builder maxRetries(Integer maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder retryBackoffMs(Long retryBackoffMs) {
            this.retryBackoffMs = retryBackoffMs;
            return this;
        }

        public Builder failoverMaxRetries(Integer failoverMaxRetries) {
            this.failoverMaxRetries = failoverMaxRetries;
            return this;
        }

        public Builder timeoutMs(Long timeoutMs) {
            this.timeoutMs = timeoutMs;
            return this;
        }

        public Builder enabled(Boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder alertFailureThreshold(Integer alertFailureThreshold) {
            this.alertFailureThreshold = alertFailureThreshold;
            return this;
        }

        public Builder alertCooldownMs(Long alertCooldownMs) {
            this.alertCooldownMs = alertCooldownMs;
            return this;
        }

        public Builder calendarKey(String calendarKey) {
            this.calendarKey = calendarKey;
            return this;
        }

        public Builder updatedBy(String updatedBy) {
            this.updatedBy = updatedBy;
            return this;
        }

        public Builder executionMode(ExecutionMode executionMode) {
            this.executionMode = executionMode;
            return this;
        }

        public Builder reason(String reason) {
            this.reason = reason;
            return this;
        }

        public Builder shardMaxConcurrency(Integer shardMaxConcurrency) {
            this.shardMaxConcurrency = shardMaxConcurrency;
            return this;
        }

        public Builder shardFailFast(Boolean shardFailFast) {
            this.shardFailFast = shardFailFast;
            return this;
        }

        public Builder shardReduceOnPartialFailure(Boolean shardReduceOnPartialFailure) {
            this.shardReduceOnPartialFailure = shardReduceOnPartialFailure;
            return this;
        }

        public UpdateJobDefinitionRequest build() {
            return new UpdateJobDefinitionRequest(
                    tenantId, definitionKey, expectedVersion, workerGroup, handlerName, displayName, description,
                    triggerType, triggerConfig, defaultParams, paramsSchema,
                    overlappingPolicy, misfirePolicy, misfireThresholdMs,
                    maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                    timeoutMs, enabled, alertFailureThreshold, alertCooldownMs,
                    calendarKey, updatedBy, executionMode, reason,
                    shardMaxConcurrency, shardFailFast, shardReduceOnPartialFailure
            );
        }
    }
}
