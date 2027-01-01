package io.github.atengk.job.server.token;

import io.github.atengk.job.server.ServerAuthMode;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 宽松绑定条件：当 {@code ateng.job.server.auth.mode} 解析为支持托管 {@code AccessToken} 的模式
 * （{@link ServerAuthMode#ACCESS_TOKEN} 或 {@link ServerAuthMode#TRUSTED_HEADER_OR_ACCESS_TOKEN}）
 * 时返回 {@code true}（兼容大小写与连字符/下划线环境变量写法）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
public final class AccessTokenModeCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        ServerAuthMode mode = Binder.get(context.getEnvironment())
                .bind("ateng.job.server.auth.mode", ServerAuthMode.class)
                .orElse(ServerAuthMode.NONE);
        return mode.supportsAccessTokens();
    }
}
