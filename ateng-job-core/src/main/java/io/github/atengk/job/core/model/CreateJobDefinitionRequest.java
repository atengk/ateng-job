package io.github.atengk.job.core.model;

import java.time.Duration;
import java.time.ZoneId;
import java.util.Objects;

/**
 * 动态新建或幂等保存（{@code saveOrUpdateDefinition}）受管 {@link JobDefinition} 的强类型请求。
 *
 * <p>缺省重叠策略为 {@link JobDefinitionDefaults#DEFAULT_OVERLAPPING_POLICY}（{@code SKIP}），
 * 缺省退避基准为 {@link JobDefinitionDefaults#DEFAULT_RETRY_BACKOFF_MS}（{@code 5_000L} ms），
 * 缺省建档来源为 {@link DefinitionSource#API}。</p>
 *
 * @param tenantId              租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
 * @param definitionKey         租户内唯一定义键（非空，最长 128 字符）
 * @param workerGroup           目标工作组，为空时默认 {@link WorkerGroup#DEFAULT_NAME}
 * @param handlerName           绑定的 {@code JobHandler} 名称（非空，最长 128 字符）
 * @param displayName           控制台展示名称，为空时默认等于 {@code definitionKey}
 * @param description           业务说明，可为空（最长 1024 字符）
 * @param triggerType           触发类型，为空时默认 {@link TriggerType#MANUAL}
 * @param triggerConfig         触发配置 JSON，可由流式构建器自动生成
 * @param defaultParams         默认 JSON 入参快照，可为空
 * @param paramsSchema          入参 JSON Schema，可为空
 * @param overlappingPolicy     并发重叠策略，为空时默认 {@link OverlappingPolicy#SKIP}
 * @param misfirePolicy         漏跑补偿策略，为空时默认 {@link MisfirePolicy#IGNORE}
 * @param misfireThresholdMs    漏跑判定阈值（毫秒），为空时默认 60,000
 * @param maxConcurrency        定义级最大并发数，为空时默认 0（不限）
 * @param maxQueueSize          排队队列上限，为空时默认 0（不限）
 * @param maxRetries            业务异常自动重试上限，为空时默认 0
 * @param retryBackoffMs        退避重试基准间隔（毫秒），为空时默认 5,000
 * @param failoverMaxRetries    宕机租约回收自愈重试上限，为空时默认 1
 * @param timeoutMs             单次执行硬超时（毫秒），为空时默认 0（不限）
 * @param enabled               是否启用，为空时默认 {@code true}
 * @param alertFailureThreshold 告警连续失败阈值，为空时默认 1
 * @param alertCooldownMs       告警冷却窗口（毫秒），为空时默认 300,000
 * @param calendarKey           排除日历标识，可为空（最长 128 字符）
 * @param source                建档来源，为空时默认 {@link DefinitionSource#API}
 * @param updatedBy             操作人标识，可为空（最长 128 字符）
 * @param executionMode               执行分发模式，为空时默认 {@link ExecutionMode#CLUSTER}
 * @param reason                      可选变更审计原因，可为空（最长 512 字符）
 * @param shardMaxConcurrency         动态切片单父作业最大并行分片数，为空时默认 {@code 0}（不限）
 * @param shardFailFast               动态切片快速止损开关，为空时默认 {@code false}
 * @param shardReduceOnPartialFailure 动态切片部分失败后仍触发 Reduce 开关，为空时默认 {@code false}
 * @author Ateng
 * @since 2026-12-28
 */
