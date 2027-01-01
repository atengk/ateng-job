package io.github.atengk.job.spring;

import java.util.Locale;

/**
 * {@code ateng-job} Spring Boot 自动装配运行模式枚举（配置项 {@code ateng.job.mode}）。
 *
 * <p>置于零 Spring 依赖的 {@code ateng-job-core} 中供嵌入式 Starter、远程 Worker Starter、
 * 官方扩展插件与独立服务端共同引用，确保双 Starter 同类路径下按统一契约互斥切换且不破坏内核依赖边界。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public enum AtengJobMode {

    /**
     * 自动探测模式（默认）：存在 {@code DataSource} 且引入嵌入式 Starter 时装配嵌入式模式，
     * 否则由零 DB 远程 Worker Starter 接管。
     */
    AUTO("auto"),

    /**
     * 显式锁定嵌入式模式：仅允许嵌入式 Starter 及其配套插件生效，强制远程 Worker Starter 退让；
     * 若类路径缺少嵌入式 Starter 或容器无可用 {@code DataSource}，启动期快速失败。
     */
    EMBEDDED("embedded"),

    /**
     * 显式锁定远程执行器模式：即使容器存在 {@code DataSource} 与 WebMVC，也强制嵌入式 Starter
     * 与全部官方服务端/嵌入式扩展插件整体退让，仅由零 DB 远程 Worker Starter 生效；
     * 若类路径缺少远程 Worker Starter，启动期快速失败。
     */
    REMOTE("remote");

    /**
     * 自动装配模式配置键名（支持环境变量 {@code ATENG_JOB_MODE} 宽松绑定）。
     */
    public static final String PROPERTY_NAME = "ateng.job.mode";

    /**
     * 全局总开关配置键名（支持环境变量 {@code ATENG_JOB_ENABLED} 宽松绑定）。
     */
    public static final String ENABLED_PROPERTY_NAME = "ateng.job.enabled";

    private final String configValue;

    AtengJobMode(String configValue) {
        this.configValue = configValue;
    }

    /**
     * 返回标准小写配置值（{@code auto} / {@code embedded} / {@code remote}）。
     */
    public String configValue() {
        return configValue;
    }

    /**
     * 当前模式是否允许嵌入式 Starter 与官方嵌入式/服务端扩展插件参与装配。
     */
    public boolean allowsEmbedded() {
        return this == AUTO || this == EMBEDDED;
    }

    /**
     * 当前模式是否允许零 DB 远程 Worker Starter 参与装配。
     */
    public boolean allowsRemote() {
        return this == AUTO || this == REMOTE;
    }

    /**
     * 按 {@code ateng.job.enabled} 默认开启语义判断全局总开关是否生效：
     * 未配置（{@code null}）或忽略大小写与首尾空白后为 {@code true} 时返回 {@code true}，否则返回 {@code false}。
     *
     * @param rawEnabled 原始配置值
     * @return {@code true} 表示总开关启用
     */
    public static boolean isEnabledValue(String rawEnabled) {
        return rawEnabled == null || "true".equalsIgnoreCase(rawEnabled.trim());
    }

    /**
     * 解析 {@code ateng.job.mode} 原始配置值（忽略大小写与首尾空白）。
     *
     * <p>{@code null} 或纯空白字符串（例如未注入环境变量的 {@code ${ATENG_JOB_MODE:}}）回落为 {@link #AUTO}；
     * 其他任意非法值立即抛出 {@link IllegalArgumentException} 快速失败。</p>
     *
     * @param rawValue 原始配置文本
     * @return 解析后的运行模式
     * @throws IllegalArgumentException 配置值不在 {@code auto} / {@code embedded} / {@code remote} 范围内时抛出
     */
    public static AtengJobMode parse(String rawValue) {
        if (rawValue == null) {
            return AUTO;
        }
        String trimmed = rawValue.trim();
        if (trimmed.isEmpty()) {
            return AUTO;
        }
        return switch (trimmed.toLowerCase(Locale.ROOT)) {
            case "auto" -> AUTO;
            case "embedded" -> EMBEDDED;
            case "remote" -> REMOTE;
            default -> throw new IllegalArgumentException(
                    "非法的 " + PROPERTY_NAME + " 配置值: [" + rawValue
                            + "]；仅允许 auto、embedded 或 remote（大小写不敏感，留空等价于 auto）");
        };
    }
}
