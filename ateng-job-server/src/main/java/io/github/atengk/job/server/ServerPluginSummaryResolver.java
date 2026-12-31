package io.github.atengk.job.server;

import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LoggingAlertExecutionEventSink;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.SearchableJobLogStore;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.plugin.event.kafka.KafkaExecutionEventSink;
import io.github.atengk.job.plugin.event.rabbitmq.RabbitMqExecutionEventSink;
import io.github.atengk.job.plugin.event.rocketmq.RocketMqExecutionEventSink;
import io.github.atengk.job.plugin.event.webhook.WebhookExecutionEventSink;
import io.github.atengk.job.plugin.log.clickhouse.ClickHouseJobLogStore;
import io.github.atengk.job.plugin.log.es.EsJobLogStore;
import io.github.atengk.job.plugin.log.loki.LokiJobLogStore;
import io.github.atengk.job.plugin.log.s3.S3JobLogStore;
import io.github.atengk.job.plugin.wakeup.redis.RedisScheduleWakeupNotifier;
import io.github.atengk.job.server.worker.WorkerTransportService;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.wakeup.PostgresListenWakeupNotifier;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code ateng-job-server} 已激活内置/外置插件摘要解析器，供就绪健康指示器输出清晰可读的插件状态，
 * 与安全鉴权配置解耦，并避免向外部响应泄漏 JVM Lambda 合成类名。
 *
 * @author Ateng
 * @since 2026-12-30
 */
final class ServerPluginSummaryResolver {

    private static final String S3_ARCHIVE_SINK_BEAN_NAME = "atengJobS3ArchiveEventSink";
    private static final String ES_FLUSH_SINK_BEAN_NAME = "atengJobEsLogFlushEventSink";
    private static final String CLICKHOUSE_FLUSH_SINK_BEAN_NAME = "atengJobClickHouseLogFlushEventSink";

    private ServerPluginSummaryResolver() {
    }

    static Map<String, Object> resolve(ListableBeanFactory beanFactory,
                                       ObjectProvider<ScheduleWakeupNotifier> wakeupNotifierProvider,
                                       ObjectProvider<JobLogStore> logStoreProvider,
                                       ObjectProvider<HttpJobHandler> httpJobHandlerProvider,
                                       ObjectProvider<WorkerTransportService> workerTransportServiceProvider) {
        JobLogStore logStore = logStoreProvider.getIfAvailable();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("wakeup", classifyWakeup(wakeupNotifierProvider.getIfAvailable()));
        summary.put("logStore", classifyLogStore(logStore));
        summary.put("logSearch", logStore instanceof SearchableJobLogStore);
        summary.put("celExpression", hasCelEvaluator(beanFactory));
        summary.put("eventSinks", classifyEventSinks(beanFactory.getBeansOfType(ExecutionEventSink.class)));
        summary.put("workerTransport", workerTransportServiceProvider.getIfAvailable() != null);
        summary.put("httpJob", httpJobHandlerProvider.getIfAvailable() != null);
        return summary;
    }

    private static String classifyWakeup(ScheduleWakeupNotifier notifier) {
        if (notifier instanceof RedisScheduleWakeupNotifier) {
            return "redis";
        }
        if (notifier instanceof PostgresListenWakeupNotifier) {
            return "postgres-listen";
        }
        if (notifier instanceof InMemoryScheduleWakeupNotifier || notifier == null) {
            return "in-memory";
        }
        return sanitizeClassName(notifier.getClass());
    }

    private static String classifyLogStore(JobLogStore logStore) {
        if (logStore instanceof LokiJobLogStore) {
            return "loki";
        }
        if (logStore instanceof S3JobLogStore) {
            return "s3";
        }
        if (logStore instanceof EsJobLogStore) {
            return "es";
        }
        if (logStore instanceof ClickHouseJobLogStore) {
            return "clickhouse";
        }
        if (logStore instanceof JdbcJobLogStore || logStore == null) {
            return "jdbc";
        }
        return sanitizeClassName(logStore.getClass());
    }

    private static boolean hasCelEvaluator(ListableBeanFactory beanFactory) {
        for (WorkflowConditionEvaluator evaluator : beanFactory.getBeansOfType(WorkflowConditionEvaluator.class).values()) {
            if (evaluator != null && evaluator.supportedType() == ConditionExpressionType.CEL) {
                return true;
            }
        }
        return false;
    }

    private static List<String> classifyEventSinks(Map<String, ExecutionEventSink> sinkBeans) {
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, ExecutionEventSink> entry : sinkBeans.entrySet()) {
            String beanName = entry.getKey();
            ExecutionEventSink sink = entry.getValue();
            if (sink == null) {
                continue;
            }
            if (sink instanceof LoggingAlertExecutionEventSink) {
                names.add("logging-alert");
            } else if (S3_ARCHIVE_SINK_BEAN_NAME.equals(beanName)) {
                names.add("s3-archive");
            } else if (ES_FLUSH_SINK_BEAN_NAME.equals(beanName)) {
                names.add("es-flush");
            } else if (CLICKHOUSE_FLUSH_SINK_BEAN_NAME.equals(beanName)) {
                names.add("clickhouse-flush");
            } else if (sink instanceof WebhookExecutionEventSink) {
                names.add("webhook");
            } else if (sink instanceof KafkaExecutionEventSink) {
                names.add("kafka");
            } else if (sink instanceof RabbitMqExecutionEventSink) {
                names.add("rabbitmq");
            } else if (sink instanceof RocketMqExecutionEventSink) {
                names.add("rocketmq");
            } else {
                names.add(sanitizeBeanOrClassName(beanName, sink.getClass()));
            }
        }
        return List.copyOf(names);
    }

    private static String sanitizeBeanOrClassName(String beanName, Class<?> type) {
        String simple = type.getSimpleName();
        if (simple.isEmpty() || simple.contains("$$")) {
            return beanName;
        }
        return simple;
    }

    private static String sanitizeClassName(Class<?> type) {
        String simple = type.getSimpleName();
        int syntheticIdx = simple.indexOf("$$");
        return syntheticIdx > 0 ? simple.substring(0, syntheticIdx) : simple;
    }
}
