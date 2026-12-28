package io.github.atengk.job.spring.autoconfigure;

/**
 * 独立于 Servlet API 的控制面鉴权诊断快照，供启动生命周期输出安全提醒与运行态摘要，
 * 避免非 Web 宿主在缺少 {@code jakarta.servlet} 类路径时触发类加载异常。
 *
 * @param authMode         生效鉴权模式标识（如 {@code allow-all} / {@code spring-security} / {@code server-static-token}）
 * @param allowAllFallback 是否回退至嵌入式默认免鉴权实现（{@code AllowAllAtengJobAuthProvider}）
 * @author Ateng
 * @since 2026-12-28
 */
public record AtengJobAuthDiagnostic(String authMode, boolean allowAllFallback) {
}