public record CreateJobDefinitionRequest(
        String tenantId,
        String definitionKey,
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
        DefinitionSource source,
        String updatedBy,
        ExecutionMode executionMode,
        String reason,
        Integer shardMaxConcurrency,
        Boolean shardFailFast,
        Boolean shardReduceOnPartialFailure
) {

    public CreateJobDefinitionRequest {
        definitionKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        handlerName = JobInputValidator.requireNonBlankWithinLength(
                handlerName, "handlerName", JobInputValidator.MAX_HANDLER_NAME_LENGTH);
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        workerGroup = JobInputValidator.defaultOrWithinLength(
                workerGroup, WorkerGroup.DEFAULT_NAME, "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        displayName = JobInputValidator.validateOptionalWithinLength(
                displayName, "displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
        description = JobInputValidator.validateOptionalWithinLength(
                description, "description", JobInputValidator.MAX_DESCRIPTION_LENGTH);
        calendarKey = JobInputValidator.validateOptionalWithinLength(
                calendarKey, "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        updatedBy = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
        triggerType = triggerType == null ? TriggerType.MANUAL : triggerType;
        source = source == null ? DefinitionSource.API : source;
        executionMode = executionMode == null ? ExecutionMode.CLUSTER : executionMode;
        reason = JobInputValidator.validateOptionalWithinLength(
                reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH);
    }

    /**
     * 向后兼容 27 参构造器（缺省动态切片配置为 {@code null}，由协调器按默认值归一化）。
     */
    public CreateJobDefinitionRequest(
            String tenantId,
            String definitionKey,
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
            DefinitionSource source,
            String updatedBy,
            ExecutionMode executionMode,
            String reason
    ) {
        this(
                tenantId, definitionKey, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs,
                calendarKey, source, updatedBy, executionMode, reason,
                null, null, null
        );
    }

    /**
     * 向后兼容 26 参构造器（缺省 {@code reason = null} 及动态切片配置）。
     */
    public CreateJobDefinitionRequest(
            String tenantId,
            String definitionKey,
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
            DefinitionSource source,
            String updatedBy,
            ExecutionMode executionMode
    ) {
        this(
                tenantId, definitionKey, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs,
                calendarKey, source, updatedBy, executionMode, null
        );
    }

    /**
     * 向后兼容 25 参构造器（默认 {@link ExecutionMode#CLUSTER}、{@code reason = null}）。
     */
    public CreateJobDefinitionRequest(
            String tenantId,
            String definitionKey,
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
            DefinitionSource source,
            String updatedBy
    ) {
        this(
                tenantId, definitionKey, workerGroup, handlerName, displayName, description,
                triggerType, triggerConfig, defaultParams, paramsSchema,
                overlappingPolicy, misfirePolicy, misfireThresholdMs,
                maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                timeoutMs, enabled, alertFailureThreshold, alertCooldownMs,
                calendarKey, source, updatedBy, ExecutionMode.CLUSTER, null
        );
    }

    /**
     * 创建流式构建器。
     *
     * @param definitionKey 租户内唯一定义键
     * @param handlerName   绑定的 {@code JobHandler} 名称
     * @return 构建器实例
     */
    public static Builder builder(String definitionKey, String handlerName) {
        return new Builder(definitionKey, handlerName);
    }

    /**
     * {@link CreateJobDefinitionRequest} 流式构建器。
     */
    public static final class Builder {
        private final String definitionKey;
        private final String handlerName;
        private String tenantId = TenantScope.DEFAULT_ID;
        private String workerGroup = WorkerGroup.DEFAULT_NAME;
        private String displayName;
        private String description;
        private TriggerType triggerType = TriggerType.MANUAL;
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
        private Boolean enabled = Boolean.TRUE;
        private Integer alertFailureThreshold;
        private Long alertCooldownMs;
        private String calendarKey;
        private DefinitionSource source = DefinitionSource.API;
        private String updatedBy;
        private ExecutionMode executionMode = ExecutionMode.CLUSTER;
        private String reason;
        private Integer shardMaxConcurrency;
        private Boolean shardFailFast;
        private Boolean shardReduceOnPartialFailure;

        private Builder(String definitionKey, String handlerName) {
            this.definitionKey = definitionKey;
            this.handlerName = handlerName;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder workerGroup(String workerGroup) {
            this.workerGroup = workerGroup;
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

        /**
         * 配置为默认 UTC 时区的 6 位 Cron 触发。
         */
        public Builder cron(String expression) {
            return cron(expression, ZoneId.of("UTC"));
        }

        /**
         * 配置为指定时区的 6 位 Cron 触发。
         */
        public Builder cron(String expression, ZoneId zoneId) {
            Objects.requireNonNull(zoneId, "zoneId 不能为空");
            return cron(expression, zoneId.getId());
        }

        /**
         * 配置为指定 IANA 时区 ID 的 6 位 Cron 触发。
         */
        public Builder cron(String expression, String zoneId) {
            this.triggerType = TriggerType.CRON;
            this.triggerConfig = TriggerConfig.toJsonString(new TriggerConfig(expression, zoneId, null, null));
            return this;
        }

        /**
         * 配置为固定频率（{@link TriggerType#FIXED_RATE}）触发。
         */
        public Builder fixedRate(Duration interval) {
            Objects.requireNonNull(interval, "interval 不能为空");
            return fixedRateMs(interval.toMillis());
        }

        /**
         * 配置为固定频率（{@link TriggerType#FIXED_RATE}）触发。
         */
        public Builder fixedRateMs(long intervalMs) {
            this.triggerType = TriggerType.FIXED_RATE;
            this.triggerConfig = TriggerConfig.toJsonString(new TriggerConfig(null, null, intervalMs, null));
            return this;
        }

        /**
         * 配置为固定延迟（{@link TriggerType#FIXED_DELAY}）触发。
         */
        public Builder fixedDelay(Duration delay) {
            Objects.requireNonNull(delay, "delay 不能为空");
            return fixedDelayMs(delay.toMillis());
        }

        /**
         * 配置为固定延迟（{@link TriggerType#FIXED_DELAY}）触发。
         */
        public Builder fixedDelayMs(long delayMs) {
            this.triggerType = TriggerType.FIXED_DELAY;
            this.triggerConfig = TriggerConfig.toJsonString(new TriggerConfig(null, null, null, delayMs));
            return this;
        }

        /**
         * 配置为仅手动触发（{@link TriggerType#MANUAL}）。
         */
        public Builder manual() {
            this.triggerType = TriggerType.MANUAL;
            this.triggerConfig = null;
            return this;
        }

        /**
         * 配置为一次性 / 延迟入队触发（{@link TriggerType#ONE_SHOT}）。
         */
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

        public Builder source(DefinitionSource source) {
            this.source = source;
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

        public CreateJobDefinitionRequest build() {
            return new CreateJobDefinitionRequest(
                    tenantId, definitionKey, workerGroup, handlerName, displayName, description,
                    triggerType, triggerConfig, defaultParams, paramsSchema,
                    overlappingPolicy, misfirePolicy, misfireThresholdMs,
                    maxConcurrency, maxQueueSize, maxRetries, retryBackoffMs, failoverMaxRetries,
                    timeoutMs, enabled, alertFailureThreshold, alertCooldownMs,
                    calendarKey, source, updatedBy, executionMode, reason,
                    shardMaxConcurrency, shardFailFast, shardReduceOnPartialFailure
            );
        }
    }
}
