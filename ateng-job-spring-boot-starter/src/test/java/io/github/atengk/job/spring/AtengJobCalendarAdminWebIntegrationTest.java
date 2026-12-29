package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.model.TenantScope;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 2 {@code ExclusionCalendar} 控制面 REST API、批量导入导出、Cron 日历预演与租户/权限矩阵集成测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AtengJobCalendarAdminWebIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @SpringBootApplication
    static class CalendarWebApp {

        @Bean
        AtengJobAuthProvider authProvider() {
            return request -> {
                String auth = request.getHeader("Authorization");
                if (auth == null || !auth.startsWith("Bearer ")) {
                    return Optional.empty();
                }
                String token = auth.substring("Bearer ".length()).trim();
                return switch (token) {
                    case "token-super" -> Optional.of(new JobPrincipal(
                            "platform-admin", "平台超管", JobPermission.all(), Set.of()));
                    case "token-tenant-a-ops" -> Optional.of(new JobPrincipal(
                            "tenant-a-ops", "租户A运维",
                            Set.of(JobPermission.READ, JobPermission.DEFINITION_WRITE),
                            Set.of()));
                    case "token-tenant-a-ro" -> Optional.of(new JobPrincipal(
                            "tenant-a-ro", "租户A只读",
                            Set.of(JobPermission.READ),
                            Set.of()));
                    default -> Optional.empty();
                };
            };
        }

        @Bean
        TenantScopeResolver tenantResolver() {
            return new TenantScopeResolver() {
                @Override
                public TenantScope resolve(HttpServletRequest request, JobPrincipal principal) {
                    return TenantScope.of("tenant-a");
                }

                @Override
                public Set<String> availableTenants(HttpServletRequest request, JobPrincipal principal) {
                    return Set.of("tenant-a", "tenant-b");
                }
            };
        }
    }

    @Test
    void verifiesCalendarCrudImportExportCronPreviewGlobalReadOnlyAndInUseProtection() throws Exception {
        String dbUrl = "jdbc:h2:mem:calendar_admin_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient http = HttpClient.newHttpClient();

        try (ConfigurableApplicationContext ctx = new SpringApplication(CalendarWebApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.enabled=true"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port + "/ateng-job/api/v1";

            // 1. 平台超管创建 global 公共法定节假日日历（排除 2026-10-01）
            Map<String, Object> createGlobalPayload = Map.of(
                    "calendarKey", "cn-holidays-2026",
                    "displayName", "2026 中国法定节假日",
                    "description", "平台统一维护",
                    "zoneId", "Asia/Shanghai",
                    "global", true,
                    "rules", Map.of(
                            "excludedDates", List.of("2026-10-01"),
                            "excludedRanges", List.of(),
                            "excludedDaysOfWeek", List.of(),
                            "excludedDailyWindows", List.of()
                    )
            );
            HttpResponse<String> globalCreated = send(http, "POST", base + "/calendars",
                    "token-super", null, MAPPER.writeValueAsString(createGlobalPayload));
            assertThat(globalCreated.statusCode()).isEqualTo(201);
            JsonNode globalNode = MAPPER.readTree(globalCreated.body());
            assertThat(globalNode.path("tenantId").asText()).isEqualTo("global");
            assertThat(globalNode.path("readOnly").asBoolean()).isFalse();
            assertThat(globalNode.path("version").asLong()).isZero();

            // 2. 普通租户运维（无 TENANT_ADMIN）对 global 日历严格只读：可 list/get，但增/改/删/导入 global 全部 403
            HttpResponse<String> listForTenantA = send(http, "GET", base + "/calendars?includeGlobal=true",
                    "token-tenant-a-ops", null, null);
            assertThat(listForTenantA.statusCode()).isEqualTo(200);
            JsonNode listItems = MAPPER.readTree(listForTenantA.body()).path("items");
            assertThat(listItems).hasSize(1);
            assertThat(listItems.get(0).path("tenantId").asText()).isEqualTo("global");
            assertThat(listItems.get(0).path("readOnly").asBoolean()).isTrue();

            HttpResponse<String> getResolved = send(http, "GET", base + "/calendars/cn-holidays-2026",
                    "token-tenant-a-ops", null, null);
            assertThat(getResolved.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(getResolved.body()).path("readOnly").asBoolean()).isTrue();

            assertThat(send(http, "POST", base + "/calendars", "token-tenant-a-ops", null,
                    MAPPER.writeValueAsString(Map.of("calendarKey", "illegal-global", "zoneId", "UTC", "global", true)))
                    .statusCode()).isEqualTo(403);
            assertThat(send(http, "POST", base + "/calendars", "token-tenant-a-ops", "global",
                    MAPPER.writeValueAsString(Map.of("calendarKey", "illegal-global-hdr", "zoneId", "UTC")))
                    .statusCode()).isEqualTo(403);
            assertThat(send(http, "PUT", base + "/calendars/cn-holidays-2026", "token-tenant-a-ops", null,
                    MAPPER.writeValueAsString(Map.of("displayName", "篡改公共日历", "version", 0)))
                    .statusCode()).isEqualTo(403);
            assertThat(send(http, "DELETE", base + "/calendars/cn-holidays-2026", "token-tenant-a-ops", null, null)
                    .statusCode()).isEqualTo(403);
            assertThat(send(http, "DELETE", base + "/calendars/cn-holidays-2026?scope=global",
                    "token-tenant-a-ops", null, null).statusCode()).isEqualTo(403);

            // 只读用户无 DEFINITION_WRITE，连自有租户日历也不允许写入 -> 403
            assertThat(send(http, "POST", base + "/calendars", "token-tenant-a-ro", null,
                    MAPPER.writeValueAsString(Map.of("calendarKey", "ro-deny", "zoneId", "UTC")))
                    .statusCode()).isEqualTo(403);

            // 3. POST /cron/preview 携带 calendarKey（先命中 global，跳过 2026-10-01）
            long fromMs = Instant.parse("2026-09-30T00:00:00Z").toEpochMilli();
            HttpResponse<String> previewGlobal = send(http, "POST", base + "/cron/preview",
                    "token-tenant-a-ops", null, MAPPER.writeValueAsString(Map.of(
                            "expression", "0 0 9 * * *",
                            "zoneId", "Asia/Shanghai",
                            "count", 3,
                            "fromMs", fromMs,
                            "calendarKey", "cn-holidays-2026"
                    )));
            assertThat(previewGlobal.statusCode()).isEqualTo(200);
            JsonNode prevGlobalJson = MAPPER.readTree(previewGlobal.body());
            assertThat(prevGlobalJson.path("calendarKey").asText()).isEqualTo("cn-holidays-2026");
            assertThat(prevGlobalJson.path("truncated").asBoolean()).isFalse();
            assertThat(prevGlobalJson.path("nextTimes")).hasSize(3);
            assertThat(prevGlobalJson.path("nextTimes").get(0).path("iso").asText()).startsWith("2026-09-30T09:00");
            assertThat(prevGlobalJson.path("nextTimes").get(1).path("iso").asText()).startsWith("2026-10-02T09:00");
            assertThat(prevGlobalJson.path("nextTimes").get(2).path("iso").asText()).startsWith("2026-10-03T09:00");

            // 不存在的 calendarKey 预演 -> 404
            assertThat(send(http, "POST", base + "/cron/preview", "token-tenant-a-ops", null,
                    MAPPER.writeValueAsString(Map.of("expression", "0 0 9 * * *", "calendarKey", "no-such-cal")))
                    .statusCode()).isEqualTo(404);

            // 4. 在 tenant-a 创建绑定 cn-holidays-2026（生效为 global）的启用中定义 -> 删除 global 返回 409 CALENDAR_IN_USE
            HttpResponse<String> defResp = send(http, "POST", base + "/definitions", "token-tenant-a-ops", null,
                    MAPPER.writeValueAsString(Map.of(
                            "definitionKey", "daily-billing",
                            "workerGroup", "default",
                            "handlerName", "billing-handler",
                            "triggerType", "CRON",
                            "triggerConfig", "{\"cron\":\"0 0 9 * * *\",\"zoneId\":\"Asia/Shanghai\"}",
                            "calendarKey", "cn-holidays-2026",
                            "enabled", true
                    )));
            assertThat(defResp.statusCode()).isEqualTo(201);
            long initialNextFire = MAPPER.readTree(defResp.body()).path("nextFireAt").asLong();

            HttpResponse<String> deleteInUse = send(http, "DELETE", base + "/calendars/cn-holidays-2026?scope=global",
                    "token-super", null, null);
            assertThat(deleteInUse.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(deleteInUse.body()).path("code").asText()).isEqualTo("CALENDAR_IN_USE");

            // 5. 平台超管更新 global 日历排除所有星期日（或扩展排除今日起连续 7 天）-> tenant-a 启用中定义 nextFireAt 立即联动重算
            java.time.LocalDate todayShanghai = Instant.now().atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
            List<String> nextSevenDays = java.util.stream.IntStream.range(0, 7)
                    .mapToObj(i -> todayShanghai.plusDays(i).toString())
                    .toList();
            HttpResponse<String> updateGlobal = send(http, "PUT", base + "/calendars/cn-holidays-2026",
                    "token-super", null, MAPPER.writeValueAsString(Map.of(
                            "displayName", "2026 法定节假日（已更新）",
                            "version", 0,
                            "global", true,
                            "rules", Map.of(
                                    "excludedDates", nextSevenDays,
                                    "excludedRanges", List.of(),
                                    "excludedDaysOfWeek", List.of(),
                                    "excludedDailyWindows", List.of()
                            )
                    )));
            assertThat(updateGlobal.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(updateGlobal.body()).path("version").asLong()).isEqualTo(1L);

            HttpResponse<String> defAfterUpdate = send(http, "GET", base + "/definitions/daily-billing",
                    "token-tenant-a-ops", null, null);
            assertThat(defAfterUpdate.statusCode()).isEqualTo(200);
            long recomputedNextFire = MAPPER.readTree(defAfterUpdate.body()).path("nextFireAt").asLong();
            assertThat(recomputedNextFire).isGreaterThan(initialNextFire);

            // 6. tenant-a 创建同名覆盖日历（排除 10-01 与 10-02）-> Cron 预演立刻按租户优先跳过 10-01 & 10-02
            HttpResponse<String> createTenantOverride = send(http, "POST", base + "/calendars",
                    "token-tenant-a-ops", null, MAPPER.writeValueAsString(Map.of(
                            "calendarKey", "cn-holidays-2026",
                            "displayName", "租户A定制假期",
                            "zoneId", "Asia/Shanghai",
                            "rules", Map.of(
                                    "excludedDates", List.of("2026-10-01", "2026-10-02"),
                                    "excludedRanges", List.of(),
                                    "excludedDaysOfWeek", List.of(),
                                    "excludedDailyWindows", List.of()
                            )
                    )));
            assertThat(createTenantOverride.statusCode()).isEqualTo(201);
            assertThat(MAPPER.readTree(createTenantOverride.body()).path("tenantId").asText()).isEqualTo("tenant-a");
            assertThat(MAPPER.readTree(createTenantOverride.body()).path("readOnly").asBoolean()).isFalse();

            HttpResponse<String> previewTenantOverride = send(http, "POST", base + "/cron/preview",
                    "token-tenant-a-ops", null, MAPPER.writeValueAsString(Map.of(
                            "expression", "0 0 9 * * *",
                            "zoneId", "Asia/Shanghai",
                            "count", 2,
                            "fromMs", fromMs,
                            "calendarKey", "cn-holidays-2026"
                    )));
            assertThat(previewTenantOverride.statusCode()).isEqualTo(200);
            JsonNode prevTenantJson = MAPPER.readTree(previewTenantOverride.body());
            assertThat(prevTenantJson.path("nextTimes").get(0).path("iso").asText()).startsWith("2026-09-30T09:00");
            assertThat(prevTenantJson.path("nextTimes").get(1).path("iso").asText()).startsWith("2026-10-03T09:00");

            // 7. 年度节假日批量 JSON 导出与导入（跨租户导入至 tenant-b，验证 overwrite=false 跳过与 overwrite=true 覆盖）
            HttpResponse<String> exported = send(http, "GET", base + "/calendars/export?includeGlobal=false",
                    "token-tenant-a-ops", null, null);
            assertThat(exported.statusCode()).isEqualTo(200);
            JsonNode exportJson = MAPPER.readTree(exported.body());
            assertThat(exportJson.path("formatVersion").asText()).isEqualTo("1.0");
            assertThat(exportJson.path("calendars")).hasSize(1);

            String importBodyOverwrite = MAPPER.writeValueAsString(Map.of(
                    "overwrite", true,
                    "calendars", MAPPER.convertValue(exportJson.path("calendars"), List.class)
            ));
            HttpResponse<String> importedB1 = send(http, "POST", base + "/calendars/import",
                    "token-super", "tenant-b", importBodyOverwrite);
            assertThat(importedB1.statusCode()).isEqualTo(200);
            JsonNode imp1 = MAPPER.readTree(importedB1.body());
            assertThat(imp1.path("tenantId").asText()).isEqualTo("tenant-b");
            assertThat(imp1.path("created").asInt()).isEqualTo(1);
            assertThat(imp1.path("updated").asInt()).isZero();
            assertThat(imp1.path("skipped").asInt()).isZero();

            // 再次以 overwrite=false 导入 -> 跳过 1 条
            String importBodySkip = MAPPER.writeValueAsString(Map.of(
                    "overwrite", false,
                    "calendars", MAPPER.convertValue(exportJson.path("calendars"), List.class)
            ));
            HttpResponse<String> importedB2 = send(http, "POST", base + "/calendars/import",
                    "token-super", "tenant-b", importBodySkip);
            assertThat(importedB2.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(importedB2.body()).path("skipped").asInt()).isEqualTo(1);

            // 再次以 overwrite=true 导入 -> 覆盖更新 1 条
            HttpResponse<String> importedB3 = send(http, "POST", base + "/calendars/import",
                    "token-super", "tenant-b", importBodyOverwrite);
            assertThat(importedB3.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(importedB3.body()).path("updated").asInt()).isEqualTo(1);

            // 普通租户导入至 global 域 -> 403
            assertThat(send(http, "POST", base + "/calendars/import", "token-tenant-a-ops", null,
                    MAPPER.writeValueAsString(Map.of(
                            "global", true,
                            "calendars", MAPPER.convertValue(exportJson.path("calendars"), List.class)
                    ))).statusCode()).isEqualTo(403);

            // 8. 校验评审边界契约：
            // 8a. 缺失 version 更新返回 400 VERSION_REQUIRED；DELETE 传非法 scope=resolved 返回 400
            HttpResponse<String> missingVersion = send(http, "PUT", base + "/calendars/cn-holidays-2026",
                    "token-tenant-a-ops", null, MAPPER.writeValueAsString(Map.of("displayName", "无版本号")));
            assertThat(missingVersion.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(missingVersion.body()).path("code").asText()).isEqualTo("VERSION_REQUIRED");

            HttpResponse<String> badDeleteScope = send(http, "DELETE",
                    base + "/calendars/cn-holidays-2026?scope=resolved", "token-tenant-a-ops", null, null);
            assertThat(badDeleteScope.statusCode()).isEqualTo(400);

            // 8b. 新增仅存于 global 的日历 global-only-2026：
            //     - TENANT_ADMIN 在 tenant-a 域未指定 global 写操作时应返 404（绝不误报 403）；
            //     - includeGlobal=true 导出时同名 cn-holidays-2026 自动按租户优先去重，并保留 global-only-2026，且可直接回传导入！
            HttpResponse<String> createGlobalOnly = send(http, "POST", base + "/calendars",
                    "token-super", "global", MAPPER.writeValueAsString(Map.of(
                            "calendarKey", "global-only-2026",
                            "displayName", "仅全局日历",
                            "zoneId", "UTC",
                            "rules", Map.of(
                                    "excludedDates", List.of(),
                                    "excludedRanges", List.of(),
                                    "excludedDaysOfWeek", List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"),
                                    "excludedDailyWindows", List.of()
                            )
                    )));
            assertThat(createGlobalOnly.statusCode()).isEqualTo(201);

            assertThat(send(http, "PUT", base + "/calendars/global-only-2026", "token-super", "tenant-a",
                    MAPPER.writeValueAsString(Map.of("version", 0, "displayName", "不存在于 tenant-a"))).statusCode())
                    .isEqualTo(404);
            assertThat(send(http, "DELETE", base + "/calendars/global-only-2026", "token-super", "tenant-a", null)
                    .statusCode()).isEqualTo(404);

            // 8c. POST /cron/preview 命中全周 7 天排除上限 -> 200 且 truncated=true, nextTimes=[]
            HttpResponse<String> truncatedPreview = send(http, "POST", base + "/cron/preview",
                    "token-tenant-a-ops", null, MAPPER.writeValueAsString(Map.of(
                            "expression", "0 0 9 * * *",
                            "zoneId", "UTC",
                            "count", 3,
                            "fromMs", fromMs,
                            "calendarKey", "global-only-2026"
                    )));
            assertThat(truncatedPreview.statusCode()).isEqualTo(200);
            JsonNode truncatedJson = MAPPER.readTree(truncatedPreview.body());
            assertThat(truncatedJson.path("truncated").asBoolean()).isTrue();
            assertThat(truncatedJson.path("nextTimes")).isEmpty();

            // 8d. GET /calendars/export?includeGlobal=true 租户覆盖同名去重并完整回传 POST /calendars/import
            HttpResponse<String> mergedExport = send(http, "GET", base + "/calendars/export?includeGlobal=true",
                    "token-tenant-a-ops", null, null);
            assertThat(mergedExport.statusCode()).isEqualTo(200);
            JsonNode mergedExportJson = MAPPER.readTree(mergedExport.body());
            assertThat(mergedExportJson.path("calendars")).hasSize(2);
            // cn-holidays-2026 必须取租户 A 的覆盖版本而非 global 版本
            assertThat(mergedExportJson.path("calendars").get(0).path("calendarKey").asText()).isEqualTo("cn-holidays-2026");
            assertThat(mergedExportJson.path("calendars").get(0).path("displayName").asText()).isEqualTo("租户A定制假期");
            assertThat(mergedExportJson.path("calendars").get(1).path("calendarKey").asText()).isEqualTo("global-only-2026");

            HttpResponse<String> roundTripImport = send(http, "POST", base + "/calendars/import",
                    "token-super", "tenant-c", MAPPER.writeValueAsString(Map.of(
                            "overwrite", false,
                            "calendars", MAPPER.convertValue(mergedExportJson.path("calendars"), List.class)
                    )));
            assertThat(roundTripImport.statusCode()).isEqualTo(200);
            JsonNode roundTripJson = MAPPER.readTree(roundTripImport.body());
            assertThat(roundTripJson.path("created").asInt()).isEqualTo(2);
            assertThat(roundTripJson.path("skipped").asInt()).isZero();
        }
    }

    private static HttpResponse<String> send(HttpClient http,
                                             String method,
                                             String url,
                                             String token,
                                             String tenantHeader,
                                             String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (tenantHeader != null) {
            builder.header("X-Tenant-Id", tenantHeader);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
