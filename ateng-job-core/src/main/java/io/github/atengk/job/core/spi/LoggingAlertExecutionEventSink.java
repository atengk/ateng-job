package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 默认告警留痕监听器：当三阶防风暴状态机触发告警（含上一冷却窗抑制汇总）或恢复事件时，
 * 输出结构化 SLF4J 日志，便于未对接外部通知插件的部署由既有日志采集体系即时感知。
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class LoggingAlertExecutionEventSink implements ExecutionEventSink {

    private static final Logger log = LoggerFactory.getLogger(LoggingAlertExecutionEventSink.class);

    @Override
    public void onEvent(ExecutionEvent event) {
        if (event == null || event.type() == null) {
            return;
        }
        if (event.type() == ExecutionEventType.ALERT_TRIGGERED) {
            log.warn("[AtengJob][ALERT_TRIGGERED] tenantId={}, definitionKey={}, workerGroup={}, executionId={}, "
                            + "attempt={}, consecutiveFailures={}, suppressedAlertCount={}, errorCode={}, summary={}",
                    event.tenantId(), event.definitionKey(), event.workerGroup(), event.executionId(),
                    event.attempt(), event.consecutiveFailures(), event.suppressedAlertCount(),
                    event.errorCode(), event.summary());
        } else if (event.type() == ExecutionEventType.ALERT_RECOVERED) {
            log.info("[AtengJob][ALERT_RECOVERED] tenantId={}, definitionKey={}, workerGroup={}, executionId={}, "
                            + "attempt={}, previousConsecutiveFailures={}, suppressedAlertCount={}, summary={}",
                    event.tenantId(), event.definitionKey(), event.workerGroup(), event.executionId(),
                    event.attempt(), event.consecutiveFailures(), event.suppressedAlertCount(),
                    event.summary());
        } else if (event.type() == ExecutionEventType.WORKFLOW_ALERT_TRIGGERED) {
            log.warn("[AtengJob][WORKFLOW_ALERT_TRIGGERED] tenantId={}, workflowKey={}, runId={}, "
                            + "consecutiveFailures={}, suppressedAlertCount={}, errorCode={}, summary={}",
                    event.tenantId(), event.definitionKey(), event.executionId(),
                    event.consecutiveFailures(), event.suppressedAlertCount(),
                    event.errorCode(), event.summary());
        } else if (event.type() == ExecutionEventType.WORKFLOW_ALERT_RECOVERED) {
            log.info("[AtengJob][WORKFLOW_ALERT_RECOVERED] tenantId={}, workflowKey={}, runId={}, "
                            + "previousConsecutiveFailures={}, suppressedAlertCount={}, summary={}",
                    event.tenantId(), event.definitionKey(), event.executionId(),
                    event.consecutiveFailures(), event.suppressedAlertCount(),
                    event.summary());
        }
    }
}
