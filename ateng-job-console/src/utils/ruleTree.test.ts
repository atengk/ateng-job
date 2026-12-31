/**
 * RULE_TREE 结构化条件树序列化、反序列化、算子值解析与安全护栏单元测试。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { describe, expect, it } from 'vitest';
import {
  formatRuleLeafValueForInput,
  parseRuleLeafValueInput,
  parseRuleTreeJson,
  serializeRuleTree,
  type RuleTreeNode,
} from './ruleTree';

describe('ruleTree 结构化 JSON 条件树编解码与护栏校验', () => {
  it('无损序列化与反序列化嵌套 all / any / not 与全部算子叶子节点', () => {
    const tree: RuleTreeNode = {
      all: [
        { path: '$.nodes.step1.output.code', op: '==', value: 200 },
        {
          any: [
            { path: '$.workflow.input.region', op: 'in', value: ['cn-east', 'cn-north'] },
            { not: { path: '$.nodes.step1.output.warning', op: 'exists', value: true } },
          ],
        },
        { path: '$.nodes.step1.output.amount', op: '>=', value: 100.5 },
        { path: '$.nodes.step1.output.tag', op: 'regex', value: '^VIP-[0-9]+$' },
      ],
    };

    const json = serializeRuleTree(tree);
    const parsed = parseRuleTreeJson(json);
    expect(parsed.ok).toBe(true);
    if (parsed.ok) {
      expect(parsed.node).toEqual(tree);
      expect(serializeRuleTree(parsed.node)).toBe(json);
    }
  });

  it('拦截非法组合键混用、空数组、未知算子、非法 in/regex 与超深嵌套', () => {
    expect(parseRuleTreeJson('').ok).toBe(false);
    expect(parseRuleTreeJson('[]').ok).toBe(false);
    expect(parseRuleTreeJson('{"all":[],"any":[]}').ok).toBe(false);
    expect(parseRuleTreeJson('{"all":[]}').ok).toBe(false);
    expect(parseRuleTreeJson('{"all":[{"path":"$.a","op":"==","value":1}],"extra":true}').ok).toBe(false);
    expect(parseRuleTreeJson('{"path":"$.a","op":"like","value":"x"}').ok).toBe(false);
    expect(parseRuleTreeJson('{"path":"$.a","op":"in","value":"not-array"}').ok).toBe(false);
    expect(parseRuleTreeJson('{"path":"$.a","op":"regex","value":"[invalid"}').ok).toBe(false);
    expect(parseRuleTreeJson('{"path":"$.a","op":"exists","value":"yes"}').ok).toBe(false);

    // 构造深度 17 的嵌套 not，应命中 MAX_DEPTH=16 护栏
    let deep: Record<string, unknown> = { path: '$.x', op: '==', value: 1 };
    for (let i = 0; i < 16; i++) {
      deep = { not: deep };
    }
    const deepRes = parseRuleTreeJson(JSON.stringify(deep));
    expect(deepRes.ok).toBe(false);
    if (!deepRes.ok) {
      expect(deepRes.error).toContain('16');
    }
  });

  it('准确完成编辑框文本与强类型 JSON 值的双向转换', () => {
    expect(parseRuleLeafValueInput('==', '200')).toBe(200);
    expect(parseRuleLeafValueInput('==', 'true')).toBe(true);
    expect(parseRuleLeafValueInput('==', 'null')).toBeNull();
    expect(parseRuleLeafValueInput('==', 'APPROVED')).toBe('APPROVED');
    expect(parseRuleLeafValueInput('in', '["A", 1, true]')).toEqual(['A', 1, true]);
    expect(parseRuleLeafValueInput('in', 'cn-east, cn-west')).toEqual(['cn-east', 'cn-west']);
    expect(parseRuleLeafValueInput('exists', 'false')).toBe(false);
    expect(parseRuleLeafValueInput('regex', '^200$')).toBe('^200$');

    expect(formatRuleLeafValueForInput('in', ['a', 'b'])).toBe('["a","b"]');
    expect(formatRuleLeafValueForInput('exists', false)).toBe('false');
    expect(formatRuleLeafValueForInput('==', 42)).toBe('42');
  });
});
