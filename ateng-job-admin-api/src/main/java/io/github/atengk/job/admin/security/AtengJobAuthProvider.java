package io.github.atengk.job.admin.security;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Optional;

/**
 * 宿主鉴权与权限映射 SPI（零自建用户/RBAC 表，适配 Sa-Token / Shiro / JWT / 自研 RBAC）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@FunctionalInterface
public interface AtengJobAuthProvider {

    /**
     * 解析当前 HTTP 请求对应的 {@link JobPrincipal}。
     *
     * @param request 当前 Servlet 请求
     * @return 认证成功返回主体快照；未认证返回 {@link Optional#empty()}（控制面将响应 {@code 401 Unauthorized}）
     */
    Optional<JobPrincipal> resolve(HttpServletRequest request);

    /**
     * 返回鉴权模式标识（供 {@code GET /bootstrap} 展示）。
     *
     * @return 模式名，如 {@code allow-all} / {@code custom-spi} / {@code spring-security}
     */
    default String mode() {
        return "custom-spi";
    }
}
