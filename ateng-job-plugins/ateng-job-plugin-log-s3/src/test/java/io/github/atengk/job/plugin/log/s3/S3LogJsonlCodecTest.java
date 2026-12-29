package io.github.atengk.job.plugin.log.s3;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link S3LogJsonlCodec} {@code .jsonl.gz} 压缩编码、流式游标解压与防深嵌套单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class S3LogJsonlCodecTest {

    @Test
    void roundTripsCompressedJsonlWithEscapingDedupAndCursorSlicing() throws Exception {
        long t0 = 1_798_540_800_000L;
        List<ExecutionLogEntry> raw = List.of(
                new ExecutionLogEntry("exec-1", 1, 3, "t1", LogLevel.ERROR, t0 + 3, "line 3 中文\nwith \"quotes\" and \\slash"),
                new ExecutionLogEntry("exec-1", 1, 1, "t1", null, t0 + 1, "line 1"),
                new ExecutionLogEntry("exec-1", 1, 2, "t1", LogLevel.WARN, t0 + 2, "line 2"),
                new ExecutionLogEntry("exec-1", 1, 2, "t1", LogLevel.WARN, t0 + 2, "line 2 dup")
        );

        byte[] gz = S3LogJsonlCodec.encodeGzipJsonl(raw);
        assertThat(gz.length).isPositive();

        // 全量读取严格按 seq 升序且去重，null level 兜底为 INFO
        List<ExecutionLogEntry> all = S3LogJsonlCodec.readAllFromGzipStream(new ByteArrayInputStream(gz));
        assertThat(all).hasSize(3);
        assertThat(all).extracting(ExecutionLogEntry::seq).containsExactly(1L, 2L, 3L);
        assertThat(all.get(0).level()).isEqualTo(LogLevel.INFO);
        assertThat(all.get(2).message()).isEqualTo("line 3 中文\nwith \"quotes\" and \\slash");

        // 流式游标查询 afterSeq=1, limit=1 精准返回 seq=2
        List<ExecutionLogEntry> slice = S3LogJsonlCodec.queryFromGzipStream(
                new ByteArrayInputStream(gz), "exec-1", 1, 1L, 1);
        assertThat(slice).hasSize(1);
        assertThat(slice.get(0).seq()).isEqualTo(2L);
        assertThat(slice.get(0).message()).isEqualTo("line 2");
    }

    @Test
    void rejectsDeeplyNestedJsonPayload() {
        String deep = "{\"a\":".repeat(40) + "1" + "}".repeat(40);
        assertThatThrownBy(() -> S3LogJsonlCodec.parseJsonLine(deep))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("嵌套深度");
    }
}
