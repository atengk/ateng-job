package io.github.atengk.job.admin.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 命令行导出静态 OpenAPI 3.1.0 契约文件（供前端类型生成与 CI 零漂移校验复用）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class OpenApiSpecExporter {

    private OpenApiSpecExporter() {
    }

    public static void main(String[] args) throws IOException {
        Path out = args.length > 0 ? Path.of(args[0]) : Path.of("docs/openapi/ateng-job-admin-v1.json");
        String version = args.length > 1 ? args[1] : "0.3.0-SNAPSHOT";
        String json = new AdminOpenApiDocumentBuilder(new ObjectMapper().findAndRegisterModules(), version).buildJson();
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out, json, StandardCharsets.UTF_8);
    }
}
