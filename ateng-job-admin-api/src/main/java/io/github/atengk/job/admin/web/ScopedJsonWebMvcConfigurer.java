package io.github.atengk.job.admin.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * 在 Spring MVC 消息转换器链头部注册作用域限定的 {@link AtengJobScopedJsonMessageConverter}，
 * 隔离宿主全局 {@link ObjectMapper} 定制对目标端点的污染（#165 / ADR-0002）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
public final class ScopedJsonWebMvcConfigurer implements WebMvcConfigurer {

    private final AtengJobScopedJsonMessageConverter converter;

    public ScopedJsonWebMvcConfigurer(ObjectMapper cleanObjectMapper,
                                      Predicate<Class<?>> controllerPredicate) {
        this.converter = new AtengJobScopedJsonMessageConverter(
                Objects.requireNonNull(cleanObjectMapper, "cleanObjectMapper 不能为空"),
                Objects.requireNonNull(controllerPredicate, "controllerPredicate 不能为空")
        );
    }

    @Override
    public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        converters.add(0, converter);
    }
}
