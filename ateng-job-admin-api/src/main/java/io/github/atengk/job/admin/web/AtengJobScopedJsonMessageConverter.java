package io.github.atengk.job.admin.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.lang.reflect.Type;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * 作用域严格限定于目标控制器集合的专用 Jackson {@link MappingJackson2HttpMessageConverter}（#165 / ADR-0002）。
 *
 * <p>设计要点：</p>
 * <ol>
 *   <li>反序列化阶段（{@link #canRead(Type, Class, MediaType)}）依据 Spring MVC 传入的控制器
 *       {@code contextClass} 精确匹配；</li>
 *   <li>序列化阶段（{@link #canWrite(Type, Class, MediaType)}）依据当前请求属性
 *       {@link HandlerMapping#BEST_MATCHING_HANDLER_ATTRIBUTE} 对应的 {@link HandlerMethod#getBeanType()}
 *       精确匹配（同步覆盖控制面正常响应、{@link AdminExceptionHandler} 异常体与异步 {@code DeferredResult}）；</li>
 *   <li>显式跳过 {@link CharSequence}、{@code byte[]}、{@link Resource}、{@link ResponseBodyEmitter}
 *       与 {@link StreamingResponseBody}，避免干扰 OpenAPI 原文响应、静态页面与 SSE 日志流；</li>
 *   <li>对非目标宿主控制器始终返回 {@code false}，确保对宿主业务接口与全局 Jackson 定制零侵入。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public final class AtengJobScopedJsonMessageConverter extends MappingJackson2HttpMessageConverter {

    private final Predicate<Class<?>> controllerPredicate;

    public AtengJobScopedJsonMessageConverter(ObjectMapper objectMapper,
                                              Predicate<Class<?>> controllerPredicate) {
        super(Objects.requireNonNull(objectMapper, "objectMapper 不能为空"));
        this.controllerPredicate = Objects.requireNonNull(controllerPredicate, "controllerPredicate 不能为空");
    }

    @Override
    public boolean canRead(Class<?> clazz, MediaType mediaType) {
        // 无控制器上下文时始终让位给带 contextClass 的 GenericHttpMessageConverter 路径或宿主默认转换器
        return false;
    }

    @Override
    public boolean canRead(Type type, Class<?> contextClass, MediaType mediaType) {
        if (contextClass == null || !controllerPredicate.test(contextClass) || isExcludedType(type, null)) {
            return false;
        }
        return super.canRead(type, contextClass, mediaType);
    }

    @Override
    public boolean canWrite(Class<?> clazz, MediaType mediaType) {
        if (!isCurrentRequestTargetController() || isExcludedClass(clazz)) {
            return false;
        }
        return super.canWrite(clazz, mediaType);
    }

    @Override
    public boolean canWrite(Type type, Class<?> clazz, MediaType mediaType) {
        if (!isCurrentRequestTargetController() || isExcludedType(type, clazz)) {
            return false;
        }
        return super.canWrite(type, clazz, mediaType);
    }

    private boolean isCurrentRequestTargetController() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes servletAttrs)) {
            return false;
        }
        Object handler = servletAttrs.getRequest().getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE);
        if (handler instanceof HandlerMethod handlerMethod) {
            return controllerPredicate.test(handlerMethod.getBeanType());
        }
        return false;
    }

    private static boolean isExcludedType(Type type, Class<?> clazz) {
        if (isExcludedClass(clazz)) {
            return true;
        }
        return type instanceof Class<?> rawClass && isExcludedClass(rawClass);
    }

    private static boolean isExcludedClass(Class<?> clazz) {
        if (clazz == null) {
            return false;
        }
        return CharSequence.class.isAssignableFrom(clazz)
                || clazz == byte[].class
                || Resource.class.isAssignableFrom(clazz)
                || ResponseBodyEmitter.class.isAssignableFrom(clazz)
                || StreamingResponseBody.class.isAssignableFrom(clazz);
    }
}
