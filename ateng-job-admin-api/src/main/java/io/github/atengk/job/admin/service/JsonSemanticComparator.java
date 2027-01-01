package io.github.atengk.job.admin.service;

import io.github.atengk.job.core.spi.JobJsonCodec;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 轻量 JSON 语义等价比对器（忽略空白、对象键顺序及数值整型/浮点表示差异）。
 *
 * <p>供控制面安全护栏核验低权限主体回传的 {@code HttpJob} 入参是否与服务端基准快照语义一致；
 * 任一侧解析失败时按 fail-closed 返回 {@code false}。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
final class JsonSemanticComparator {

    private JsonSemanticComparator() {
    }

    /**
     * 判断候选入参（JSON 字符串或结构化对象）是否与基准 JSON 字符串语义等价。
     *
     * @param jsonCodec       SPI 编解码器
     * @param candidateParams 候选入参（可为 JSON 字符串、Map/List 或标量对象）
     * @param baselineJson    服务端基准 JSON 快照（允许为空白）
     * @return 语义完全一致返回 {@code true}；存在差异或任一侧无法解析返回 {@code false}
     */
    static boolean isEquivalent(JobJsonCodec jsonCodec, Object candidateParams, String baselineJson) {
        String trimmedBaseline = trimToNull(baselineJson);
        String candidateJson;
        if (candidateParams instanceof String rawStr) {
            candidateJson = trimToNull(rawStr);
            if (candidateJson == null) {
                return trimmedBaseline == null;
            }
        } else {
            if (trimmedBaseline == null) {
                return false;
            }
            try {
                candidateJson = jsonCodec.toJson(candidateParams);
            } catch (RuntimeException ex) {
                return false;
            }
        }
        if (trimmedBaseline == null) {
            return false;
        }
        try {
            Object candTree = jsonCodec.fromJson(candidateJson, Object.class);
            Object baseTree = jsonCodec.fromJson(trimmedBaseline, Object.class);
            return treeEquals(candTree, baseTree);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    static boolean treeEquals(Object left, Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (left instanceof Map<?, ?> leftMap && right instanceof Map<?, ?> rightMap) {
            if (leftMap.size() != rightMap.size()) {
                return false;
            }
            for (Map.Entry<?, ?> entry : leftMap.entrySet()) {
                if (!rightMap.containsKey(entry.getKey())) {
                    return false;
                }
                if (!treeEquals(entry.getValue(), rightMap.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (left instanceof List<?> leftList && right instanceof List<?> rightList) {
            if (leftList.size() != rightList.size()) {
                return false;
            }
            for (int i = 0; i < leftList.size(); i++) {
                if (!treeEquals(leftList.get(i), rightList.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (left instanceof Number leftNum && right instanceof Number rightNum) {
            BigDecimal leftDec = toBigDecimalOrNull(leftNum);
            BigDecimal rightDec = toBigDecimalOrNull(rightNum);
            return leftDec != null && rightDec != null && leftDec.compareTo(rightDec) == 0;
        }
        return left.equals(right);
    }

    private static BigDecimal toBigDecimalOrNull(Number number) {
        if (number instanceof BigDecimal bd) {
            return bd;
        }
        if (number instanceof Integer || number instanceof Long || number instanceof Short || number instanceof Byte) {
            return BigDecimal.valueOf(number.longValue());
        }
        double d = number.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return null;
        }
        return BigDecimal.valueOf(d);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
