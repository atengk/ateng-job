package io.github.atengk.job.worker.spring.handler;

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
 * 扫描业务微服务 Spring 容器中全部 {@link JobHandler} Bean 与非惰性单例 Bean 上的 {@link AtengJob} 方法，
 * 在纯远程 Worker {@link JobEngine#start()} 之前统一注册以触发元数据与 DTO Schema 上报。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerJobHandlerRegistrar {

    private static final Logger log = LoggerFactory.getLogger(WorkerJobHandlerRegistrar.class);

    private final ApplicationContext applicationContext;
    private final Environment environment;
    private final JobJsonCodec jsonCodec;
    private final String defaultWorkerGroup;

    public WorkerJobHandlerRegistrar(ApplicationContext applicationContext,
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
     * 扫描并向目标纯远程 Worker 引擎注册全部本地处理器。
     *
     * @param jobEngine 尚未启动的纯远程 Worker 引擎
     * @return 成功注册的处理器总数
     */
    public int registerAll(JobEngine jobEngine) {
        Objects.requireNonNull(jobEngine, "jobEngine 不能为空");
        int count = 0;

        // 1. 注册直接实现 JobHandler 接口的 Bean
        for (JobHandler<?> handler : applicationContext.getBeansOfType(JobHandler.class, false, false).values()) {
            jobEngine.registerHandler(handler);
            count++;
            log.debug("远程 Worker 已注册 JobHandler Bean: name={}, type={}",
                    handler.name(), handler.getClass().getName());
        }

        // 2. 扫描业务 Bean 方法上的 @AtengJob（穿透 AOP 代理识别，调用时保留代理对象）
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
                WorkerAnnotatedJobHandlerAdapter adapter = new WorkerAnnotatedJobHandlerAdapter(
                        bean, entry.getKey(), entry.getValue(), environment, jsonCodec, defaultWorkerGroup);
                jobEngine.registerHandler(adapter);
                count++;
                log.debug("远程 Worker 已注册 @AtengJob 方法处理器: name={}, bean={}, method={}",
                        adapter.name(), beanName, entry.getKey().getName());
            }
        }
        return count;
    }

    private static boolean isFrameworkInternalPackage(String className) {
        return className.startsWith("org.springframework.")
                || className.startsWith("io.github.atengk.job.core.")
                || className.startsWith("io.github.atengk.job.engine.")
                || className.startsWith("io.github.atengk.job.transport.")
                || className.startsWith("io.github.atengk.job.worker.spring.autoconfigure.")
                || className.startsWith("io.github.atengk.job.worker.spring.logging.")
                || className.startsWith("io.github.atengk.job.worker.spring.observability.")
                || className.startsWith("io.github.atengk.job.worker.spring.json.")
                || className.startsWith("io.github.atengk.job.worker.spring.schema.")
                || className.startsWith("io.github.atengk.job.worker.spring.handler.");
    }
}
