/**
 * RULE_TREE 结构化 JSON 条件树解析、校验、序列化与可视化构造辅助模块。
 *
 * <p>严格对齐内核 RuleTreeConditionEvaluator 语法契约：
 * - 逻辑组合节点：{"all": [...]} / {"any": [...]} / {"not": {...}}；
 * - 叶子断言节点：{"path": "$.nodes.step1.output.code", "op": "==", "value": 200}；
 * - 11 项确定性算子与最大嵌套深度 16、最大节点数 256、正则长度 512 护栏。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */

export const RULE_TREE_OPERATORS = [
  '==',
  '!=',
  '>',
  '>=',
  '<',
  '<=',
  'in',
  'contains',
  'regex',
  'exists',
  'isNull',
] as const;

export type RuleTreeOperator = (typeof RULE_TREE_OPERATORS)[number];

export const RULE_TREE_OPERATOR_LABELS: Record<RuleTreeOperator, string> = {
  '==': '等于 (==)',
  '!=': '不等于 (!=)',
  '>': '大于 (>)',
  '>=': '大于等于 (>=)',
  '<': '小于 (<)',
  '<=': '小于等于 (<=)',
  in: '属于集合 (in)',
  contains: '包含 (contains)',
  regex: '正则匹配 (regex)',
  exists: '字段存在 (exists)',
  isNull: '为空判断 (isNull)',
};

export interface RuleTreeLeafNode {
  path: string;
  op: RuleTreeOperator;
  value?: unknown;
}

export interface RuleTreeAllNode {
  all: RuleTreeNode[];
}

export interface RuleTreeAnyNode {
  any: RuleTreeNode[];
}

export interface RuleTreeNotNode {
  not: RuleTreeNode;
}

export type RuleTreeNode =
  | RuleTreeLeafNode
  | RuleTreeAllNode
  | RuleTreeAnyNode
  | RuleTreeNotNode;

export type ParseRuleTreeResult =
  | { ok: true; node: RuleTreeNode }
  | { ok: false; error: string };

const MAX_DEPTH = 16;
const MAX_RULE_NODES = 256;
const MAX_REGEX_LENGTH = 512;
const OPERATOR_SET = new Set<string>(RULE_TREE_OPERATORS);
const COMBINATORS = ['all', 'any', 'not'] as const;

// ===== 类型守卫与树结构校验 =====

export function isRuleTreeLeaf(node: RuleTreeNode): node is RuleTreeLeafNode {
  return 'path' in node && 'op' in node;
}

export function isRuleTreeAll(node: RuleTreeNode): node is RuleTreeAllNode {
  return 'all' in node;
}

export function isRuleTreeAny(node: RuleTreeNode): node is RuleTreeAnyNode {
  return 'any' in node;
}

export function isRuleTreeNot(node: RuleTreeNode): node is RuleTreeNotNode {
  return 'not' in node;
}

export function createDefaultRuleLeaf(): RuleTreeLeafNode {
  return { path: '$.workflow.input.approved', op: '==', value: true };
}

export function createDefaultRuleTree(): RuleTreeAllNode {
  return { all: [createDefaultRuleLeaf()] };
}

