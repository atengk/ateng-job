package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.nio.charset.StandardCharsets;

/**
 * 与核心物理表列宽严格对齐的前置输入校验器。
 *
 * <p>在写库前拦截空白或超长字段，确保纯 Java {@code JobClient} 抛出 {@link IllegalArgumentException}
 * （实际类型 {@link JobValidationException}），HTTP 控制面稳定映射为 RFC 9457 {@code 400 INVALID_ARGUMENT}，
 * 避免依赖底层数据库方言抛出不一致的截断或写入错误。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class JobInputValidator {

    /** 对应主键及关联执行 ID {@code VARCHAR(36)}。 */
    public static final int MAX_ID_LENGTH = 36;

    /** 对应 {@code tenant_id VARCHAR(64)}。 */
    public static final int MAX_TENANT_ID_LENGTH = 64;

    /** 对应 {@code definition_key VARCHAR(128)}。 */
    public static final int MAX_DEFINITION_KEY_LENGTH = 128;

    /** 对应 {@code workflow_key VARCHAR(128)}。 */
    public static final int MAX_WORKFLOW_KEY_LENGTH = 128;

    /** 对应 {@code workflow_node_id} / {@code node_id VARCHAR(128)}。 */
    public static final int MAX_WORKFLOW_NODE_ID_LENGTH = 128;

    /** 对应 {@code worker_group VARCHAR(64)}。 */
    public static final int MAX_WORKER_GROUP_LENGTH = 64;

    /** 对应 {@code handler_name VARCHAR(128)}。 */
    public static final int MAX_HANDLER_NAME_LENGTH = 128;

    /** 对应 {@code display_name VARCHAR(255)}。 */
    public static final int MAX_DISPLAY_NAME_LENGTH = 255;

    /** 对应 {@code description VARCHAR(1024)}。 */
    public static final int MAX_DESCRIPTION_LENGTH = 1024;

    /** 对应 {@code biz_key VARCHAR(255)}。 */
    public static final int MAX_BIZ_KEY_LENGTH = 255;

    /** 对应 {@code calendar_key VARCHAR(128)}。 */
    public static final int MAX_CALENDAR_KEY_LENGTH = 128;

    /** 对应 {@code zone_id VARCHAR(64)}。 */
    public static final int MAX_ZONE_ID_LENGTH = 64;

    /** 对应 {@code triggered_by} / {@code updated_by} / {@code operator VARCHAR(128)}。 */
    public static final int MAX_ACTOR_LENGTH = 128;

    /** 对应 {@code ateng_job_definition_revision.reason VARCHAR(512)}。 */
    public static final int MAX_REVISION_REASON_LENGTH = 512;

    /** 对应 {@code trace_parent VARCHAR(128)}。 */
    public static final int MAX_TRACE_PARENT_LENGTH = 128;

    /** JSON 文本字段（{@code trigger_config}/{@code default_params}/{@code params_schema}/{@code params_snapshot}）保护上限（1 MiB 字符）。 */
    public static final int MAX_JSON_PAYLOAD_LENGTH = 1_048_576;

    /** 单次 {@code JobExecution} 结构化输出 {@code output_json} 默认最大 UTF-8 字节数上限（64 KiB，见 ADR-0012）。 */
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 64 * 1024;

    private JobInputValidator() {
    }

    /**
     * 去除首尾空白；若为 {@code null} 或全空白返回 {@code null}。
     */
    public static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 校验必填字符串非空白且不超过最大长度。
     *
     * @param value     原始输入
     * @param fieldName 字段名称
     * @param maxLength 最大允许字符长度
     * @return 去除首尾空白后的合法值
     */
    public static String requireNonBlankWithinLength(String value, String fieldName, int maxLength) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_ARGUMENT, fieldName + " 不能为空");
        }
        requireWithinLength(trimmed, fieldName, maxLength);
        return trimmed;
    }

    /**
     * 校验可选字符串（允许为 {@code null} 或空白，空白归一化为 {@code null}）不超过最大长度。
     *
     * @param value     原始输入
     * @param fieldName 字段名称
     * @param maxLength 最大允许字符长度
     * @return 归一化后的字符串或 {@code null}
     */
    public static String validateOptionalWithinLength(String value, String fieldName, int maxLength) {
        String trimmed = trimToNull(value);
        if (trimmed != null) {
            requireWithinLength(trimmed, fieldName, maxLength);
        }
        return trimmed;
    }

    /**
     * 校验可选字段若缺省则取默认值，并保证最终值不超过最大长度。
     *
     * @param value        原始输入
     * @param defaultValue 缺省值
     * @param fieldName    字段名称
     * @param maxLength    最大允许字符长度
     * @return 校验通过的非空字符串
     */
    public static String defaultOrWithinLength(String value, String defaultValue, String fieldName, int maxLength) {
        String trimmed = trimToNull(value);
        String effective = trimmed == null ? defaultValue : trimmed;
        requireWithinLength(effective, fieldName, maxLength);
        return effective;
    }

    /**
     * 校验非空字符串长度上限。
     *
     * @param value     待检字符串
     * @param fieldName 字段名称
     * @param maxLength 最大允许字符长度
     */
    public static void requireWithinLength(String value, String fieldName, int maxLength) {
        if (value != null && value.length() > maxLength) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    fieldName + " 长度不能超过 " + maxLength + " 个字符（当前 " + value.length() + "）"
            );
        }
    }

    /**
     * 校验长整型数值非负（为空时回退默认值）。
     *
     * @param value        输入值
     * @param defaultValue 缺省值
     * @param fieldName    字段名称
     * @return 非负长整型值
     */
    public static long nonNegativeOrDefault(Long value, long defaultValue, String fieldName) {
        if (value == null) {
            return defaultValue;
        }
        if (value < 0L) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    fieldName + " 不能为负数"
            );
        }
        return value;
    }

    /**
     * 校验整型数值非负（为空时回退默认值）。
     *
     * @param value        输入值
     * @param defaultValue 缺省值
     * @param fieldName    字段名称
     * @return 非负整型值
     */
    public static int nonNegativeIntOrDefault(Integer value, int defaultValue, String fieldName) {
        if (value == null) {
            return defaultValue;
        }
        if (value < 0) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    fieldName + " 不能为负数"
            );
        }
        return value;
    }

    /**
     * 统一校验 JSON 文本长度上限与语法合法性，供内核协调器、{@code DefaultJobClient} 与控制面共用。
     *
     * @param codec        JSON 编解码器
     * @param raw          原始 JSON 文本
     * @param fieldName    字段名称（用于错误提示）
     * @param errorCode    语法错误时抛出的结构化错误码
     * @param allowBlank   为 {@code true} 时空白文本归一化为 {@code null}；为 {@code false} 时空白直接报错
     * @return 校验通过且去除首尾空白的 JSON 文本（{@code allowBlank=true} 且为空白时返回 {@code null}）
     */
    public static String validateJsonPayload(JobJsonCodec codec,
                                             String raw,
                                             String fieldName,
                                             String errorCode,
                                             boolean allowBlank) {
        String trimmed = trimToNull(raw);
        if (trimmed == null) {
            if (allowBlank) {
                return null;
            }
            throw new JobValidationException(errorCode, fieldName + " JSON 字符串不能为空白");
        }
        requireWithinLength(trimmed, fieldName, MAX_JSON_PAYLOAD_LENGTH);
        try {
            codec.fromJson(trimmed, Object.class);
        } catch (RuntimeException ex) {
            throw new JobValidationException(errorCode, fieldName + " 不是合法 JSON: " + ex.getMessage(), ex);
        }
        return trimmed;
    }

    /**
     * 校验单次 {@code JobExecution} 的结构化输出 {@code output_json}：
     * 空白归一化为 {@code null}；非空时严格校验 UTF-8 字节上限与 JSON 语法合法性，绝不截断落盘。
     *
     * @param codec    JSON 编解码器
     * @param raw      原始输出 JSON 文本，可为空
     * @param maxBytes 允许的最大 UTF-8 字节数上限（必须大于 0）
     * @return 校验通过且去除首尾空白的 JSON 文本，或 {@code null}
     */
    public static String validateOutputJson(JobJsonCodec codec, String raw, int maxBytes) {
        if (maxBytes <= 0) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_ARGUMENT, "maxOutputBytes 必须大于 0");
        }
        String trimmed = trimToNull(raw);
        if (trimmed == null) {
            return null;
        }
        int byteLength = trimmed.getBytes(StandardCharsets.UTF_8).length;
        if (byteLength > maxBytes) {
            throw new JobValidationException(
                    JobValidationException.CODE_OUTPUT_LIMIT_EXCEEDED,
                    "output_json 大小超出上限: actualBytes=" + byteLength + ", maxBytes=" + maxBytes
            );
        }
        try {
            codec.fromJson(trimmed, Object.class);
        } catch (RuntimeException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_OUTPUT_JSON,
                    "output_json 不是合法 JSON: " + ex.getMessage(),
                    ex
            );
        }
        return trimmed;
    }
}
