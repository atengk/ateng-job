package io.github.atengk.job.engine;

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
 * 架构守卫测试：强制内核三模块生产源码零 {@code synchronized} 关键字，保障 JDK 21/25 虚拟线程零 Pinning。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class KernelVirtualThreadGuardTest {

    private static final Pattern SYNCHRONIZED_KEYWORD = Pattern.compile("\\bsynchronized\\b");

    @Test
    void kernelModulesMustNotUseSynchronizedKeyword() throws IOException {
        Path repoRoot = Path.of("").toAbsolutePath().getParent();
        List<String> modules = List.of("ateng-job-core", "ateng-job-storage-jdbc", "ateng-job-engine");
        List<String> violations = new ArrayList<>();

        int scannedFiles = 0;
        for (String module : modules) {
            Path srcRoot = repoRoot.resolve(module).resolve("src/main/java");
            assertThat(srcRoot)
                    .as("内核源码目录必须存在，避免测试假绿: %s", srcRoot)
                    .isDirectory();
            try (Stream<Path> files = Files.walk(srcRoot)) {
                for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    scannedFiles++;
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    String stripped = stripCommentsAndStrings(content);
                    if (SYNCHRONIZED_KEYWORD.matcher(stripped).find()) {
                        violations.add(repoRoot.relativize(file).toString());
                    }
                }
            }
        }

        assertThat(scannedFiles)
                .as("必须实际扫描到内核 Java 源码文件")
                .isGreaterThan(0);
        assertThat(violations)
                .as("内核三模块生产源码禁止使用 synchronized（应使用 ReentrantLock / Semaphore）")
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
