package io.github.atengk.job.plugin.event.rocketmq;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 虚拟线程一等兼容红线守卫（ADR-0006 / ADR-0010）：
 * 扫描 {@code ateng-job-plugin-event-rocketmq/src/main/java} 全部生产源码，强制断言零 {@code synchronized} 关键字。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class EventRocketMqVirtualThreadGuardTest {

    private static final Pattern SYNCHRONIZED_PATTERN = Pattern.compile("\\bsynchronized\\b");

    @Test
    void productionSourcesContainZeroSynchronizedKeywords() throws IOException {
        Path sourceRoot = Path.of("src/main/java");
        assertThat(sourceRoot).exists();

        List<String> violations = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(sourceRoot)) {
            for (Path file : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                String cleaned = stripCommentsAndStrings(Files.readString(file, StandardCharsets.UTF_8));
                if (SYNCHRONIZED_PATTERN.matcher(cleaned).find()) {
                    violations.add(sourceRoot.relativize(file).toString());
                }
            }
        }
        assertThat(violations)
                .as("ateng-job-plugin-event-rocketmq 生产源码严禁出现 synchronized，应使用 ReentrantLock/原子类兼容虚拟线程")
                .isEmpty();
    }

    private static String stripCommentsAndStrings(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        int i = 0;
        while (i < n) {
            char c = src.charAt(i);
            char next = i + 1 < n ? src.charAt(i + 1) : '\0';
            if (c == '/' && next == '/') {
                i += 2;
                while (i < n && src.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && next == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    i++;
                }
                i += 2;
            } else if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                while (i < n) {
                    char ch = src.charAt(i++);
                    if (ch == '\\' && i < n) {
                        i++;
                    } else if (ch == quote) {
                        break;
                    }
                }
                out.append(' ');
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}