function isPlainObject(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

function validateAndNormalizeNode(
  raw: unknown,
  depth: number,
  counter: { count: number },
): RuleTreeNode {
  if (depth > MAX_DEPTH) {
    throw new Error(`RULE_TREE 嵌套深度超出上限 ${MAX_DEPTH}`);
  }
  if (++counter.count > MAX_RULE_NODES) {
    throw new Error(`RULE_TREE 总节点数超出上限 ${MAX_RULE_NODES}`);
  }
  if (!isPlainObject(raw)) {
    throw new Error('RULE_TREE 条件节点必须为 JSON 对象');
  }

  const keys = Object.keys(raw);
  const activeCombinators = COMBINATORS.filter((k) => k in raw);
  const hasLeafKeys = 'path' in raw || 'op' in raw || 'value' in raw;

  if (activeCombinators.length > 1) {
    throw new Error('RULE_TREE 同一节点只能包含 all/any/not 中的一种逻辑组合键');
  }
  if (activeCombinators.length === 1) {
    const comb = activeCombinators[0];
    if (hasLeafKeys || keys.length !== 1) {
      throw new Error(`RULE_TREE 逻辑组合节点 [${comb}] 不允许混杂其他字段`);
    }
    const child = raw[comb];
    if (comb === 'not') {
      return { not: validateAndNormalizeNode(child, depth + 1, counter) };
    }
    if (!Array.isArray(child) || child.length === 0) {
      throw new Error(`RULE_TREE ${comb} 组合键的值必须为非空条件数组`);
    }
    const normalizedChildren = child.map((item) => validateAndNormalizeNode(item, depth + 1, counter));
    return comb === 'all' ? { all: normalizedChildren } : { any: normalizedChildren };
  }

  // 叶子节点校验
  const rawPath = raw.path;
  if (typeof rawPath !== 'string' || rawPath.trim().length === 0) {
    throw new Error('RULE_TREE 叶子条件缺少非空 path 字段');
  }
  const rawOp = raw.op;
  if (typeof rawOp !== 'string' || !OPERATOR_SET.has(rawOp.trim())) {
    throw new Error(`RULE_TREE 不支持的条件算子：${String(rawOp ?? '')}`);
  }
  const op = rawOp.trim() as RuleTreeOperator;
  const value = raw.value;

  switch (op) {
    case 'in':
      if (!Array.isArray(value)) {
        throw new Error('RULE_TREE in 算子的 value 必须为 JSON 数组');
      }
      break;
    case 'regex':
      if (typeof value !== 'string' || value.length === 0) {
        throw new Error('RULE_TREE regex 算子的 value 必须为非空字符串');
      }
      if (value.length > MAX_REGEX_LENGTH) {
        throw new Error(`RULE_TREE regex 表达式长度超过上限 ${MAX_REGEX_LENGTH}`);
      }
      try {
        new RegExp(value);
      } catch (err) {
        throw new Error(`RULE_TREE regex 正则语法非法：${err instanceof Error ? err.message : String(err)}`);
      }
      break;
    case 'exists':
    case 'isNull':
      if (value !== undefined && value !== null && typeof value !== 'boolean') {
        throw new Error(`RULE_TREE ${op} 算子的可选 value 必须为布尔值`);
      }
      break;
    case '>':
    case '>=':
    case '<':
    case '<=':
      if (typeof value !== 'number' && typeof value !== 'string') {
        throw new Error(`RULE_TREE 比较算子 [${op}] 的 value 必须为数字或字符串`);
      }
      break;
    case 'contains':
      if (value === undefined || value === null) {
        throw new Error('RULE_TREE contains 算子的 value 不能为空');
      }
      break;
    case '==':
    case '!=':
      break;
  }

  const leaf: RuleTreeLeafNode = {
    path: rawPath.trim(),
    op,
  };
  if (value !== undefined) {
    leaf.value = value;
  }
  return leaf;
}

/**
 * 反序列化并强校验 RULE_TREE JSON 文本，确保与后端 RuleTreeConditionEvaluator 完全一致。
 */
export function parseRuleTreeJson(raw: string): ParseRuleTreeResult {
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: false, error: 'RULE_TREE 表达式不能为空' };
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch (err) {
    return { ok: false, error: `RULE_TREE JSON 语法错误：${err instanceof Error ? err.message : String(err)}` };
  }
  try {
    const node = validateAndNormalizeNode(parsed, 1, { count: 0 });
    return { ok: true, node };
  } catch (err) {
    return { ok: false, error: err instanceof Error ? err.message : String(err) };
  }
}

/**
 * 将结构化 RULE_TREE 节点树序列化为标准 JSON 字符串。
 */
export function serializeRuleTree(node: RuleTreeNode, pretty = false): string {
  return JSON.stringify(node, null, pretty ? 2 : undefined);
}

/**
 * 将用户输入的单行文本按算子语义安全转换为强类型 JSON 值（支持数字、布尔、null 与数组）。
 */
export function parseRuleLeafValueInput(op: RuleTreeOperator, rawText: string): unknown {
  const trimmed = rawText.trim();
  if (op === 'exists' || op === 'isNull') {
    if (trimmed === '' || trimmed.toLowerCase() === 'true') return true;
    if (trimmed.toLowerCase() === 'false') return false;
    return true;
  }
  if (op === 'regex') {
    return rawText;
  }
  if (op === 'in') {
    if (!trimmed) return [];
    if (trimmed.startsWith('[')) {
      try {
        const parsed = JSON.parse(trimmed);
        if (Array.isArray(parsed)) return parsed;
      } catch {
        // 回退按逗号拆分
      }
    }
    return trimmed
      .split(',')
      .map((part) => parseScalarToken(part.trim()))
      .filter((item) => item !== '');
  }
  if (op === 'contains') {
    return parseScalarToken(trimmed);
  }
  return parseScalarToken(trimmed);
}

// ===== 标量值解析与可视化展示格式化 =====

function parseScalarToken(trimmed: string): unknown {
  if (trimmed === 'true') return true;
  if (trimmed === 'false') return false;
  if (trimmed === 'null') return null;
  if (/^-?\d+(?:\.\d+)?$/.test(trimmed)) {
    const isInteger = !trimmed.includes('.');
    const num = Number(trimmed);
    if (Number.isFinite(num)) {
      // 超出 IEEE-754 安全整数范围的雪花 ID / 长整型保持字符串，避免精度丢失
      if (!isInteger || Number.isSafeInteger(num)) {
        return num;
      }
      return trimmed;
    }
  }
  if ((trimmed.startsWith('"') && trimmed.endsWith('"')) || (trimmed.startsWith('{') && trimmed.endsWith('}'))) {
    try {
      return JSON.parse(trimmed);
    } catch {
      return trimmed;
    }
  }
  return trimmed;
}

/**
 * 将 RULE_TREE 叶子节点的强类型值格式化为编辑框展示文本。
 */
export function formatRuleLeafValueForInput(op: RuleTreeOperator, value: unknown): string {
  if (op === 'exists' || op === 'isNull') {
    return value === false ? 'false' : 'true';
  }
  if (op === 'in') {
    if (Array.isArray(value)) {
      return JSON.stringify(value);
    }
    return '[]';
  }
  if (value === undefined) return '';
  if (value === null) return 'null';
  if (typeof value === 'string') return value;
  return JSON.stringify(value);
}
