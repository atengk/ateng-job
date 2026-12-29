package io.github.atengk.job.plugin.event.rabbitmq;

import io.github.atengk.job.core.model.ExecutionEvent;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * RabbitMQ 旁路事件 Routing Key 模板编译器与安全渲染器。
 *
 * <p>支持在模板中引用 {@code {tenantId}}、{@code {workerGroup}}、{@code {eventType}}
 * 与 {@code {definitionKey}} 占位符；编译期立即拦截未闭合花括号、未知占位符与控制字符，
 * 渲染期自动将各动态段中的 AMQP Topic 通配符/分隔符（{@code .}、{@code *}、{@code #} 与空白字符）
 * 规范化为 {@code _}，并按 AMQP 0-9-1 协议上限安全截断至 255 UTF-8 字节以内。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class RabbitMqRoutingKeyTemplate {

    /**
     * AMQP 0-9-1 shortstr 协议规定的 Routing Key 最大 UTF-8 字节长度。
     */
    public static final int MAX_AMQP_ROUTING_KEY_BYTES = 255;

    private static final String UNKNOWN_SEGMENT = "unknown";

    private final String pattern;
    private final List<Token> tokens;

    private RabbitMqRoutingKeyTemplate(String pattern, List<Token> tokens) {
        this.pattern = pattern;
        this.tokens = List.copyOf(tokens);
    }

    /**
     * 解析并校验 Routing Key 模板。
     *
     * @param rawPattern 模板字符串（例如 {@code ateng.job.{tenantId}.{workerGroup}.{eventType}}）
     * @return 预编译后的不可变模板实例
     */
    public static RabbitMqRoutingKeyTemplate parse(String rawPattern) {
        if (rawPattern == null) {
            throw new IllegalArgumentException("RabbitMQ routingKeyTemplate 不能为空");
        }
        rejectControlChars(rawPattern, "routingKeyTemplate");
        String trimmed = rawPattern.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("RabbitMQ routingKeyTemplate 不能为空白");
        }

        List<Token> parsed = new ArrayList<>();
        StringBuilder literal = new StringBuilder();
        int len = trimmed.length();
        int i = 0;
        while (i < len) {
            char ch = trimmed.charAt(i);
            if (ch == '{') {
                int closeIdx = trimmed.indexOf('}', i + 1);
                if (closeIdx < 0) {
                    throw new IllegalArgumentException("RabbitMQ routingKeyTemplate 存在未闭合的占位符: " + trimmed);
                }
                if (literal.length() > 0) {
                    parsed.add(Token.literal(literal.toString()));
                    literal.setLength(0);
                }
                String placeholder = trimmed.substring(i + 1, closeIdx).trim();
                Placeholder kind = Placeholder.fromName(placeholder);
                if (kind == null) {
                    throw new IllegalArgumentException(
                            "不支持的路由键占位符 [{" + placeholder + "}]，仅允许 {tenantId} / {workerGroup} / {eventType} / {definitionKey}");
                }
                parsed.add(Token.placeholder(kind));
                i = closeIdx + 1;
            } else if (ch == '}') {
                throw new IllegalArgumentException("RabbitMQ routingKeyTemplate 存在多余的闭合花括号: " + trimmed);
            } else {
                literal.append(ch);
                i++;
            }
        }
        if (literal.length() > 0) {
            parsed.add(Token.literal(literal.toString()));
        }
        return new RabbitMqRoutingKeyTemplate(trimmed, parsed);
    }

    /**
     * 返回规范化后的模板原文。
     *
     * @return 模板字符串
     */
    public String pattern() {
        return pattern;
    }

    /**
     * 使用给定领域事件渲染最终的 AMQP Routing Key。
     *
     * @param event 领域事件
     * @return 符合 AMQP 0-9-1 长度约束的 Routing Key
     */
    public String render(ExecutionEvent event) {
        Objects.requireNonNull(event, "event 不能为空");
        StringBuilder out = new StringBuilder(pattern.length() + 32);
        for (Token token : tokens) {
            if (token.placeholder == null) {
                out.append(token.literal);
            } else {
                out.append(sanitizeSegment(token.placeholder.extract(event)));
            }
        }
        return truncateUtf8(out.toString(), MAX_AMQP_ROUTING_KEY_BYTES);
    }

    @Override
    public String toString() {
        return pattern;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof RabbitMqRoutingKeyTemplate other)) {
            return false;
        }
        return pattern.equals(other.pattern);
    }

    @Override
    public int hashCode() {
        return pattern.hashCode();
    }

    private static String sanitizeSegment(String raw) {
        if (raw == null || raw.isBlank()) {
            return UNKNOWN_SEGMENT;
        }
        String trimmed = raw.trim();
        StringBuilder clean = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            // AMQP Topic Exchange 将 '.' 视为段分隔符、'*'/'#' 视为通配符，动态字段中的此类字符统一替换为 '_'
            if (ch == '.' || ch == '*' || ch == '#' || Character.isWhitespace(ch) || ch < 0x20 || ch == 0x7F) {
                clean.append('_');
            } else {
                clean.append(ch);
            }
        }
        return clean.isEmpty() ? UNKNOWN_SEGMENT : clean.toString();
    }

    private static String truncateUtf8(String value, int maxBytes) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return value;
        }
        // 按完整 Unicode 码点累加字节数，避免截断多字节 UTF-8 字符产生乱码
        StringBuilder sb = new StringBuilder();
        int usedBytes = 0;
        int i = 0;
        while (i < value.length()) {
            int cp = value.codePointAt(i);
            int charCount = Character.charCount(cp);
            int cpBytes = utf8Length(cp);
            if (usedBytes + cpBytes > maxBytes) {
                break;
            }
            sb.appendCodePoint(cp);
            usedBytes += cpBytes;
            i += charCount;
        }
        return sb.toString();
    }

    private static int utf8Length(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }

    private static void rejectControlChars(String value, String fieldName) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException(fieldName + " 不允许包含控制字符");
            }
        }
    }

    private enum Placeholder {
        TENANT_ID {
            @Override
            String extract(ExecutionEvent event) {
                return event.tenantId();
            }
        },
        WORKER_GROUP {
            @Override
            String extract(ExecutionEvent event) {
                return event.workerGroup();
            }
        },
        EVENT_TYPE {
            @Override
            String extract(ExecutionEvent event) {
                return event.type() == null ? null : event.type().name();
            }
        },
        DEFINITION_KEY {
            @Override
            String extract(ExecutionEvent event) {
                return event.definitionKey();
            }
        };

        abstract String extract(ExecutionEvent event);

        static Placeholder fromName(String name) {
            return switch (name) {
                case "tenantId" -> TENANT_ID;
                case "workerGroup" -> WORKER_GROUP;
                case "eventType" -> EVENT_TYPE;
                case "definitionKey" -> DEFINITION_KEY;
                default -> null;
            };
        }
    }

    private record Token(String literal, Placeholder placeholder) {
        static Token literal(String literal) {
            return new Token(literal, null);
        }

        static Token placeholder(Placeholder placeholder) {
            return new Token(null, placeholder);
        }
    }
}
