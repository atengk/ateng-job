package io.github.atengk.job.core.model;

/**
 * {@code JobHandler} 执行返回值，承载成功摘要或结构化失败原因。
 *
 * @param success      是否执行成功
 * @param summary      成功时的结果摘要，可为空
 * @param errorCode    失败时的错误码，可为空
 * @param errorMessage 失败时的简短说明，可为空
 * @param errorStack   失败时的异常堆栈，可为空
 * @author Ateng
 * @since 2026-12-27
 */
public record JobResult(
        boolean success,
        String summary,
        String errorCode,
        String errorMessage,
        String errorStack
) {

    public static JobResult ok() {
        return new JobResult(true, null, null, null, null);
    }

    public static JobResult ok(String summary) {
        return new JobResult(true, summary, null, null, null);
    }

    public static JobResult failed(String errorCode, String errorMessage) {
        return new JobResult(false, null, errorCode, errorMessage, null);
    }

    public static JobResult failed(String errorCode, String errorMessage, String errorStack) {
        return new JobResult(false, null, errorCode, errorMessage, errorStack);
    }
}
