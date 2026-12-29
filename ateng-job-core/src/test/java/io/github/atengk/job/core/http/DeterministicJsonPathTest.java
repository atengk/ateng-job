package io.github.atengk.job.core.http;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 零依赖确定性 JSONPath 求值与 10 类操作符断言测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class DeterministicJsonPathTest {

    private static final String SAMPLE_JSON = """
            {
              "code": 200,
              "status": "OK",
              "message": "order sync completed",
              "score": 98.5,
              "nullableField": null,
              "tags": ["prod", "billing", "v2"],
              "meta": {
                "env": "production",
                "a.b": "dotted-value"
              },
              "items": [
                {"id": "ord-101", "state": "DONE", "amount": 120},
                {"id": "ord-102", "state": "DONE", "amount": 250}
              ]
            }
            """;

    @Test
    void supportsAllRequiredPathFormsAndAllTenOperators() {
        List<JsonPathAssertion> passingRules = List.of(
                // ==（覆盖整数/浮点/字符串/跨数值类型等价）
                JsonPathAssertion.of("$.code", "==", 200),
                JsonPathAssertion.of("$.code", "==", 200.0),
                JsonPathAssertion.of("$.status", "==", "OK"),
                JsonPathAssertion.of("$.meta.env", "==", "production"),
                JsonPathAssertion.of("$.meta['a.b']", "==", "dotted-value"),
                JsonPathAssertion.of("$.items[0].id", "==", "ord-101"),
                JsonPathAssertion.of("$.items[*].state", "==", "DONE"),
                JsonPathAssertion.of("$.items[*].id", "==", List.of("ord-101", "ord-102")),
                // !=
                JsonPathAssertion.of("$.status", "!=", "FAILED"),
                JsonPathAssertion.of("$.items[*].state", "!=", "ERROR"),
                // > / >= / < / <= + .length()（数组、对象、字符串）
                JsonPathAssertion.of("$.score", ">", 90),
                JsonPathAssertion.of("$.score", ">=", 98.5),
                JsonPathAssertion.of("$.score", "<", 100),
                JsonPathAssertion.of("$.score", "<=", 98.5),
                JsonPathAssertion.of("$.items.length()", "==", 2),
                JsonPathAssertion.of("$.items[*].amount", ">=", 100),
                JsonPathAssertion.of("$.meta.length()", "==", 2),
                JsonPathAssertion.of("$.status.length()", "==", 2),
                JsonPathAssertion.of("$.tags.length()", ">", 2),
                // contains（字符串子串、数组元素、对象键名、通配符集合成员与每元素子串）
                JsonPathAssertion.of("$.message", "contains", "sync"),
                JsonPathAssertion.of("$.tags", "contains", "billing"),
                JsonPathAssertion.of("$.tags[*]", "contains", "prod"),
                JsonPathAssertion.of("$.items[*].id", "contains", "ord-"),
                JsonPathAssertion.of("$.meta", "contains", "env"),
                // regex
                JsonPathAssertion.of("$.items[0].id", "regex", "^ord-\\d{3}$"),
                JsonPathAssertion.of("$.items[*].id", "regex", "^ord-10[12]$"),
                // exists（区分 null 字段存在 vs 路径缺失）
                JsonPathAssertion.exists("$"),
                JsonPathAssertion.exists("$.nullableField"),
                JsonPathAssertion.of("$.nonExistent", "exists", false),
                // notNull
                JsonPathAssertion.notNull("$.code"),
                JsonPathAssertion.notNull("$.items[*].id")
        );

        List<DeterministicJsonPath.AssertionOutcome> outcomes =
                DeterministicJsonPath.assertAll(SAMPLE_JSON, passingRules);

        assertThat(outcomes).hasSize(passingRules.size());
        for (DeterministicJsonPath.AssertionOutcome outcome : outcomes) {
            assertThat(outcome.passed()).as("断言应通过: %s", outcome.message()).isTrue();
        }
    }

    @Test
    void reportsClearPathExpectedAndActualOnFailures() {
        Object root = DeterministicJsonPath.parseJson(SAMPLE_JSON);

        // 1. 字段值不相等
        DeterministicJsonPath.AssertionOutcome eqFail =
                DeterministicJsonPath.assertRule(root, JsonPathAssertion.of("$.code", "==", 0));
        assertThat(eqFail.passed()).isFalse();
        assertThat(eqFail.path()).isEqualTo("$.code");
        assertThat(eqFail.operator()).isEqualTo("==");
        assertThat(eqFail.expectedDisplay()).isEqualTo("0");
        assertThat(eqFail.actualDisplay()).isEqualTo("200");
        assertThat(eqFail.message()).contains("$.code").contains("0").contains("200");

        // 2. 路径不存在时输出 <MISSING>
        DeterministicJsonPath.AssertionOutcome missingFail =
                DeterministicJsonPath.assertRule(root, JsonPathAssertion.of("$.data.missing", "==", "OK"));
        assertThat(missingFail.passed()).isFalse();
        assertThat(missingFail.actualDisplay()).isEqualTo("<MISSING>");
        assertThat(missingFail.message()).contains("$.data.missing").contains("<MISSING>");

        // 3. null 字段满足 exists 但不满足 notNull
        DeterministicJsonPath.AssertionOutcome notNullFail =
                DeterministicJsonPath.assertRule(root, JsonPathAssertion.notNull("$.nullableField"));
        assertThat(notNullFail.passed()).isFalse();
        assertThat(notNullFail.actualDisplay()).isEqualTo("null");

        // 4. 通配符数组任一元素不满足即失败
        DeterministicJsonPath.AssertionOutcome wildcardFail =
                DeterministicJsonPath.assertRule(root, JsonPathAssertion.of("$.items[*].amount", ">", 200));
        assertThat(wildcardFail.passed()).isFalse();
        assertThat(wildcardFail.actualDisplay()).contains("120").contains("250");
    }

    @Test
    void rejectsNonDeterministicOrMalformedJsonPathSyntax() {
        for (String badPath : List.of(
                "",
                "a.b",
                "$..id",
                "$.items[-1]",
                "$.items[?(@.amount>10)]",
                "$.items[",
                "$.items[abc]",
                "$.",
                "$.foo()"
        )) {
            assertThatThrownBy(() -> DeterministicJsonPath.compile(badPath))
                    .as("非法或非确定性语法必须拒绝: %s", badPath)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        assertThatThrownBy(() -> JsonPathOperator.parse("~="))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
