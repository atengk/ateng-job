/**
 * RULE_TREE 结构化 JSON 条件树可视化构造器（支持可视化规则行 ↔ 原始 JSON 双向无损切换）。
 *
 * <p>主流程概览：1) 外部 JSON 变更时解析并同步为受控根逻辑（all/any/not）、叶子数组与草稿输入态；
 * 2) 可视化编辑即时序列化回写父组件且保留合法/中间态输入文本，不因删除行或切换分支产生脏值；
 * 3) 多层嵌套条件树自动切入「JSON 源码」模式并实时校验深度与算子合法性。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { useEffect, useId, useRef, useState } from 'react';
import { Code2, FormInput, Plus, Trash2 } from 'lucide-react';
import {
  RULE_TREE_OPERATORS,
  RULE_TREE_OPERATOR_LABELS,
  createDefaultRuleLeaf,
  formatRuleLeafValueForInput,
  isRuleTreeAll,
  isRuleTreeAny,
  isRuleTreeLeaf,
  isRuleTreeNot,
  parseRuleLeafValueInput,
  parseRuleTreeJson,
  serializeRuleTree,
  type RuleTreeLeafNode,
  type RuleTreeNode,
  type RuleTreeOperator,
} from '../../utils/ruleTree';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';

export interface RuleTreeBuilderProps {
  value: string;
  onChange: (nextJson: string) => void;
  upstreamNodeIds?: string[];
  disabled?: boolean;
}

type RootCombinator = 'all' | 'any' | 'not';

const INPUT_CLASS =
  'console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-panel)] px-2 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';

// ===== 结构化转换辅助函数 =====

function extractSimpleGroup(
  node: RuleTreeNode,
): { combinator: RootCombinator; leaves: RuleTreeLeafNode[] } | null {
  if (isRuleTreeLeaf(node)) {
    return { combinator: 'all', leaves: [node] };
  }
  if (isRuleTreeAll(node) && node.all.every(isRuleTreeLeaf)) {
    return { combinator: 'all', leaves: node.all };
  }
  if (isRuleTreeAny(node) && node.any.every(isRuleTreeLeaf)) {
    return { combinator: 'any', leaves: node.any };
  }
  if (isRuleTreeNot(node) && isRuleTreeLeaf(node.not)) {
    return { combinator: 'not', leaves: [node.not] };
  }
  return null;
}

function buildRuleTreeFromGroup(combinator: RootCombinator, leaves: RuleTreeLeafNode[]): RuleTreeNode {
  const safeLeaves = leaves.length > 0 ? leaves : [createDefaultRuleLeaf()];
  if (combinator === 'not') {
    return { not: safeLeaves[0] };
  }
  if (combinator === 'any') {
    return { any: safeLeaves };
  }
  return { all: safeLeaves };
}

// ===== 构造器主组件 =====

export function RuleTreeBuilder({
  value,
  onChange,
  upstreamNodeIds = [],
  disabled = false,
}: RuleTreeBuilderProps) {
  const idPrefix = useId();
  const parsedInitial = parseRuleTreeJson(value);
  const initialSimple = parsedInitial.ok ? extractSimpleGroup(parsedInitial.node) : null;
  const initialLeaves = initialSimple?.leaves ?? [createDefaultRuleLeaf()];

  const [mode, setMode] = useState<'visual' | 'json'>(initialSimple ? 'visual' : 'json');
  const [combinator, setCombinator] = useState<RootCombinator>(initialSimple?.combinator ?? 'all');
  const [leaves, setLeaves] = useState<RuleTreeLeafNode[]>(initialLeaves);
  const [draftValues, setDraftValues] = useState<string[]>(() =>
    initialLeaves.map((leaf) => formatRuleLeafValueForInput(leaf.op, leaf.value)),
  );
  const [rawJson, setRawJson] = useState<string>(value);
  const [jsonError, setJsonError] = useState<string | null>(
    parsedInitial.ok ? null : parsedInitial.error,
  );
  const lastEmittedRef = useRef<string>(value);

  // 当父组件切换分支或外部回滚变更 value 时同步内部受控草稿态（忽略本组件刚发出的同值回流）
  useEffect(() => {
    if (value === lastEmittedRef.current) {
      return;
    }
    lastEmittedRef.current = value;
    setRawJson(value);
    const parsed = parseRuleTreeJson(value);
    if (parsed.ok) {
      setJsonError(null);
      const simple = extractSimpleGroup(parsed.node);
      if (simple) {
        setCombinator(simple.combinator);
        setLeaves(simple.leaves);
        setDraftValues(simple.leaves.map((leaf) => formatRuleLeafValueForInput(leaf.op, leaf.value)));
      } else {
        setMode('json');
      }
    } else {
      setJsonError(parsed.error);
    }
  }, [value]);

  const commitVisual = (
    nextComb: RootCombinator,
    nextLeaves: RuleTreeLeafNode[],
    nextDrafts?: string[],
  ) => {
    setCombinator(nextComb);
    setLeaves(nextLeaves);
    setDraftValues(
      nextDrafts ?? nextLeaves.map((leaf) => formatRuleLeafValueForInput(leaf.op, leaf.value)),
    );
    const serialized = serializeRuleTree(buildRuleTreeFromGroup(nextComb, nextLeaves));
    lastEmittedRef.current = serialized;
    setRawJson(serialized);
    const check = parseRuleTreeJson(serialized);
    setJsonError(check.ok ? null : check.error);
    onChange(serialized);
  };

  const handleSwitchMode = (target: 'visual' | 'json') => {
    if (target === mode) return;
    if (target === 'json') {
      const parsed = parseRuleTreeJson(rawJson);
      setRawJson(parsed.ok ? serializeRuleTree(parsed.node, true) : rawJson);
      setMode('json');
      return;
    }
    const parsed = parseRuleTreeJson(rawJson);
    if (!parsed.ok) {
      setJsonError(parsed.error);
      return;
    }
    const simple = extractSimpleGroup(parsed.node);
    if (!simple) {
      setJsonError('当前嵌套多层组合条件树仅支持在原始 JSON 模式下编辑');
      return;
    }
    setJsonError(null);
    setCombinator(simple.combinator);
    setLeaves(simple.leaves);
    setDraftValues(simple.leaves.map((leaf) => formatRuleLeafValueForInput(leaf.op, leaf.value)));
    setMode('visual');
  };

  const datalistId = `${idPrefix}-path-hints`;

  return (
    <div className="space-y-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-2.5">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div role="tablist" aria-label="RULE_TREE 编辑模式" className="inline-flex items-center gap-1 rounded-md bg-[var(--surface-elevated)] p-0.5">
          <button
            type="button"
            role="tab"
            aria-selected={mode === 'visual'}
            disabled={disabled}
            onClick={() => handleSwitchMode('visual')}
            className={cn(
              'inline-flex h-6 items-center gap-1 rounded px-2 text-[11px] font-medium cursor-pointer transition-colors',
              mode === 'visual'
                ? 'bg-[var(--surface-panel)] text-[var(--brand)] shadow-xs'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            )}
          >
            <FormInput className="size-3" aria-hidden="true" />
            可视化规则
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={mode === 'json'}
            disabled={disabled}
            onClick={() => handleSwitchMode('json')}
            className={cn(
              'inline-flex h-6 items-center gap-1 rounded px-2 text-[11px] font-medium cursor-pointer transition-colors',
              mode === 'json'
                ? 'bg-[var(--surface-panel)] text-[var(--brand)] shadow-xs'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            )}
          >
            <Code2 className="size-3" aria-hidden="true" />
            JSON 源码
          </button>
        </div>

        {mode === 'visual' && (
          <div className="flex items-center gap-1.5">
            <label htmlFor={`${idPrefix}-comb`} className="text-[11px] text-[var(--text-muted)]">
              逻辑关系
            </label>
            <select
              id={`${idPrefix}-comb`}
              value={combinator}
              disabled={disabled}
              onChange={(e) => {
                const nextComb = e.target.value as RootCombinator;
                const nextLeaves = nextComb === 'not' ? [leaves[0] ?? createDefaultRuleLeaf()] : leaves;
                commitVisual(nextComb, nextLeaves);
              }}
              className="console-field-input h-7 rounded-md border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-2 text-[11px] text-[var(--text-primary)]"
            >
              <option value="all">全部满足 (ALL)</option>
              <option value="any">任一满足 (ANY)</option>
              <option value="not">取反 (NOT)</option>
            </select>
          </div>
        )}
      </div>

      <datalist id={datalistId}>
        <option value="$.workflow.input.approved" />
        <option value="$.workflow.input.amount" />
        {upstreamNodeIds.map((nid) => (
          <option key={`${nid}-out`} value={`$.nodes.${nid}.output.`} />
        ))}
        {upstreamNodeIds.map((nid) => (
          <option key={`${nid}-st`} value={`$.nodes.${nid}.status`} />
        ))}
      </datalist>

      {mode === 'visual' ? (
        <div className="space-y-2">
          {leaves.map((leaf, idx) => (
            <div
              key={idx}
              className="space-y-1.5 rounded-md border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2"
            >
              <div className="flex items-center gap-1.5">
                <input
                  type="text"
                  list={datalistId}
                  disabled={disabled}
                  aria-label={`条件路径 ${idx + 1}`}
                  value={leaf.path}
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  onChange={(e) => {
                    const cloned = [...leaves];
                    cloned[idx] = { ...leaf, path: e.target.value };
                    commitVisual(combinator, cloned, draftValues);
                  }}
                  placeholder="$.nodes.step1.output.score"
                  className={cn(INPUT_CLASS, 'font-mono-tabular')}
                />
                {combinator !== 'not' && leaves.length > 1 && !disabled && (
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    aria-label={`删除条件行 ${idx + 1}`}
                    onClick={() => {
                      const nextLeaves = leaves.filter((_, i) => i !== idx);
                      const nextDrafts = draftValues.filter((_, i) => i !== idx);
                      commitVisual(combinator, nextLeaves, nextDrafts);
                    }}
                    className="h-8 px-1.5"
                  >
                    <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                  </Button>
                )}
              </div>

              <div className="grid grid-cols-1 gap-1.5 sm:grid-cols-2">
                <select
                  disabled={disabled}
                  aria-label={`条件算子 ${idx + 1}`}
                  value={leaf.op}
                  onChange={(e) => {
                    const nextOp = e.target.value as RuleTreeOperator;
                    const nextVal =
                      nextOp === 'exists' || nextOp === 'isNull'
                        ? true
                        : nextOp === 'in'
                          ? Array.isArray(leaf.value)
                            ? leaf.value
                            : []
                          : leaf.value ?? '';
                    const cloned = [...leaves];
                    cloned[idx] = { ...leaf, op: nextOp, value: nextVal };
                    commitVisual(combinator, cloned);
                  }}
                  className={INPUT_CLASS}
                >
                  {RULE_TREE_OPERATORS.map((op) => (
                    <option key={op} value={op}>
                      {RULE_TREE_OPERATOR_LABELS[op]}
                    </option>
                  ))}
                </select>

                {leaf.op === 'exists' || leaf.op === 'isNull' ? (
                  <select
                    disabled={disabled}
                    aria-label={`条件期望布尔值 ${idx + 1}`}
                    value={leaf.value === false ? 'false' : 'true'}
                    onChange={(e) => {
                      const cloned = [...leaves];
                      cloned[idx] = { ...leaf, value: e.target.value === 'true' };
                      commitVisual(combinator, cloned);
                    }}
                    className={cn(INPUT_CLASS, 'font-mono-tabular')}
                  >
                    <option value="true">true（是）</option>
                    <option value="false">false（否）</option>
                  </select>
                ) : (
                  <input
                    type="text"
                    disabled={disabled}
                    aria-label={`条件比较值 ${idx + 1}`}
                    value={draftValues[idx] ?? formatRuleLeafValueForInput(leaf.op, leaf.value)}
                    autoCorrect="off"
                    autoCapitalize="none"
                    spellCheck={false}
                    onChange={(e) => {
                      const rawText = e.target.value;
                      const nextDrafts = leaves.map((l, i) =>
                        i === idx
                          ? rawText
                          : draftValues[i] ?? formatRuleLeafValueForInput(l.op, l.value),
                      );
                      const cloned = [...leaves];
                      cloned[idx] = {
                        ...leaf,
                        value: parseRuleLeafValueInput(leaf.op, rawText),
                      };
                      commitVisual(combinator, cloned, nextDrafts);
                    }}
                    placeholder={
                      leaf.op === 'in'
                        ? '["A", "B"] 或 A, B'
                        : leaf.op === 'regex'
                          ? '^OK-[0-9]+$'
                          : '200 / true / OK'
                    }
                    className={cn(INPUT_CLASS, 'font-mono-tabular')}
                  />
                )}
              </div>
            </div>
          ))}

          {combinator !== 'not' && !disabled && (
            <Button
              type="button"
              size="sm"
              variant="secondary"
              onClick={() => commitVisual(combinator, [...leaves, createDefaultRuleLeaf()])}
              className="h-7 text-[11px]"
            >
              <Plus className="size-3" aria-hidden="true" />
              添加规则条件
            </Button>
          )}
        </div>
      ) : (
        <textarea
          rows={5}
          disabled={disabled}
          spellCheck={false}
          aria-label="RULE_TREE 原始 JSON 表达式"
          value={rawJson}
          onChange={(e) => {
            const next = e.target.value;
            lastEmittedRef.current = next;
            setRawJson(next);
            const parsed = parseRuleTreeJson(next);
            setJsonError(parsed.ok ? null : parsed.error);
            onChange(next);
          }}
          className="console-field-input w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-panel)] p-2 font-mono-tabular text-[11px] leading-5 text-[var(--text-primary)]"
          placeholder='{"all":[{"path":"$.workflow.input.approved","op":"==","value":true}]}'
        />
      )}

      {jsonError && (
        <p role="alert" className="text-[11px] text-[var(--status-danger)]">
          {jsonError}
        </p>
      )}
    </div>
  );
}
