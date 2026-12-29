package io.github.atengk.job.plugin.log.loki;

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
 * 虚拟线程架构守卫测试：强制 {@code ateng-job-plugin-log-loki} 生产源码零 {@code synchronized}，
 * 保障 JDK 21/25 虚拟线程执行 Loki HTTP 推送、查询与 WebSocket 尾随订阅时零 Carrier Pinning。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class LogLokiVirtualThreadGuardTest {

    private static final Pattern SYNCHRONIZED_KEYWORD = Pattern.compile("\\bsynchronized\\b");

    @Test
    void logLokiMainSourcesMustNotUseSynchronizedKeyword() throws IOException {
        Path srcRoot = Path.of("src/main/java").toAbsolutePath();
        assertThat(srcRoot).isDirectory();
        List<String> violations = new ArrayList<>();
        int scanned = 0;
        try (Stream<Path> files = Files.walk(srcRoot)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                scanned++;
                String stripped = stripCommentsAndStrings(Files.readString(file, StandardCharsets.UTF_8));
                if (SYNCHRONIZED_KEYWORD.matcher(stripped).find()) {
                    violations.add(srcRoot.relativize(file).toString());
                }
            }
        }
        assertThat(scanned).isGreaterThan(0);
        assertThat(violations)
                .as("ateng-job-plugin-log-loki 生产源码禁止使用 synchronized")
                .isEmpty();
    }

    private static String stripCommentsAndStrings(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int i = 0;
        int n = source.length();
        while (i < n) {
            char c = source.charAt(i);
            char next = i + 1 < n ? source.charAt(i + 1) : '\0';
            if (c == '/' && next == '/') {
                i += 2;
                while (i < n && source.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && next == '*') {
                i += 2;
                while (i + 1 < n && !(source.charAt(i) == '*' && source.charAt(i + 1) == '/')) {
                    i++;
                }
                i += 2;
            } else if (c == '"') {
                if (i + 2 < n && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                    i += 3;
                    while (i + 2 < n && !(source.charAt(i) == '"' && source.charAt(i + 1) == '"'
                            && source.charAt(i + 2) == '"')) {
                        i++;
                    }
                    i += 3;
                } else {
                    i++;
                    while (i < n && source.charAt(i) != '"') {
                        i += source.charAt(i) == '\\' ? 2 : 1;
                    }
                    i++;
                }
            } else if (c == '\'') {
                i++;
                while (i < n && source.charAt(i) != '\'') {
                    i += source.charAt(i) == '\\' ? 2 : 1;
                }
                i++;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}
