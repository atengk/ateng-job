package io.github.atengk.job.plugin.expr.cel;

/**
 * {@code cel-java} 工作流条件表达式沙箱护栏与编译缓存不可变配置。
 *
 * <p>默认启用纵深防御配额，在保存校验期与运行求值期分别限制表达式长度、解析递归深度、
 * AST 深度/节点数、推导宏嵌套层数、正则程序规模、运行期推导迭代上限与单次求值总步数预算，
 * 避免恶意或失控表达式消耗调度线程 CPU 或堆内存。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
public final class CelExpressionConfig {

    public static final int DEFAULT_MAX_EXPRESSION_LENGTH = 4096;
    public static final int DEFAULT_MAX_PARSE_RECURSION_DEPTH = 32;
    public static final int DEFAULT_MAX_AST_DEPTH = 32;
    public static final int DEFAULT_MAX_AST_NODE_COUNT = 256;
    public static final int DEFAULT_MAX_COMPREHENSION_NESTING = 2;
    public static final int DEFAULT_MAX_COMPREHENSION_ITERATIONS = 1000;
    public static final int DEFAULT_MAX_EVALUATION_STEPS = 2000;
    public static final int DEFAULT_MAX_REGEX_PROGRAM_SIZE = 1000;
    public static final int DEFAULT_MAX_COMPILE_CACHE_SIZE = 1024;

    private static final int MIN_EXPRESSION_LENGTH = 16;
    private static final int MAX_EXPRESSION_LENGTH = 65536;
    private static final int MIN_DEPTH = 4;
    private static final int MAX_DEPTH = 128;
    private static final int MIN_AST_NODE_COUNT = 16;
    private static final int MAX_AST_NODE_COUNT = 4096;
    private static final int MAX_COMPREHENSION_NESTING_CAP = 4;
    private static final int MAX_COMPREHENSION_ITERATIONS_CAP = 100_000;
    private static final int MIN_EVALUATION_STEPS = 10;
    private static final int MAX_EVALUATION_STEPS_CAP = 500_000;
    private static final int MIN_REGEX_PROGRAM_SIZE = 64;
    private static final int MAX_REGEX_PROGRAM_SIZE_CAP = 10_000;
    private static final int MIN_COMPILE_CACHE_SIZE = 16;
    private static final int MAX_COMPILE_CACHE_SIZE_CAP = 65536;

    private final int maxExpressionLength;
    private final int maxParseRecursionDepth;
    private final int maxAstDepth;
    private final int maxAstNodeCount;
    private final int maxComprehensionNesting;
    private final int maxComprehensionIterations;
    private final int maxEvaluationSteps;
    private final int maxRegexProgramSize;
    private final int maxCompileCacheSize;

    private CelExpressionConfig(Builder builder) {
        this.maxExpressionLength = requireRange(
                builder.maxExpressionLength, MIN_EXPRESSION_LENGTH, MAX_EXPRESSION_LENGTH, "maxExpressionLength");
        this.maxParseRecursionDepth = requireRange(
                builder.maxParseRecursionDepth, MIN_DEPTH, MAX_DEPTH, "maxParseRecursionDepth");
        this.maxAstDepth = requireRange(
                builder.maxAstDepth, MIN_DEPTH, MAX_DEPTH, "maxAstDepth");
        this.maxAstNodeCount = requireRange(
                builder.maxAstNodeCount, MIN_AST_NODE_COUNT, MAX_AST_NODE_COUNT, "maxAstNodeCount");
        this.maxComprehensionNesting = requireRange(
                builder.maxComprehensionNesting, 0, MAX_COMPREHENSION_NESTING_CAP, "maxComprehensionNesting");
        this.maxComprehensionIterations = requireRange(
                builder.maxComprehensionIterations, 1, MAX_COMPREHENSION_ITERATIONS_CAP, "maxComprehensionIterations");
        this.maxEvaluationSteps = requireRange(
                builder.maxEvaluationSteps, MIN_EVALUATION_STEPS, MAX_EVALUATION_STEPS_CAP, "maxEvaluationSteps");
        this.maxRegexProgramSize = requireRange(
                builder.maxRegexProgramSize, MIN_REGEX_PROGRAM_SIZE, MAX_REGEX_PROGRAM_SIZE_CAP, "maxRegexProgramSize");
        this.maxCompileCacheSize = requireRange(
                builder.maxCompileCacheSize, MIN_COMPILE_CACHE_SIZE, MAX_COMPILE_CACHE_SIZE_CAP, "maxCompileCacheSize");
    }

    public static CelExpressionConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 单条 CEL 表达式最大字符数（Unicode 码点上限），默认 {@value #DEFAULT_MAX_EXPRESSION_LENGTH}。
     */
    public int maxExpressionLength() {
        return maxExpressionLength;
    }

    /**
     * 语法解析阶段允许的最大递归深度，默认 {@value #DEFAULT_MAX_PARSE_RECURSION_DEPTH}。
     */
    public int maxParseRecursionDepth() {
        return maxParseRecursionDepth;
    }

    /**
     * 编译后 AST 允许的最大树深，默认 {@value #DEFAULT_MAX_AST_DEPTH}。
     */
    public int maxAstDepth() {
        return maxAstDepth;
    }

    /**
     * 单条表达式允许的最大解析 AST 节点数，默认 {@value #DEFAULT_MAX_AST_NODE_COUNT}。
     */
    public int maxAstNodeCount() {
        return maxAstNodeCount;
    }

    /**
     * 推导宏（{@code all}/{@code exists}/{@code filter}/{@code map}）允许的最大嵌套层数，
     * 默认 {@value #DEFAULT_MAX_COMPREHENSION_NESTING}，用于静态阻断高次笛卡尔积复杂度。
     */
    public int maxComprehensionNesting() {
        return maxComprehensionNesting;
    }

    /**
     * 单次求值允许的推导宏累计最大迭代次数，默认 {@value #DEFAULT_MAX_COMPREHENSION_ITERATIONS}。
     */
    public int maxComprehensionIterations() {
        return maxComprehensionIterations;
    }

    /**
     * 单次求值允许的最大子表达式求值步数预算，默认 {@value #DEFAULT_MAX_EVALUATION_STEPS}。
     */
    public int maxEvaluationSteps() {
        return maxEvaluationSteps;
    }

    /**
     * RE2/J 正则表达式编译程序规模上限，默认 {@value #DEFAULT_MAX_REGEX_PROGRAM_SIZE}。
     */
    public int maxRegexProgramSize() {
        return maxRegexProgramSize;
    }

    /**
     * 已编译 CEL 程序的有界 LRU 缓存容量，默认 {@value #DEFAULT_MAX_COMPILE_CACHE_SIZE}。
     */
    public int maxCompileCacheSize() {
        return maxCompileCacheSize;
    }

    private static int requireRange(int value, int min, int max, String field) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(
                    field + " 必须在 [" + min + ", " + max + "] 范围内，当前值: " + value);
        }
        return value;
    }

    public static final class Builder {

        private int maxExpressionLength = DEFAULT_MAX_EXPRESSION_LENGTH;
        private int maxParseRecursionDepth = DEFAULT_MAX_PARSE_RECURSION_DEPTH;
        private int maxAstDepth = DEFAULT_MAX_AST_DEPTH;
        private int maxAstNodeCount = DEFAULT_MAX_AST_NODE_COUNT;
        private int maxComprehensionNesting = DEFAULT_MAX_COMPREHENSION_NESTING;
        private int maxComprehensionIterations = DEFAULT_MAX_COMPREHENSION_ITERATIONS;
        private int maxEvaluationSteps = DEFAULT_MAX_EVALUATION_STEPS;
        private int maxRegexProgramSize = DEFAULT_MAX_REGEX_PROGRAM_SIZE;
        private int maxCompileCacheSize = DEFAULT_MAX_COMPILE_CACHE_SIZE;

        private Builder() {
        }

        public Builder maxExpressionLength(int maxExpressionLength) {
            this.maxExpressionLength = maxExpressionLength;
            return this;
        }

        public Builder maxParseRecursionDepth(int maxParseRecursionDepth) {
            this.maxParseRecursionDepth = maxParseRecursionDepth;
            return this;
        }

        public Builder maxAstDepth(int maxAstDepth) {
            this.maxAstDepth = maxAstDepth;
            return this;
        }

        public Builder maxAstNodeCount(int maxAstNodeCount) {
            this.maxAstNodeCount = maxAstNodeCount;
            return this;
        }

        public Builder maxComprehensionNesting(int maxComprehensionNesting) {
            this.maxComprehensionNesting = maxComprehensionNesting;
            return this;
        }

        public Builder maxComprehensionIterations(int maxComprehensionIterations) {
            this.maxComprehensionIterations = maxComprehensionIterations;
            return this;
        }

        public Builder maxEvaluationSteps(int maxEvaluationSteps) {
            this.maxEvaluationSteps = maxEvaluationSteps;
            return this;
        }

        public Builder maxRegexProgramSize(int maxRegexProgramSize) {
            this.maxRegexProgramSize = maxRegexProgramSize;
            return this;
        }

        public Builder maxCompileCacheSize(int maxCompileCacheSize) {
            this.maxCompileCacheSize = maxCompileCacheSize;
            return this;
        }

        public CelExpressionConfig build() {
            return new CelExpressionConfig(this);
        }
    }
}
