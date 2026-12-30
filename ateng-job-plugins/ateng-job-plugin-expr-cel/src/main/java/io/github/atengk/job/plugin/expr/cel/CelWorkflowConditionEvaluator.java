package io.github.atengk.job.plugin.expr.cel;

import com.google.protobuf.NullValue;
import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import dev.cel.bundle.Cel;
import dev.cel.bundle.CelFactory;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelOptions;
import dev.cel.common.CelValidationException;
import dev.cel.common.CelValidationResult;
import dev.cel.common.ast.CelConstant;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.exceptions.CelIterationLimitExceededException;
import dev.cel.common.exceptions.CelRuntimeException;
import dev.cel.common.navigation.CelNavigableAst;
import dev.cel.common.navigation.CelNavigableExpr;
import dev.cel.common.types.CelType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.SimpleType;
import dev.cel.parser.CelStandardMacro;
import dev.cel.runtime.CelEvaluationException;
import dev.cel.runtime.CelRuntime;
import dev.cel.validator.CelValidator;
import dev.cel.validator.CelValidatorFactory;
import dev.cel.validator.validators.AstDepthLimitValidator;
import dev.cel.validator.validators.ComprehensionNestingLimitValidator;
import dev.cel.validator.validators.RegexLiteralValidator;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.model.WorkflowEvaluationContext;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 基于 Google {@code cel-java}（Apache-2.0 {@code dev.cel:cel}）的只读沙箱工作流条件求值器。
 *
 * <p>主流程概览：</p>
 * <ol>
 *   <li>初始化阶段：仅向 CEL 标准环境声明 {@code workflow} 与 {@code nodes} 两个只读映射变量，
 *       严禁注册任何文件、网络、系统环境或 Java 反射扩展函数，并开启解析长度/深度/节点数、
 *       RE2/J 正则程序规模与推导宏迭代次数等内置硬上限；</li>
 *   <li>保存校验期（{@link #validate(String)}）：依次执行非空与码点长度校验、CEL 编译类型检查、
 *       布尔/动态结果类型约束检查、AST 深度/推导嵌套/RE2/J 正则字面量与程序规模静态审计，以及
 *       可执行规划预校验（不污染生产 LRU 缓存），非法表达式即时阻断；</li>
 *   <li>运行求值期（{@link #evaluate(String, WorkflowEvaluationContext)}）：命中无 {@code synchronized}
 *       有界 LRU 缓存（{@link ReentrantLock} 保护，兼容 JDK 21/25 虚拟线程零 Pinning），将上下文按严格
 *       纯数据白名单归一化后经由 {@code Program.trace} 逐节点计步与推导迭代计数；超限时通过私有受控
 *       {@link CelBudgetExceededError} 穿透 CEL 三值逻辑（防 {@code || true}/{@code && false} 静默吸收）
 *       并在 {@code evaluate} 出口统一翻译为 {@link JobValidationException}。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-31
 */
public final class CelWorkflowConditionEvaluator implements WorkflowConditionEvaluator {

    private static final int MAX_CONTEXT_NORMALIZE_DEPTH = 64;
    private static final long MAX_LONG_DECIMAL_DIGITS = 19L;
    private static final String VAR_WORKFLOW = "workflow";
    private static final String VAR_NODES = "nodes";
    private static final String FUNC_MATCHES = "matches";

    private final CelExpressionConfig config;
    private final Cel cel;
    private final CelValidator astValidator;
    private final ReentrantLock cacheLock = new ReentrantLock();
    private final LinkedHashMap<String, CompiledProgram> programCache;

    public CelWorkflowConditionEvaluator() {
        this(CelExpressionConfig.defaults());
    }

    public CelWorkflowConditionEvaluator(CelExpressionConfig config) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.cel = buildSandboxedCel(config);
        this.astValidator = CelValidatorFactory.standardCelValidatorBuilder(this.cel)
                .addAstValidators(
                        AstDepthLimitValidator.newInstance(config.maxAstDepth()),
                        ComprehensionNestingLimitValidator.newInstance(config.maxComprehensionNesting()),
                        RegexLiteralValidator.INSTANCE
                )
                .build();
        int cacheCapacity = config.maxCompileCacheSize();
        this.programCache = new LinkedHashMap<>(Math.min(cacheCapacity, 64), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CompiledProgram> eldest) {
                return size() > cacheCapacity;
            }
        };
    }

    // ===== 1. SPI 契约入口 =====

    @Override
    public ConditionExpressionType supportedType() {
        return ConditionExpressionType.CEL;
    }

    @Override
    public void validate(String expression) {
        String normalized = requireValidExpressionText(expression);
        // 完整执行编译、静态审计与运行规划校验，但不写入求值期 LRU 缓存，防止批量校验请求驱逐线上热表达式
        compileProgram(normalized);
    }

    @Override
    public boolean evaluate(String expression, WorkflowEvaluationContext context) {
        Objects.requireNonNull(context, "context 不能为空");
        String normalized = requireValidExpressionText(expression);
        CompiledProgram compiled = getOrCompileProgram(normalized);

        Map<String, Object> variables = normalizeRootContext(context.toRootMap());
        int maxSteps = config.maxEvaluationSteps();
        int maxIterations = config.maxComprehensionIterations();
        Set<Long> loopConditionIds = compiled.comprehensionLoopConditionIds();
        int[] evaluatedSteps = new int[]{0};
        int[] comprehensionIterations = new int[]{0};

        Object result;
        try {
            result = compiled.program().trace(variables, (expr, value) -> {
                if (++evaluatedSteps[0] > maxSteps) {
                    throw CelBudgetExceededError.steps(maxSteps);
                }
                if (!loopConditionIds.isEmpty() && loopConditionIds.contains(expr.id())) {
                    if (++comprehensionIterations[0] > maxIterations) {
                        throw CelBudgetExceededError.iterations(maxIterations);
                    }
                }
            });
        } catch (CelBudgetExceededError budgetError) {
            // 私有控制 Error 仅用于穿透 CEL 三值逻辑（|| true / && false）实现硬中止，严格在此转为受检校验异常
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    budgetError.getMessage()
            );
        } catch (CelEvaluationException | CelRuntimeException ex) {
            throw translateRuntimeFailure(ex, maxSteps);
        } catch (RuntimeException ex) {
            throw translateRuntimeFailure(ex, maxSteps);
        }

        // 兜底核验预算，确保无论任何执行路径都不可能超限放行
        if (evaluatedSteps[0] > maxSteps) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 条件表达式求值步数/成本超出沙箱上限（maxEvaluationSteps=" + maxSteps + "）"
            );
        }
        if (comprehensionIterations[0] > maxIterations) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 条件表达式推导迭代次数超出沙箱上限（maxComprehensionIterations=" + maxIterations + "）"
            );
        }

        if (result instanceof Boolean boolResult) {
            return boolResult;
        }
        String actualType = (result == null || result == NullValue.NULL_VALUE)
                ? "null"
                : result.getClass().getSimpleName();
        throw new JobValidationException(
                JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                "CEL 条件表达式求值结果必须为布尔类型（bool），实际返回: " + actualType
        );
    }

    /**
     * 获取当前求值器绑定的只读沙箱配置。
     */
    public CelExpressionConfig config() {
        return config;
    }

    /**
     * 获取当前已缓存的编译程序条数（用于测试断言缓存命中与有界 LRU 淘汰行为）。
     */
    public int cachedProgramCount() {
        cacheLock.lock();
        try {
            return programCache.size();
        } finally {
            cacheLock.unlock();
        }
    }

    // ===== 2. 沙箱构造、编译校验与有界缓存 =====

    private static Cel buildSandboxedCel(CelExpressionConfig config) {
        // 底层 CelOptions 放宽 +1 作为二级冗余兜底，确保第 maxComprehensionIterations + 1 次迭代时
        // 由上层 trace(loopCondition) 抢先抛出穿透 CEL 三值逻辑（|| true / && false）的硬中止信号
        int engineBackstopIterations = config.maxComprehensionIterations() == Integer.MAX_VALUE
                ? Integer.MAX_VALUE
                : config.maxComprehensionIterations() + 1;
        CelOptions options = CelOptions.current()
                .maxExpressionCodePointSize(config.maxExpressionLength())
                .maxParseRecursionDepth(config.maxParseRecursionDepth())
                .maxParseExpressionNodeCount(config.maxAstNodeCount())
                .comprehensionMaxIterations(engineBackstopIterations)
                .maxRegexProgramSize(config.maxRegexProgramSize())
                .enableShortCircuiting(true)
                .errorOnDuplicateMapKeys(true)
                .errorOnIntWrap(true)
                .enableOptionalSyntax(false)
                .build();

        MapType readOnlyContextMap = MapType.create(SimpleType.STRING, SimpleType.DYN);
        // 仅保留标准纯确定性 CEL 内置函数与宏，绝不注册任何外部 I/O、系统属性、网络或反射扩展函数
        return CelFactory.plannerCelBuilder()
                .setOptions(options)
                .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
                .addVar(VAR_WORKFLOW, readOnlyContextMap)
                .addVar(VAR_NODES, readOnlyContextMap)
                .build();
    }

    private CompiledProgram getOrCompileProgram(String normalizedExpression) {
        cacheLock.lock();
        try {
            CompiledProgram cached = programCache.get(normalizedExpression);
            if (cached != null) {
                return cached;
            }
        } finally {
            cacheLock.unlock();
        }

        // 编译、静态审计与规划均在锁外执行，避免高并发场景阻塞其他表达式命中缓存
        CompiledProgram compiled = compileProgram(normalizedExpression);

        cacheLock.lock();
        try {
            CompiledProgram existing = programCache.get(normalizedExpression);
            if (existing != null) {
                return existing;
            }
            programCache.put(normalizedExpression, compiled);
            return compiled;
        } finally {
            cacheLock.unlock();
        }
    }

    private CompiledProgram compileProgram(String normalizedExpression) {
        CelAbstractSyntaxTree ast = compileAndAudit(normalizedExpression);
        Set<Long> loopConditionIds = collectComprehensionLoopConditionIds(ast);
        try {
            CelRuntime.Program program = cel.createProgram(ast);
            return new CompiledProgram(program, loopConditionIds);
        } catch (CelEvaluationException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 表达式编译生成可执行程序失败: " + ex.getMessage(),
                    ex
            );
        }
    }

    private CelAbstractSyntaxTree compileAndAudit(String normalizedExpression) {
        // 1. 语法解析 + 类型检查（拦截非法语法、未声明变量、未注册外部函数与反射方法调用）
        CelValidationResult compileResult = cel.compile(normalizedExpression);
        if (compileResult.hasError()) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 条件表达式语法或类型校验失败: " + compileResult.getErrorString()
            );
        }

        CelAbstractSyntaxTree ast;
        try {
            ast = compileResult.getAst();
        } catch (CelValidationException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 条件表达式编译失败: " + ex.getMessage(),
                    ex
            );
        }

        // 2. 静态返回类型约束：允许确定布尔型（bool）或动态上下文提取（dyn，运行期再强制校验为 bool），
        //    保存期立即拦截明显非布尔表达式（如纯整数、字符串、列表或映射字面量）
        CelType resultType = ast.getResultType();
        if (!SimpleType.BOOL.equals(resultType) && !SimpleType.DYN.equals(resultType)) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 条件表达式必须返回布尔类型（bool），当前静态推断类型: " + resultType.name()
            );
        }

        // 3. AST 安全纵深审计：限制树深、推导宏嵌套层数与基础正则字面量语法
        CelValidationResult auditResult = astValidator.validate(ast);
        if (auditResult.hasError()) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 条件表达式超出沙箱安全限制: " + auditResult.getErrorString()
            );
        }

        // 4. RE2/J 正则兼容性与程序规模保存期校验（对齐运行期 MatchesFunction 实际使用的 RE2/J 引擎，
        //    保存期即拦截前瞻/反向引用等非 RE2 语法以及超出 maxRegexProgramSize 的高复杂度正则）
        auditRe2RegexLiterals(ast);

        return ast;
    }

    private void auditRe2RegexLiterals(CelAbstractSyntaxTree ast) {
        int maxProgramSize = config.maxRegexProgramSize();
        CelNavigableAst.fromAst(ast).getRoot().allNodes().forEach(navNode -> {
            CelExpr expr = navNode.expr();
            if (expr.getKind() != CelExpr.ExprKind.Kind.CALL) {
                return;
            }
            CelExpr.CelCall call = expr.call();
            if (!FUNC_MATCHES.equals(call.function())) {
                return;
            }
            CelExpr patternArg = null;
            if (call.target().isPresent() && call.args().size() == 1) {
                patternArg = call.args().get(0);
            } else if (call.target().isEmpty() && call.args().size() == 2) {
                patternArg = call.args().get(1);
            }
            if (patternArg == null
                    || patternArg.getKind() != CelExpr.ExprKind.Kind.CONSTANT
                    || patternArg.constant().getKind() != CelConstant.Kind.STRING_VALUE) {
                return;
            }
            String regex = patternArg.constant().stringValue();
            Pattern compiled;
            try {
                compiled = Pattern.compile(regex);
            } catch (PatternSyntaxException ex) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                        "CEL 正则表达式不符合 RE2/J 线性安全语法（不支持回溯/前瞻等特性）: " + ex.getMessage(),
                        ex
                );
            }
            if (compiled.programSize() > maxProgramSize) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                        "CEL 正则表达式编译程序规模超出沙箱上限: actual=" + compiled.programSize()
                                + ", maxRegexProgramSize=" + maxProgramSize
                );
            }
        });
    }

    private static Set<Long> collectComprehensionLoopConditionIds(CelAbstractSyntaxTree ast) {
        Set<Long> ids = new HashSet<>();
        CelNavigableAst.fromAst(ast).getRoot().allNodes()
                .map(CelNavigableExpr::expr)
                .filter(e -> e.getKind() == CelExpr.ExprKind.Kind.COMPREHENSION)
                .forEach(e -> ids.add(e.comprehension().loopCondition().id()));
        return ids.isEmpty() ? Set.of() : Set.copyOf(ids);
    }

    private String requireValidExpressionText(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 条件表达式不能为空"
            );
        }
        String normalized = expression.strip();
        int codePoints = normalized.codePointCount(0, normalized.length());
        if (codePoints > config.maxExpressionLength()) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 条件表达式长度超出上限: actual=" + codePoints
                            + ", maxExpressionLength=" + config.maxExpressionLength()
            );
        }
        return normalized;
    }

    // ===== 3. 只读纯数据上下文归一化与运行期异常翻译 =====

    private static Map<String, Object> normalizeRootContext(Map<String, Object> rawRoot) {
        Map<String, Object> normalized = new LinkedHashMap<>(2);
        normalized.put(VAR_WORKFLOW, normalizeValue(rawRoot.get(VAR_WORKFLOW), 0));
        normalized.put(VAR_NODES, normalizeValue(rawRoot.get(VAR_NODES), 0));
        return Collections.unmodifiableMap(normalized);
    }

    private static Object normalizeValue(Object value, int depth) {
        if (depth > MAX_CONTEXT_NORMALIZE_DEPTH) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 求值上下文嵌套深度超出上限: " + MAX_CONTEXT_NORMALIZE_DEPTH
            );
        }
        if (value == null || value == NullValue.NULL_VALUE) {
            return NullValue.NULL_VALUE;
        }
        if (value instanceof Boolean || value instanceof String || value instanceof Long || value instanceof Double) {
            return value;
        }
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return ((Number) value).longValue();
        }
        if (value instanceof Float f) {
            return f.doubleValue();
        }
        if (value instanceof BigInteger bi) {
            return normalizeBigInteger(bi);
        }
        if (value instanceof BigDecimal bd) {
            return normalizeBigDecimal(bd);
        }
        if (value instanceof CharSequence seq) {
            return seq.toString();
        }
        if (value instanceof Enum<?> enumValue) {
            return enumValue.name();
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>(map.size() * 2);
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object normalizedKey = normalizeMapKey(entry.getKey());
                copy.put(normalizedKey, normalizeValue(entry.getValue(), depth + 1));
            }
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> list = new ArrayList<>();
            for (Object item : iterable) {
                list.add(normalizeValue(item, depth + 1));
            }
            return Collections.unmodifiableList(list);
        }
        if (value.getClass().isArray()) {
            int len = Array.getLength(value);
            List<Object> list = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                list.add(normalizeValue(Array.get(value, i), depth + 1));
            }
            return Collections.unmodifiableList(list);
        }
        // 拒绝向沙箱暴露任意未受控 Java POJO，杜绝潜在反射或非确定性行为
        throw new JobValidationException(
                JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                "CEL 求值上下文仅允许纯标量、集合与映射数据，拒绝不受支持的对象类型: " + value.getClass().getName()
        );
    }

    private static Object normalizeMapKey(Object rawKey) {
        if (rawKey == null) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 求值上下文映射不允许包含 null 键"
            );
        }
        if (rawKey instanceof String || rawKey instanceof Long || rawKey instanceof Boolean) {
            return rawKey;
        }
        if (rawKey instanceof Integer || rawKey instanceof Short || rawKey instanceof Byte) {
            return ((Number) rawKey).longValue();
        }
        if (rawKey instanceof BigInteger bi) {
            try {
                return bi.longValueExact();
            } catch (ArithmeticException ex) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                        "CEL 求值上下文映射整数键超出 64 位范围",
                        ex
                );
            }
        }
        if (rawKey instanceof CharSequence seq) {
            return seq.toString();
        }
        if (rawKey instanceof Enum<?> enumValue) {
            return enumValue.name();
        }
        // 严禁对未受控 POJO 键调用 toString()，防止绕过纯数据白名单引入副作用或信息泄露
        throw new JobValidationException(
                JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                "CEL 求值上下文映射仅允许纯标量键，拒绝不受支持的键类型: " + rawKey.getClass().getName()
        );
    }

    private static Object normalizeBigInteger(BigInteger bi) {
        if (bi.bitLength() <= 63) {
            return bi.longValue();
        }
        return bi.doubleValue();
    }

    private static Object normalizeBigDecimal(BigDecimal bd) {
        // 先检查小数位是否可能落入 64 位有符号整数（最多 19 位十进制数字），
        // 彻底避免类似 1e10000000 在 longValueExact() 内部展开巨型 BigInteger 引发 CPU/OOM DoS
        if (bd.signum() == 0) {
            return 0L;
        }
        BigDecimal stripped = bd.stripTrailingZeros();
        long integerDigits = (long) stripped.precision() - (long) stripped.scale();
        if (stripped.scale() <= 0 && integerDigits <= MAX_LONG_DECIMAL_DIGITS) {
            try {
                return stripped.longValueExact();
            } catch (ArithmeticException ignored) {
                // 超出 64 位整数边界时回退双精度浮点
            }
        }
        return bd.doubleValue();
    }

    private JobValidationException translateRuntimeFailure(Throwable ex, int maxSteps) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof CelBudgetExceededError budgetError) {
                return new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                        budgetError.getMessage(),
                        ex
                );
            }
            if (cursor instanceof CelIterationLimitExceededException) {
                return new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                        "CEL 条件表达式推导迭代次数超出沙箱上限（maxComprehensionIterations="
                                + config.maxComprehensionIterations() + "）",
                        ex
                );
            }
            cursor = cursor.getCause();
        }
        String rawMsg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        if (rawMsg.contains("Iteration budget exceeded")) {
            return new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CEL 条件表达式推导迭代次数超出沙箱上限（maxComprehensionIterations="
                            + config.maxComprehensionIterations() + "）",
                    ex
            );
        }
        return new JobValidationException(
                JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                "CEL 条件表达式求值失败（步数上限=" + maxSteps + "）: " + rawMsg,
                ex
        );
    }

    private record CompiledProgram(CelRuntime.Program program, Set<Long> comprehensionLoopConditionIds) {
    }

    /**
     * 仅限于 {@link #evaluate} 内部使用的无栈跟踪熔断信号：继承 {@link Error} 以直接穿透
     * {@code cel-java} 逻辑算子（{@code ||}/{@code &&}）的三值错误吸收逻辑，保证超限瞬间零滞后硬中止。
     */
    private static final class CelBudgetExceededError extends Error {

        private CelBudgetExceededError(String message) {
            super(message, null, false, false);
        }

        private static CelBudgetExceededError steps(int maxSteps) {
            return new CelBudgetExceededError(
                    "CEL 条件表达式求值步数/成本超出沙箱上限（maxEvaluationSteps=" + maxSteps + "）");
        }

        private static CelBudgetExceededError iterations(int maxIterations) {
            return new CelBudgetExceededError(
                    "CEL 条件表达式推导迭代次数超出沙箱上限（maxComprehensionIterations=" + maxIterations + "）");
        }

        @Override
        public Throwable fillInStackTrace() {
            return this;
        }
    }
}
