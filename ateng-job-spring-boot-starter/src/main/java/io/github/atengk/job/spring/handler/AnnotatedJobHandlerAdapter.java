package io.github.atengk.job.spring.handler;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.env.Environment;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.time.ZoneId;
import java.util.Objects;

/**
 * 将标注了 {@link AtengJob} 的 Spring Bean 方法适配为纯 Java {@link JobHandler}。
 *
 * <p>调用目标始终指向容器代理对象 {@code bean}（保留 {@code @Transactional} 等 AOP 增强），
 * 并解包 {@link InvocationTargetException} 以保留 {@code NonRetryableJobException}、业务异常与 {@link Error} 语义。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AnnotatedJobHandlerAdapter implements JobHandler<Object> {

    private static final Logger log = LoggerFactory.getLogger(AnnotatedJobHandlerAdapter.class);

    private final Object bean;
    private final Method invocableMethod;
    private final boolean hasParamArgument;
    private final Class<Object> parameterType;
    private final Type parameterGenericType;
    private final String name;
    private final String displayName;
    private final String description;
    private final String tenantId;
    private final String workerGroup;
    private final TriggerType triggerType;
    private final String triggerConfig;
    private final String defaultParams;
    private final OverlappingPolicy overlappingPolicy;
    private final MisfirePolicy misfirePolicy;
    private final long misfireThresholdMs;
    private final int maxConcurrency;
    private final int maxQueueSize;
    private final int maxRetries;
    private final long retryBackoffMs;
    private final int failoverMaxRetries;
    private final long timeoutMs;
    private final int alertFailureThreshold;
    private final long alertCooldownMs;
    private final boolean enabled;
    private final ExecutionMode executionMode;

    public AnnotatedJobHandlerAdapter(Object bean,
                                      Method targetMethod,
                                      AtengJob annotation,
                                      Environment environment,
                                      JobJsonCodec jsonCodec) {
        this(bean, targetMethod, annotation, environment, jsonCodec, WorkerGroup.DEFAULT_NAME);
    }

    @SuppressWarnings("unchecked")
    public AnnotatedJobHandlerAdapter(Object bean,
                                      Method targetMethod,
                                      AtengJob annotation,
                                      Environment environment,
                                      JobJsonCodec jsonCodec,
                                      String defaultWorkerGroup) {
        this.bean = Objects.requireNonNull(bean, "bean 不能为空");
        Objects.requireNonNull(targetMethod, "targetMethod 不能为空");
        Objects.requireNonNull(annotation, "annotation 不能为空");
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");

        validateSignature(targetMethod);
        try {
            this.invocableMethod = AopUtils.selectInvocableMethod(targetMethod, bean.getClass());
        } catch (IllegalStateException ex) {
            throw new IllegalStateException(
                    "无法经由代理对象调用 @AtengJob 方法（若启用 JDK 动态代理，请将方法声明到接口上或启用 spring.aop.proxy-target-class=true）: "
                            + describeMethod(targetMethod), ex);
        }
        if (Modifier.isFinal(targetMethod.getModifiers()) && AopUtils.isCglibProxy(bean)) {
            log.warn("ateng-job 检测到 CGLIB 代理 Bean 上的 final @AtengJob 方法，Spring AOP（如 @Transactional）可能无法生效: {}",
                    describeMethod(targetMethod));
        }
        ReflectionUtils.makeAccessible(this.invocableMethod);

        Class<?>[] paramTypes = targetMethod.getParameterTypes();
        Type[] genericTypes = targetMethod.getGenericParameterTypes();
        this.hasParamArgument = paramTypes.length == 2;
        if (this.hasParamArgument) {
            this.parameterType = (Class<Object>) paramTypes[1];
            this.parameterGenericType = genericTypes[1];
        } else {
            this.parameterType = (Class<Object>) (Class<?>) Void.class;
            this.parameterGenericType = Void.class;
        }

        String resolvedName = resolvePlaceholder(environment, annotation.name()).trim();
        if (resolvedName.isEmpty()) {
            throw new IllegalArgumentException("@AtengJob.name 不能为空: " + describeMethod(targetMethod));
        }
        JobInputValidator.requireWithinLength(
                resolvedName, "@AtengJob.name", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        this.name = resolvedName;

        String resolvedDisplayName = resolvePlaceholder(environment, annotation.displayName()).trim();
        this.displayName = resolvedDisplayName.isEmpty() ? resolvedName : resolvedDisplayName;
        JobInputValidator.requireWithinLength(
                this.displayName, "@AtengJob.displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);

        String resolvedDesc = resolvePlaceholder(environment, annotation.description()).trim();
        this.description = resolvedDesc.isEmpty() ? null : resolvedDesc;
        JobInputValidator.requireWithinLength(
                this.description, "@AtengJob.description", JobInputValidator.MAX_DESCRIPTION_LENGTH);

        String resolvedTenant = resolvePlaceholder(environment, annotation.tenantId()).trim();
        this.tenantId = resolvedTenant.isEmpty() ? TenantScope.DEFAULT_ID : resolvedTenant;
        JobInputValidator.requireWithinLength(
                this.tenantId, "@AtengJob.tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);

        String resolvedGroup = resolvePlaceholder(environment, annotation.workerGroup()).trim();
        String inheritedGroup = JobInputValidator.trimToNull(defaultWorkerGroup);
        if (!resolvedGroup.isEmpty()) {
            this.workerGroup = resolvedGroup;
        } else if (inheritedGroup != null) {
            this.workerGroup = inheritedGroup;
        } else {
            this.workerGroup = WorkerGroup.DEFAULT_NAME;
        }
        JobInputValidator.requireWithinLength(
                this.workerGroup, "@AtengJob.workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);

        TriggerSpec triggerSpec = resolveTrigger(targetMethod, annotation, environment, jsonCodec);
        this.triggerType = triggerSpec.type();
        this.triggerConfig = triggerSpec.configJson();

        String resolvedDefaultParams = resolvePlaceholder(environment, annotation.defaultParams()).trim();
        this.defaultParams = resolvedDefaultParams.isEmpty() ? null : resolvedDefaultParams;
        JobInputValidator.requireWithinLength(
                this.defaultParams, "@AtengJob.defaultParams", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);

        this.overlappingPolicy = annotation.overlappingPolicy();
        this.misfirePolicy = annotation.misfirePolicy();
        this.misfireThresholdMs = annotation.misfireThresholdMs();
        this.maxConcurrency = annotation.maxConcurrency();
        this.maxQueueSize = annotation.maxQueueSize();
        this.maxRetries = annotation.maxRetries();
        this.retryBackoffMs = annotation.retryBackoffMs();
        this.failoverMaxRetries = annotation.failoverMaxRetries();
        this.timeoutMs = annotation.timeoutMs();
        this.alertFailureThreshold = annotation.alertFailureThreshold();
        this.alertCooldownMs = annotation.alertCooldownMs();
        this.enabled = annotation.enabled();
        this.executionMode = annotation.executionMode();
        if (this.executionMode == ExecutionMode.SHARDING) {
            throw new IllegalArgumentException(
                    "@AtengJob 方法注解仅支持 ExecutionMode.CLUSTER 与 ExecutionMode.BROADCAST；"
                            + "动态切片任务（ExecutionMode.SHARDING）请实现 ShardingJobHandler<P, S> 或 "
                            + "SimpleShardingJobHandler<S> Bean: " + describeMethod(targetMethod));
        }
    }

    private static void validateSignature(Method method) {
        int modifiers = method.getModifiers();
        if (Modifier.isStatic(modifiers)) {
            throw new IllegalArgumentException("@AtengJob 不能标注在 static 方法上: " + describeMethod(method));
        }
        if (Modifier.isPrivate(modifiers)) {
            throw new IllegalArgumentException("@AtengJob 不能标注在 private 方法上（以免绕过 Spring AOP 代理）: "
                    + describeMethod(method));
        }
        Class<?>[] paramTypes = method.getParameterTypes();
        if (paramTypes.length < 1 || paramTypes.length > 2 || paramTypes[0] != JobContext.class) {
            throw new IllegalArgumentException(
                    "@AtengJob 方法签名必须为 (JobContext) 或 (JobContext, DTO): " + describeMethod(method));
        }
        Class<?> returnType = method.getReturnType();
        if (returnType != void.class && returnType != Void.class && returnType != JobResult.class) {
            throw new IllegalArgumentException(
                    "@AtengJob 方法返回类型必须为 void 或 JobResult: " + describeMethod(method));
        }
    }

    private static TriggerSpec resolveTrigger(Method method,
                                              AtengJob annotation,
                                              Environment environment,
                                              JobJsonCodec jsonCodec) {
        String cron = resolvePlaceholder(environment, annotation.cron()).trim();
        long fixedRateMs = annotation.fixedRateMs();
        long fixedDelayMs = annotation.fixedDelayMs();

        if (fixedRateMs == 0L || fixedRateMs < -1L) {
            throw new IllegalArgumentException(
                    "@AtengJob.fixedRateMs 若显式配置必须大于 0（未配置请保持默认 -1）: " + describeMethod(method));
        }
        if (fixedDelayMs == 0L || fixedDelayMs < -1L) {
            throw new IllegalArgumentException(
                    "@AtengJob.fixedDelayMs 若显式配置必须大于 0（未配置请保持默认 -1）: " + describeMethod(method));
        }

        int configuredCount = 0;
        if (!cron.isEmpty()) {
            configuredCount++;
        }
        if (fixedRateMs > 0L) {
            configuredCount++;
        }
        if (fixedDelayMs > 0L) {
            configuredCount++;
        }
        if (configuredCount > 1) {
            throw new IllegalArgumentException(
                    "@AtengJob 的 cron / fixedRateMs / fixedDelayMs 互斥，只能指定其一: " + describeMethod(method));
        }
        if (!cron.isEmpty()) {
            String zone = resolvePlaceholder(environment, annotation.zoneId()).trim();
            ZoneId zoneId = zone.isEmpty() ? ZoneId.of("UTC") : ZoneId.of(zone);
            return new TriggerSpec(TriggerType.CRON, jsonCodec.toJson(TriggerConfig.cron(cron, zoneId)));
        }
        if (fixedRateMs > 0L) {
            return new TriggerSpec(TriggerType.FIXED_RATE, jsonCodec.toJson(TriggerConfig.fixedRate(fixedRateMs)));
        }
        if (fixedDelayMs > 0L) {
            return new TriggerSpec(TriggerType.FIXED_DELAY, jsonCodec.toJson(TriggerConfig.fixedDelay(fixedDelayMs)));
        }
        return new TriggerSpec(TriggerType.MANUAL, jsonCodec.toJson(TriggerConfig.manual()));
    }

    private static String resolvePlaceholder(Environment environment, String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        // 使用必填占位符解析，避免缺失配置将字面量 "${...}" 静默写入 DB-Wins 定义表
        return environment != null ? environment.resolveRequiredPlaceholders(value) : value;
    }

    private static String describeMethod(Method method) {
        return method.getDeclaringClass().getName() + "#" + method.getName();
    }

    @Override
    public JobResult execute(JobContext context, Object params) throws Exception {
        try {
            Object rawResult = hasParamArgument
                    ? invocableMethod.invoke(bean, context, params)
                    : invocableMethod.invoke(bean, context);
            if (rawResult instanceof JobResult jobResult) {
                return jobResult;
            }
            return JobResult.ok();
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getTargetException();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("执行 @AtengJob 方法发生未知 Throwable: " + name, cause);
        }
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Class<Object> parameterType() {
        return parameterType;
    }

    @Override
    public Type parameterGenericType() {
        return parameterGenericType;
    }

    @Override
    public String displayName() {
        return displayName;
    }

    @Override
    public String description() {
        return description;
    }

    @Override
    public String tenantId() {
        return tenantId;
    }

    @Override
    public String workerGroup() {
        return workerGroup;
    }

    @Override
    public TriggerType triggerType() {
        return triggerType;
    }

    @Override
    public String triggerConfig() {
        return triggerConfig;
    }

    @Override
    public String defaultParams() {
        return defaultParams;
    }

    @Override
    public OverlappingPolicy overlappingPolicy() {
        return overlappingPolicy;
    }

    @Override
    public MisfirePolicy misfirePolicy() {
        return misfirePolicy;
    }

    @Override
    public long misfireThresholdMs() {
        return misfireThresholdMs;
    }

    @Override
    public int maxConcurrency() {
        return maxConcurrency;
    }

    @Override
    public int maxQueueSize() {
        return maxQueueSize;
    }

    @Override
    public int maxRetries() {
        return maxRetries;
    }

    @Override
    public long retryBackoffMs() {
        return retryBackoffMs;
    }

    @Override
    public int failoverMaxRetries() {
        return failoverMaxRetries;
    }

    @Override
    public long timeoutMs() {
        return timeoutMs;
    }

    @Override
    public int alertFailureThreshold() {
        return alertFailureThreshold;
    }

    @Override
    public long alertCooldownMs() {
        return alertCooldownMs;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public ExecutionMode executionMode() {
        return executionMode;
    }

    private record TriggerSpec(TriggerType type, String configJson) {
    }
}
