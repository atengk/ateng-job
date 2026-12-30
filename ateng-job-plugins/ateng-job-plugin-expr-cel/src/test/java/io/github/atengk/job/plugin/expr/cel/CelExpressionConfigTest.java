package io.github.atengk.job.plugin.expr.cel;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link CelExpressionConfig} 默认值与参数范围校验单元测试。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class CelExpressionConfigTest {

    @Test
    void defaultsAndCustomBuilderProduceExpectedQuotas() {
        CelExpressionConfig defaults = CelExpressionConfig.defaults();
        assertThat(defaults.maxExpressionLength()).isEqualTo(CelExpressionConfig.DEFAULT_MAX_EXPRESSION_LENGTH);
        assertThat(defaults.maxParseRecursionDepth()).isEqualTo(CelExpressionConfig.DEFAULT_MAX_PARSE_RECURSION_DEPTH);
        assertThat(defaults.maxAstDepth()).isEqualTo(CelExpressionConfig.DEFAULT_MAX_AST_DEPTH);
        assertThat(defaults.maxAstNodeCount()).isEqualTo(CelExpressionConfig.DEFAULT_MAX_AST_NODE_COUNT);
        assertThat(defaults.maxComprehensionNesting()).isEqualTo(CelExpressionConfig.DEFAULT_MAX_COMPREHENSION_NESTING);
        assertThat(defaults.maxComprehensionIterations()).isEqualTo(CelExpressionConfig.DEFAULT_MAX_COMPREHENSION_ITERATIONS);
        assertThat(defaults.maxEvaluationSteps()).isEqualTo(CelExpressionConfig.DEFAULT_MAX_EVALUATION_STEPS);
        assertThat(defaults.maxRegexProgramSize()).isEqualTo(CelExpressionConfig.DEFAULT_MAX_REGEX_PROGRAM_SIZE);
        assertThat(defaults.maxCompileCacheSize()).isEqualTo(CelExpressionConfig.DEFAULT_MAX_COMPILE_CACHE_SIZE);

        CelExpressionConfig custom = CelExpressionConfig.builder()
                .maxExpressionLength(512)
                .maxParseRecursionDepth(16)
                .maxAstDepth(20)
                .maxAstNodeCount(128)
                .maxComprehensionNesting(1)
                .maxComprehensionIterations(200)
                .maxEvaluationSteps(500)
                .maxRegexProgramSize(256)
                .maxCompileCacheSize(64)
                .build();
        assertThat(custom.maxExpressionLength()).isEqualTo(512);
        assertThat(custom.maxParseRecursionDepth()).isEqualTo(16);
        assertThat(custom.maxAstDepth()).isEqualTo(20);
        assertThat(custom.maxAstNodeCount()).isEqualTo(128);
        assertThat(custom.maxComprehensionNesting()).isEqualTo(1);
        assertThat(custom.maxComprehensionIterations()).isEqualTo(200);
        assertThat(custom.maxEvaluationSteps()).isEqualTo(500);
        assertThat(custom.maxRegexProgramSize()).isEqualTo(256);
        assertThat(custom.maxCompileCacheSize()).isEqualTo(64);
    }

    @Test
    void rejectsOutOfRangeSandboxLimits() {
        assertThatThrownBy(() -> CelExpressionConfig.builder().maxExpressionLength(8).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxExpressionLength");
        assertThatThrownBy(() -> CelExpressionConfig.builder().maxParseRecursionDepth(2).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxParseRecursionDepth");
        assertThatThrownBy(() -> CelExpressionConfig.builder().maxAstDepth(200).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxAstDepth");
        assertThatThrownBy(() -> CelExpressionConfig.builder().maxAstNodeCount(8).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxAstNodeCount");
        assertThatThrownBy(() -> CelExpressionConfig.builder().maxComprehensionNesting(5).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxComprehensionNesting");
        assertThatThrownBy(() -> CelExpressionConfig.builder().maxComprehensionIterations(0).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxComprehensionIterations");
        assertThatThrownBy(() -> CelExpressionConfig.builder().maxEvaluationSteps(5).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxEvaluationSteps");
        assertThatThrownBy(() -> CelExpressionConfig.builder().maxRegexProgramSize(32).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxRegexProgramSize");
        assertThatThrownBy(() -> CelExpressionConfig.builder().maxCompileCacheSize(8).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxCompileCacheSize");
    }
}
