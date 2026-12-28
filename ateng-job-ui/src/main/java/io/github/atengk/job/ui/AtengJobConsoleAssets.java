package io.github.atengk.job.ui;

import java.net.URL;

/**
 * {@code ateng-job-ui} 单 Jar 静态控制台资源的类路径坐标与探测辅助类。
 *
 * <p>当使用 {@code -Pbuild-ui} 构建发版产物时，前端 React 19 控制台与免登 {@code embed-sdk.js}
 * 均封装于 {@link #RESOURCE_ROOT} 类路径目录下，由 Spring Boot Starter 自动挂载提供服务。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class AtengJobConsoleAssets {

    /**
     * 单 Jar 内置控制台静态资源类路径根目录（不含尾斜杠）。
     */
    public static final String RESOURCE_ROOT = "META-INF/resources/ateng-job";

    /**
     * 控制台单页应用入口 HTML 类路径位置。
     */
    public static final String INDEX_HTML_RESOURCE = RESOURCE_ROOT + "/index.html";

    /**
     * 宿主免登 {@code iframe} 桥接 IIFE 脚本类路径位置。
     */
    public static final String EMBED_SDK_RESOURCE = RESOURCE_ROOT + "/embed-sdk.js";

    private AtengJobConsoleAssets() {
    }

    /**
     * 检查当前类路径是否已打包内置控制台静态首页产物（即以 {@code -Pbuild-ui} 联编）。
     *
     * @return 已包含 {@code index.html} 返回 {@code true}，纯 Java 零 Node 构建返回 {@code false}
     */
    public static boolean isBundled() {
        ClassLoader loader = AtengJobConsoleAssets.class.getClassLoader();
        URL url = loader == null
                ? ClassLoader.getSystemResource(INDEX_HTML_RESOURCE)
                : loader.getResource(INDEX_HTML_RESOURCE);
        return url != null;
    }
}
