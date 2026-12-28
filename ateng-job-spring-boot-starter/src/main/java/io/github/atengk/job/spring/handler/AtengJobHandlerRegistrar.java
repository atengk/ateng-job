package io.github.atengk.job.spring.handler;

import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.env.Environment;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Objects;

/**
 * 扫描 Spring 容器中所有非惰性单例 Bean 上的 {@link AtengJob} 方法与 {@link JobHandler} Bean，
 * 在 {@code JobEngine#start()} 之前统一注册。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AtengJobHandlerRegistrar {

    private static final Logger log = LoggerFactory.getLogger(AtengJobHandlerRegistrar.class);

    private final ApplicationContext applicationContext;
    private final Environment environment;
    private final JobJsonCodec jsonCodec;
    private final String defaultWorkerGroup;

    public AtengJobHandlerRegistrar(ApplicationContext applicationContext,
                                    Environment environment,
                                    JobJsonCodec jsonCodec) {
        this(applicationContext, environment, jsonCodec, WorkerGroup.DEFAULT_NAME);
    }

    public AtengJobHandlerRegistrar(ApplicationContext applicationContext,
                                    Environment environment,
                                    JobJsonCodec jsonCodec,
                                    String defaultWorkerGroup) {
        this.applicationContext = Objects.requireNonNull(applicationContext, "applicationContext 不能为空");
        this.environment = environment;
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        String normalizedGroup = JobInputValidator.trimToNull(defaultWorkerGroup);
        this.defaultWorkerGroup = normalizedGroup == null ? WorkerGroup.DEFAULT_NAME : normalizedGroup;
    }

    /**
     * 扫描并向目标引擎注册全部本地处理器。
     *
     * @param jobEngine 尚未启动的调度引擎
     * @return 成功注册的处理器总数
     */
    public int registerAll(JobEngine jobEngine) {
        Objects.requireNonNull(jobEngine, "jobEngine 不能为空");
        int count = 0;

        // 1. 注册实现 JobHandler 接口的 Bean
        for (JobHandler<?> handler : applicationContext.getBeansOfType(JobHandler.class, false, false).values()) {
            jobEngine.registerHandler(handler);
            count++;
            log.debug("已注册 JobHandler Bean: name={}, type={}", handler.name(), handler.getClass().getName());
        }

        // 2. 扫描任意 Spring Bean 方法上的 @AtengJob（穿透 AOP 代理识别注解，调用时保留代理对象）
        ConfigurableListableBeanFactory beanFactory = (applicationContext instanceof ConfigurableApplicationContext cac)
                ? cac.getBeanFactory()
                : null;
        for (String beanName : applicationContext.getBeanDefinitionNames()) {
            if (beanFactory != null && beanFactory.containsBeanDefinition(beanName)) {
                BeanDefinition bd = beanFactory.getBeanDefinition(beanName);
                if (!bd.isSingleton() || bd.isAbstract() || bd.isLazyInit()
                        || bd.getRole() == BeanDefinition.ROLE_INFRASTRUCTURE) {
                    continue;
                }
            }
            Class<?> beanType = applicationContext.getType(beanName, false);
            if (beanType == null || isFrameworkInternalPackage(beanType.getName())) {
                continue;
            }
            Object bean = applicationContext.getBean(beanName);
            Class<?> targetClass = AopUtils.getTargetClass(bean);
            Map<Method, AtengJob> annotatedMethods = MethodIntrospector.selectMethods(
                    targetClass,
                    (MethodIntrospector.MetadataLookup<AtengJob>) method ->
                            AnnotatedElementUtils.findMergedAnnotation(method, AtengJob.class)
            );
            for (Map.Entry<Method, AtengJob> entry : annotatedMethods.entrySet()) {
                AnnotatedJobHandlerAdapter adapter = new AnnotatedJobHandlerAdapter(
                        bean, entry.getKey(), entry.getValue(), environment, jsonCodec, defaultWorkerGroup);
                jobEngine.registerHandler(adapter);
                count++;
                log.debug("已注册 @AtengJob 方法处理器: name={}, bean={}, method={}",
                        adapter.name(), beanName, entry.getKey().getName());
            }
        }
        return count;
    }

    private static boolean isFrameworkInternalPackage(String className) {
        return className.startsWith("org.springframework.")
                || className.startsWith("io.github.atengk.job.core.")
                || className.startsWith("io.github.atengk.job.storage.")
                || className.startsWith("io.github.atengk.job.engine.")
                || className.startsWith("io.github.atengk.job.admin.")
                || className.startsWith("io.github.atengk.job.spring.autoconfigure.")
                || className.startsWith("io.github.atengk.job.spring.logging.")
                || className.startsWith("io.github.atengk.job.spring.observability.")
                || className.startsWith("io.github.atengk.job.spring.json.")
                || className.startsWith("io.github.atengk.job.spring.tx.")
                || className.startsWith("io.github.atengk.job.spring.handler.");
    }
}
