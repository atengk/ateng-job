package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;

/**
 * {@code JobHandler} 执行返回值，承载成功摘要、受控结构化输出 {@code output} 或结构化失败原因。
 *
 * @param success      是否执行成功
 * @param summary      成功时的结果摘要，可为空
 * @param errorCode    失败时的错误码，可为空
 * @param errorMessage 失败时的简短说明，可为空
 * @param errorStack   失败时的异常堆栈，可为空
 * @param output       成功时附带的小体量结构化 JSON 输出（默认上限 64 KiB，供分片 Reduce 与工作流上下文消费），可为空
 * @author Ateng
 * @since 2026-12-27
 */
public record JobResult(
        boolean success,
        String summary,
        String errorCode,
        String errorMessage,
        String errorStack,
        String output
) {

    /**
     * 单次执行 {@code output_json} 默认最大 UTF-8 字节上限（64 KiB）。
     */
    public static final int DEFAULT_MAX_OUTPUT_BYTES = JobInputValidator.DEFAULT_MAX_OUTPUT_BYTES;

    /**
     * 输出超限结算失败错误码。
     */
    public static final String ERROR_CODE_OUTPUT_LIMIT_EXCEEDED = JobValidationException.CODE_OUTPUT_LIMIT_EXCEEDED;

    /**
     * 向后兼容 5 参构造器（缺省 {@code output = null}）。
     */
    public JobResult(
            boolean success,
            String summary,
            String errorCode,
            String errorMessage,
            String errorStack
    ) {
        this(success, summary, errorCode, errorMessage, errorStack, null);
    }

    public static JobResult ok() {
        return new JobResult(true, null, null, null, null, null);
    }

    public static JobResult ok(String summary) {
        return new JobResult(true, summary, null, null, null, null);
    }

    /**
     * 构造携带受控结构化 JSON 输出的成功结果。
     *
     * @param output 结构化 JSON 输出字符串，可为空
     * @return 成功结果
     */
    public static JobResult okWithOutput(String output) {
        return new JobResult(true, null, null, null, null, output);
    }

    /**
     * 构造同时携带展示摘要与受控结构化 JSON 输出的成功结果。
     *
     * @param summary 展示摘要，可为空
     * @param output  结构化 JSON 输出字符串，可为空
     * @return 成功结果
     */
    public static JobResult ok(String summary, String output) {
        return new JobResult(true, summary, null, null, null, output);
    }

    public static JobResult failed(String errorCode, String errorMessage) {
        return new JobResult(false, null, errorCode, errorMessage, null, null);
    }

    public static JobResult failed(String errorCode, String errorMessage, String errorStack) {
        return new JobResult(false, null, errorCode, errorMessage, errorStack, null);
    }
}
