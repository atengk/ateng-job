package io.github.atengk.job.plugin.expr.cel.spring;

import io.github.atengk.job.plugin.expr.cel.CelExpressionConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code cel-java} 沙箱高级表达式插件 Spring Boot 外部化配置属性（前缀 {@code ateng.job.expr.cel}）。
 *
 * @author Ateng
 * @since 2026-12-31
 */
@ConfigurationProperties(prefix = "ateng.job.expr.cel")
public class AtengJobCelExpressionProperties {

    /**
     * 是否激活 {@code cel-java} 沙箱高级表达式引擎插件（默认关闭，需显式开启）。
     */
    private boolean enabled = false;

    /**
     * 单条 CEL 表达式最大字符数（Unicode 码点上限，默认 {@code 4096}）。
     */
    private int maxExpressionLength = 4096;

    /**
     * 语法解析最大递归深度（默认 {@code 32}）。
     */
    private int maxParseRecursionDepth = 32;

    /**
     * 编译后 AST 最大树深（默认 {@code 32}）。
     */
    private int maxAstDepth = 32;

    /**
     * 单条表达式允许的最大解析 AST 节点数（默认 {@code 256}）。
     */
    private int maxAstNodeCount = 256;

    /**
     * 推导宏（{@code all}/{@code exists}/{@code filter}/{@code map}）最大嵌套层数（默认 {@code 2}）。
     */
    private int maxComprehensionNesting = 2;

    /**
     * 单次求值允许的推导宏累计最大迭代次数（默认 {@code 1000}）。
     */
    private int maxComprehensionIterations = 1000;

    /**
     * 单次求值允许的最大子表达式步数/成本预算（默认 {@code 2000}）。
     */
    private int maxEvaluationSteps = 2000;

    /**
     * RE2/J 正则编译程序规模上限（默认 {@code 1000}）。
     */
    private int maxRegexProgramSize = 1000;

    /**
     * 已编译 CEL 程序的有界 LRU 缓存容量（默认 {@code 1024}）。
     */
    private int maxCompileCacheSize = 1024;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMaxExpressionLength() {
        return maxExpressionLength;
    }

    public void setMaxExpressionLength(int maxExpressionLength) {
        this.maxExpressionLength = maxExpressionLength;
    }

    public int getMaxParseRecursionDepth() {
        return maxParseRecursionDepth;
    }

    public void setMaxParseRecursionDepth(int maxParseRecursionDepth) {
        this.maxParseRecursionDepth = maxParseRecursionDepth;
    }

    public int getMaxAstDepth() {
        return maxAstDepth;
    }

    public void setMaxAstDepth(int maxAstDepth) {
        this.maxAstDepth = maxAstDepth;
    }

    public int getMaxAstNodeCount() {
        return maxAstNodeCount;
    }

    public void setMaxAstNodeCount(int maxAstNodeCount) {
        this.maxAstNodeCount = maxAstNodeCount;
    }

    public int getMaxComprehensionNesting() {
        return maxComprehensionNesting;
    }

    public void setMaxComprehensionNesting(int maxComprehensionNesting) {
        this.maxComprehensionNesting = maxComprehensionNesting;
    }

    public int getMaxComprehensionIterations() {
        return maxComprehensionIterations;
    }

    public void setMaxComprehensionIterations(int maxComprehensionIterations) {
        this.maxComprehensionIterations = maxComprehensionIterations;
    }

    public int getMaxEvaluationSteps() {
        return maxEvaluationSteps;
    }

    public void setMaxEvaluationSteps(int maxEvaluationSteps) {
        this.maxEvaluationSteps = maxEvaluationSteps;
    }

    public int getMaxRegexProgramSize() {
        return maxRegexProgramSize;
    }

    public void setMaxRegexProgramSize(int maxRegexProgramSize) {
        this.maxRegexProgramSize = maxRegexProgramSize;
    }

    public int getMaxCompileCacheSize() {
        return maxCompileCacheSize;
    }

    public void setMaxCompileCacheSize(int maxCompileCacheSize) {
        this.maxCompileCacheSize = maxCompileCacheSize;
    }

    public CelExpressionConfig toConfig() {
        return CelExpressionConfig.builder()
                .maxExpressionLength(maxExpressionLength)
                .maxParseRecursionDepth(maxParseRecursionDepth)
                .maxAstDepth(maxAstDepth)
                .maxAstNodeCount(maxAstNodeCount)
                .maxComprehensionNesting(maxComprehensionNesting)
                .maxComprehensionIterations(maxComprehensionIterations)
                .maxEvaluationSteps(maxEvaluationSteps)
                .maxRegexProgramSize(maxRegexProgramSize)
                .maxCompileCacheSize(maxCompileCacheSize)
                .build();
    }
}
