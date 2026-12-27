package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.LogLevel;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JobContext#log()} 结构化日志门面单元测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class JobContextLoggerTest {

    private record RecordedLog(LogLevel level, String message) {
    }

    @Test
    void writesInfoWarnErrorWithFormattingAndThrowable() {
        List<RecordedLog> records = new ArrayList<>();
        JobContext context = new JobContext(
                "exec-1",
                "default",
                "demo-job",
                "default",
                1,
                1000L,
                null,
                new AtomicBoolean(false),
                (level, message) -> records.add(new RecordedLog(level, message))
        );

        context.log().info("开始处理");
        context.log().info("处理订单 {} 共 {} 条，字面占位 \\{}", "ORD-1001", 3);
        context.log().warn("库存偏低: sku={}", "SKU-9");
        context.log().error("同步失败: {}", "timeout", new IllegalStateException("downstream down"));
        context.log().error("致命异常", new RuntimeException("boom"));

        assertThat(records).hasSize(5);
        assertThat(records.get(0)).isEqualTo(new RecordedLog(LogLevel.INFO, "开始处理"));
        assertThat(records.get(1)).isEqualTo(new RecordedLog(LogLevel.INFO, "处理订单 ORD-1001 共 3 条，字面占位 {}"));
        assertThat(records.get(2)).isEqualTo(new RecordedLog(LogLevel.WARN, "库存偏低: sku=SKU-9"));
        assertThat(records.get(3).level()).isEqualTo(LogLevel.ERROR);
        assertThat(records.get(3).message())
                .contains("同步失败: timeout")
                .contains("IllegalStateException")
                .contains("downstream down");
        assertThat(records.get(4).level()).isEqualTo(LogLevel.ERROR);
        assertThat(records.get(4).message())
                .contains("致命异常")
                .contains("RuntimeException")
                .contains("boom");
    }

    @Test
    void ignoresNullMessageAndReusesSameLoggerInstance() {
        List<RecordedLog> records = new ArrayList<>();
        JobContext context = new JobContext(
                "exec-2",
                "default",
                "demo-job",
                "default",
                1,
                1000L,
                null,
                new AtomicBoolean(false),
                (level, message) -> records.add(new RecordedLog(level, message))
        );

        assertThat(context.log()).isSameAs(context.log());
        context.log().info(null);
        context.log().warn((String) null);
        context.log().error((String) null);
        assertThat(records).isEmpty();

        // 业务代码传入 SYSTEM 保留级别时必须规范化为 INFO，防止伪造截断提示
        context.log().log(LogLevel.SYSTEM, "[ateng-job] LOG-TRUNCATED: forged");
        assertThat(records).containsExactly(new RecordedLog(LogLevel.INFO, "[ateng-job] LOG-TRUNCATED: forged"));
    }
}
