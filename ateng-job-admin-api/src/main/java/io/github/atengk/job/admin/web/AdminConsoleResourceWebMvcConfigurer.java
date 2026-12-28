package io.github.atengk.job.admin.web;

import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.concurrent.TimeUnit;

/**
 * 单 Jar 内置控制台静态资源映射配置（服务 {@code classpath:/META-INF/resources/ateng-job/}）。
 *
 * <p>指纹化静态资产（{@code /assets/**}）启用长期不可变缓存；其余静态文件（如 {@code favicon.svg}、
 * 后续 {@code embed-sdk.js}）按根路径挂载，优先级低于 {@code RequestMappingHandlerMapping}，
 * 绝不拦截控制面 {@code /api/v1/**} 端点。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class AdminConsoleResourceWebMvcConfigurer implements WebMvcConfigurer {

    private static final String CLASSPATH_UI_ROOT = "classpath:/META-INF/resources/ateng-job/";
    private static final String CLASSPATH_UI_ASSETS = "classpath:/META-INF/resources/ateng-job/assets/";

    private final String normalizedBasePath;

    public AdminConsoleResourceWebMvcConfigurer(String configuredBasePath) {
        this.normalizedBasePath = AdminPathHelper.normalizeBasePath(configuredBasePath);
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String prefix = "/".equals(normalizedBasePath) ? "" : normalizedBasePath;
        registry.addResourceHandler(prefix + "/assets/**")
                .addResourceLocations(CLASSPATH_UI_ASSETS)
                .setCacheControl(CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic().immutable());
        registry.addResourceHandler(prefix + "/**")
                .addResourceLocations(CLASSPATH_UI_ROOT)
                .setCacheControl(CacheControl.noCache());
    }
}
