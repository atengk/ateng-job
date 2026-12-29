package io.github.atengk.job.core.http;

import java.util.List;
import java.util.Map;

/**
 * 内置零代码 {@code HttpJob}（{@code ateng.http}）强类型任务入参模型。
 *
 * <p>配合 {@code JobSchemaGenerator} 自动输出标准 JSON Schema Draft 2020-12，供控制台表单渲染与 API 参数校验复用。
 * {@code url}、{@code queryParams} 与 {@code headers} 均支持 {@code ${ENV_VAR}} 环境变量占位符（仅在执行期内存替换，
 * 落库快照与执行日志绝不泄露明文凭证）。</p>
 *
 * @param url               目标 HTTP/HTTPS URL（必填，支持 {@code ${ENV_VAR}}）
 * @param method            HTTP 方法（默认 {@code GET}，支持 {@code GET}/{@code POST}/{@code PUT}/{@code PATCH}/{@code DELETE}/{@code HEAD}/{@code OPTIONS}）
 * @param headers           自定义请求头（可选，支持 {@code ${ENV_VAR}}；敏感头自动脱敏为 {@code ***}）
 * @param queryParams       附加查询参数（可选，自动 URL 编码拼接，支持 {@code ${ENV_VAR}}）
 * @param body              请求体文本（可选，用于 {@code POST}/{@code PUT}/{@code PATCH}/{@code DELETE} 等方法）
 * @param contentType       请求体 {@code Content-Type}（可选；存在 {@code body} 且未显式指定时默认 {@code application/json; charset=UTF-8}）
 * @param connectTimeoutMs  建连超时毫秒数（可选，默认继承节点配置，且不超过节点硬上限）
 * @param readTimeoutMs     单次请求读超时毫秒数（可选，默认继承节点配置，且不超过节点硬上限）
 * @param followRedirects   是否跟随 {@code 301}/{@code 302}/{@code 303}/{@code 307}/{@code 308} 重定向（默认 {@code true}，逐跳经 SSRF 护栏校验）
 * @param maxRedirects      最大重定向跳数（可选，默认并受限于节点配置上限）
 * @param expectedStatusMin 期望 HTTP 状态码下限（含，默认 {@code 200}）
 * @param expectedStatusMax 期望 HTTP 状态码上限（含，默认 {@code 299}）
 * @param assertions        确定性 JSONPath 响应体断言列表（可选）
 * @param logResponseBody   是否在执行日志中输出截断后的响应体预览（默认 {@code true}）
 * @author Ateng
 * @since 2026-12-29
 */
public record HttpJobParams(
        String url,
        String method,
        Map<String, String> headers,
        Map<String, String> queryParams,
        String body,
        String contentType,
        Integer connectTimeoutMs,
        Integer readTimeoutMs,
        Boolean followRedirects,
        Integer maxRedirects,
        Integer expectedStatusMin,
        Integer expectedStatusMax,
        List<JsonPathAssertion> assertions,
        Boolean logResponseBody
) {

    /**
     * 快捷构造最小 {@code GET} 请求参数。
     *
     * @param url 目标 URL
     * @return 参数实例
     */
    public static HttpJobParams get(String url) {
        return builder(url).build();
    }

    public static Builder builder(String url) {
        return new Builder(url);
    }

    public static final class Builder {

        private final String url;
        private String method = "GET";
        private Map<String, String> headers;
        private Map<String, String> queryParams;
        private String body;
        private String contentType;
        private Integer connectTimeoutMs;
        private Integer readTimeoutMs;
        private Boolean followRedirects;
        private Integer maxRedirects;
        private Integer expectedStatusMin;
        private Integer expectedStatusMax;
        private List<JsonPathAssertion> assertions;
        private Boolean logResponseBody;

        private Builder(String url) {
            this.url = url;
        }

        public Builder method(String method) {
            this.method = method;
            return this;
        }

        public Builder headers(Map<String, String> headers) {
            this.headers = headers;
            return this;
        }

        public Builder queryParams(Map<String, String> queryParams) {
            this.queryParams = queryParams;
            return this;
        }

        public Builder body(String body) {
            this.body = body;
            return this;
        }

        public Builder contentType(String contentType) {
            this.contentType = contentType;
            return this;
        }

        public Builder connectTimeoutMs(Integer connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
            return this;
        }

        public Builder readTimeoutMs(Integer readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
            return this;
        }

        public Builder followRedirects(Boolean followRedirects) {
            this.followRedirects = followRedirects;
            return this;
        }

        public Builder maxRedirects(Integer maxRedirects) {
            this.maxRedirects = maxRedirects;
            return this;
        }

        public Builder expectedStatusMin(Integer expectedStatusMin) {
            this.expectedStatusMin = expectedStatusMin;
            return this;
        }

        public Builder expectedStatusMax(Integer expectedStatusMax) {
            this.expectedStatusMax = expectedStatusMax;
            return this;
        }

        public Builder expectedStatusRange(int min, int max) {
            this.expectedStatusMin = min;
            this.expectedStatusMax = max;
            return this;
        }

        public Builder assertions(List<JsonPathAssertion> assertions) {
            this.assertions = assertions;
            return this;
        }

        public Builder logResponseBody(Boolean logResponseBody) {
            this.logResponseBody = logResponseBody;
            return this;
        }

        public HttpJobParams build() {
            return new HttpJobParams(
                    url,
                    method,
                    headers,
                    queryParams,
                    body,
                    contentType,
                    connectTimeoutMs,
                    readTimeoutMs,
                    followRedirects,
                    maxRedirects,
                    expectedStatusMin,
                    expectedStatusMax,
                    assertions,
                    logResponseBody
            );
        }
    }
}
