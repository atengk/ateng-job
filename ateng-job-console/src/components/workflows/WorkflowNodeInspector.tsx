/**
 * 工作流 DAG 画布右侧节点属性与连线检查器。
 *
 * <p>主流程概览：1) 编辑选中节点基础属性（ID 重命名自动重连边/分支、展示名、汇聚策略 joinPolicy）与出边连线；
 * 2) 按节点类型分流展示专属配置：TASK（绑定同租户 JobDefinition + DTO 入参模板 + 超时/重试/容错）、
 * CONDITION（matchMode + 有序分支 RULE_TREE 可视化构造器 / 按 capabilities.celExpression 启用的 CEL 编辑器 + 默认分支）、
 * DELAY（毫秒延迟与快捷时长胶囊）；3) 变更条件分支目标时由父组件同步画布连线，确保双向一致。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { useEffect, useMemo, useState } from 'react';
import {
  AlertTriangle,
  ArrowRight,
  Clock,
  Cog,
  GitBranch,
  Link2,
  Plus,
  Trash2,
  X,
} from 'lucide-react';
import type {
  ConditionExpressionType,
  ConditionMatchMode,
  JobDefinitionResponse,
  WorkflowConditionBranchPayload,
  WorkflowDagEdgePayload,
  WorkflowDagNodePayload,
  WorkflowJoinPolicy,
} from '../../api/types';
import { createDefaultRuleTree, serializeRuleTree } from '../../utils/ruleTree';
import { Badge } from '../ui/Badge';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';
import { RuleTreeBuilder } from './RuleTreeBuilder';
import { TaskParamsTemplateEditor } from './TaskParamsTemplateEditor';
import {
  WORKFLOW_JOIN_POLICY_OPTIONS,
  WORKFLOW_NODE_TYPE_META,
} from './workflowStatusMeta';

// ===== 契约与快捷常量 =====

export interface WorkflowNodeInspectorProps {
  node: WorkflowDagNodePayload | null;
  allNodes: WorkflowDagNodePayload[];
  allEdges: WorkflowDagEdgePayload[];
  definitions: JobDefinitionResponse[];
  celEnabled: boolean;
  readOnly?: boolean;
  onUpdateNode: (nodeId: string, updater: (prev: WorkflowDagNodePayload) => WorkflowDagNodePayload) => void;
  onRenameNodeId: (oldId: string, newId: string) => string | null;
  onDeleteNode: (nodeId: string) => void;
  onConnectEdge: (from: string, to: string) => void;
  onDisconnectEdge: (from: string, to: string) => void;
}

const INPUT_CLASS =
  'console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-panel)] px-2.5 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';

const DELAY_PRESETS: Array<{ label: string; ms: number }> = [
  { label: '1 秒', ms: 1_000 },
  { label: '5 秒', ms: 5_000 },
  { label: '1 分钟', ms: 60_000 },
  { label: '5 分钟', ms: 300_000 },
  { label: '1 小时', ms: 3_600_000 },
];

export function WorkflowNodeInspector({
  node,
  allNodes,
  allEdges,
  definitions,
  celEnabled,
  readOnly = false,
  onUpdateNode,
  onRenameNodeId,
  onDeleteNode,
  onConnectEdge,
  onDisconnectEdge,
}: WorkflowNodeInspectorProps) {
  const [idDraft, setIdDraft] = useState<string>('');
  const [editingIdFor, setEditingIdFor] = useState<string | null>(null);
  const [idError, setIdError] = useState<string | null>(null);
  const [connectTarget, setConnectTarget] = useState('');
  const [defKeyword, setDefKeyword] = useState('');

  const nodeId = node?.id ?? '';

  // 切换画布选中节点时立即复位重命名、连线与定义筛选草稿，防止跨节点残留
  useEffect(() => {
    setEditingIdFor(null);
    setIdError(null);
    setConnectTarget('');
    setDefKeyword('');
  }, [nodeId]);

  const filteredDefinitions = useMemo(() => {
    const kw = defKeyword.trim().toLowerCase();
    if (!kw) return definitions;
    return definitions.filter(
      (d) =>
        (d.definitionKey ?? '').toLowerCase().includes(kw) ||
        (d.displayName ?? '').toLowerCase().includes(kw) ||
        (d.workerGroup ?? '').toLowerCase().includes(kw),
    );
  }, [definitions, defKeyword]);

  const otherNodes = useMemo(
    () => allNodes.filter((n): n is WorkflowDagNodePayload & { id: string } => Boolean(n.id && n.id !== nodeId)),
    [allNodes, nodeId],
  );

  const incomingIds = useMemo(
    () => allEdges.filter((e) => e.to === nodeId && e.from).map((e) => e.from!),
    [allEdges, nodeId],
  );

  const outgoingIds = useMemo(
    () => allEdges.filter((e) => e.from === nodeId && e.to).map((e) => e.to!),
    [allEdges, nodeId],
  );

  const availableConnectTargets = useMemo(
    () => otherNodes.filter((n) => !outgoingIds.includes(n.id)),
    [otherNodes, outgoingIds],
  );

  if (!node || !node.id) {
    return (
      <div className="flex h-full flex-col items-center justify-center gap-2 p-6 text-center text-xs text-[var(--text-muted)]">
        <Cog className="size-6 opacity-40" aria-hidden="true" />
        <p className="font-medium text-[var(--text-secondary)]">点击画布中的任意节点进行配置</p>
        <p className="leading-relaxed">
          支持从顶部工具条拖拽或点击添加 TASK / CONDITION / DELAY 节点，拖动手柄连线后点击「自动排版」即可快速整理。
        </p>
      </div>
    );
  }

  const nodeType = node.type ?? 'TASK';
  const typeMeta = WORKFLOW_NODE_TYPE_META[nodeType];
  const TypeIcon = nodeType === 'CONDITION' ? GitBranch : nodeType === 'DELAY' ? Clock : Cog;

  const commitRename = () => {
    const trimmed = idDraft.trim();
    if (!trimmed || trimmed === nodeId) {
      setEditingIdFor(null);
      setIdError(null);
      return;
    }
    const err = onRenameNodeId(nodeId, trimmed);
    if (err) {
      setIdError(err);
    } else {
      setIdError(null);
      setEditingIdFor(null);
    }
  };

  // ===== 渲染节点基础配置 + 类型专属面板 =====
  return (
    <div
      data-testid="workflow-node-inspector"
      className="space-y-4 p-3.5 text-xs"
    >
      {/* 头部类型徽标与删除按钮 */}
      <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] pb-2.5">
        <div className="flex items-center gap-1.5 min-w-0">
          <span
            className={cn(
              'inline-flex items-center gap-1 rounded border px-1.5 py-0.5 font-mono-tabular text-[10px] font-semibold',
              typeMeta.accentClass,
            )}
          >
            <TypeIcon className="size-3" aria-hidden="true" />
            {typeMeta.badgeText}
          </span>
          <span className="truncate font-mono-tabular font-semibold text-[var(--text-primary)]">
            {node.id}
          </span>
        </div>
        {!readOnly && (
          <Button
            type="button"
            size="sm"
            variant="ghost"
            aria-label={`删除节点 ${node.id}`}
            onClick={() => onDeleteNode(node.id!)}
            className="h-7 px-2 hover:bg-rose-500/10"
          >
            <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
            删除节点
          </Button>
        )}
      </div>

      {/* 基础标识、展示名与汇聚策略 */}
      <div className="space-y-2.5">
        <div className="space-y-1">
          <label htmlFor="wf-node-id" className="block text-[11px] font-medium text-[var(--text-secondary)]">
            节点 ID（字母/数字/下划线/连字符）
          </label>
          <div className="flex items-center gap-1.5">
            <input
              id="wf-node-id"
              type="text"
              disabled={readOnly}
              value={editingIdFor === nodeId ? idDraft : nodeId}
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              onFocus={() => {
                setEditingIdFor(nodeId);
                setIdDraft(nodeId);
                setIdError(null);
              }}
              onChange={(e) => {
                setIdDraft(e.target.value);
                setIdError(null);
              }}
              onBlur={commitRename}
              onKeyDown={(e) => {
                if (e.key === 'Enter') {
                  e.preventDefault();
                  commitRename();
                }
              }}
              className={cn(INPUT_CLASS, 'font-mono-tabular')}
            />
          </div>
          {idError && (
            <p role="alert" className="text-[11px] text-[var(--status-danger)]">
              {idError}
            </p>
          )}
        </div>

        <div className="space-y-1">
          <label htmlFor="wf-node-name" className="block text-[11px] font-medium text-[var(--text-secondary)]">
            展示名称
          </label>
          <input
            id="wf-node-name"
            type="text"
            disabled={readOnly}
            value={node.name ?? ''}
            onChange={(e) =>
              onUpdateNode(nodeId, (prev) => ({
                ...prev,
                name: e.target.value,
              }))
            }
            placeholder="例如：风控评分校验"
            className={INPUT_CLASS}
          />
        </div>

        <div className="space-y-1">
          <label htmlFor="wf-node-join-policy" className="block text-[11px] font-medium text-[var(--text-secondary)]">
            汇聚策略 (joinPolicy)
          </label>
          <select
            id="wf-node-join-policy"
            disabled={readOnly}
            value={node.joinPolicy ?? 'ALL_SUCCESS'}
            onChange={(e) =>
              onUpdateNode(nodeId, (prev) => ({
                ...prev,
                joinPolicy: e.target.value as WorkflowJoinPolicy,
              }))
            }
            className={INPUT_CLASS}
          >
            {WORKFLOW_JOIN_POLICY_OPTIONS.map((opt) => (
              <option key={opt.value} value={opt.value}>
                {opt.label}
              </option>
            ))}
          </select>
          <p className="text-[11px] text-[var(--text-muted)]">
            {WORKFLOW_JOIN_POLICY_OPTIONS.find((o) => o.value === (node.joinPolicy ?? 'ALL_SUCCESS'))?.hint}
          </p>
        </div>
      </div>

      {/* TASK 专属配置 */}
      {nodeType === 'TASK' && (
        <fieldset className="space-y-3 rounded-lg border border-sky-500/30 bg-sky-500/[0.03] p-3">
          <legend className="px-1 text-[11px] font-semibold text-[var(--text-primary)]">
            TASK 任务节点配置
          </legend>

          <div className="space-y-1.5">
            <label htmlFor="wf-task-def-key" className="block text-[11px] font-medium text-[var(--text-secondary)]">
              绑定同租户 JobDefinition <span className="text-[var(--status-danger)]">*</span>
            </label>
            {!readOnly && definitions.length > 6 && (
              <input
                type="search"
                aria-label="筛选可绑定的任务定义"
                value={defKeyword}
                onChange={(e) => setDefKeyword(e.target.value)}
                placeholder="输入定义键 / 名称 / 工作组快速过滤..."
                className={cn(INPUT_CLASS, 'h-7 text-[11px]')}
              />
            )}
            <select
              id="wf-task-def-key"
              disabled={readOnly}
              value={node.definitionKey ?? ''}
              onChange={(e) =>
                onUpdateNode(nodeId, (prev) => ({
                  ...prev,
                  definitionKey: e.target.value || undefined,
                }))
              }
              className={cn(INPUT_CLASS, 'font-mono-tabular')}
            >
              <option value="">请选择 JobDefinition...</option>
              {node.definitionKey &&
                !filteredDefinitions.some((d) => d.definitionKey === node.definitionKey) && (
                  <option value={node.definitionKey}>{node.definitionKey}（当前引用）</option>
                )}
              {filteredDefinitions.map((d) => (
                <option key={d.definitionKey} value={d.definitionKey}>
                  {d.definitionKey} — {d.displayName ?? d.definitionKey} [{d.workerGroup ?? 'default'}]
                </option>
              ))}
            </select>
          </div>

          <TaskParamsTemplateEditor
            key={`params-${nodeId}-${node.definitionKey ?? ''}`}
            definitionKey={node.definitionKey}
            value={node.paramsTemplate ?? ''}
            upstreamNodeIds={incomingIds}
            disabled={readOnly}
            onChange={(nextJson) =>
              onUpdateNode(nodeId, (prev) => ({
                ...prev,
                paramsTemplate: nextJson || undefined,
              }))
            }
          />

          <div className="grid grid-cols-2 gap-2">
            <div className="space-y-1">
              <label htmlFor="wf-task-timeout" className="block text-[11px] text-[var(--text-secondary)]">
                超时覆写 (ms)
              </label>
              <input
                id="wf-task-timeout"
                type="number"
                min={0}
                step={1}
                disabled={readOnly}
                value={node.timeoutMs ?? ''}
                onChange={(e) => {
                  const raw = e.target.value.trim();
                  onUpdateNode(nodeId, (prev) => ({
                    ...prev,
                    timeoutMs: raw === '' ? undefined : Math.max(0, Number(raw)),
                  }));
                }}
                placeholder="继承定义"
                className={cn(INPUT_CLASS, 'font-mono-tabular')}
              />
            </div>
            <div className="space-y-1">
              <label htmlFor="wf-task-retries" className="block text-[11px] text-[var(--text-secondary)]">
                重试覆写次数
              </label>
              <input
                id="wf-task-retries"
                type="number"
                min={0}
                step={1}
                disabled={readOnly}
                value={node.maxRetries ?? ''}
                onChange={(e) => {
                  const raw = e.target.value.trim();
                  onUpdateNode(nodeId, (prev) => ({
                    ...prev,
                    maxRetries: raw === '' ? undefined : Math.max(0, Number(raw)),
                  }));
                }}
                placeholder="继承定义"
                className={cn(INPUT_CLASS, 'font-mono-tabular')}
              />
            </div>
          </div>

          <label className="flex cursor-pointer items-center gap-2 text-xs text-[var(--text-primary)]">
            <input
              type="checkbox"
              disabled={readOnly}
              checked={Boolean(node.continueOnFailure)}
              onChange={(e) =>
                onUpdateNode(nodeId, (prev) => ({
                  ...prev,
                  continueOnFailure: e.target.checked,
                }))
              }
              className="size-4 accent-[var(--brand)]"
            />
            <span>失败后继续推进下游 (continueOnFailure)</span>
          </label>
        </fieldset>
      )}

      {/* CONDITION 专属配置（RULE_TREE 可视化 + 按 capabilities.celExpression 启用的 CEL） */}
      {nodeType === 'CONDITION' && (
        <fieldset className="space-y-3 rounded-lg border border-violet-500/30 bg-violet-500/[0.03] p-3">
          <legend className="px-1 text-[11px] font-semibold text-[var(--text-primary)]">
            CONDITION 条件分支配置
          </legend>

          <div className="space-y-1">
            <label htmlFor="wf-cond-match-mode" className="block text-[11px] font-medium text-[var(--text-secondary)]">
              分支命中模式 (matchMode)
            </label>
            <select
              id="wf-cond-match-mode"
              disabled={readOnly}
              value={node.matchMode ?? 'FIRST_MATCH'}
              onChange={(e) =>
                onUpdateNode(nodeId, (prev) => ({
                  ...prev,
                  matchMode: e.target.value as ConditionMatchMode,
                }))
              }
              className={INPUT_CLASS}
            >
              <option value="FIRST_MATCH">FIRST_MATCH（按顺序首条命中即止，默认）</option>
              <option value="ALL_MATCH">ALL_MATCH（评估全部命中分支并行路由）</option>
            </select>
          </div>

          <div className="space-y-2">
            <div className="flex items-center justify-between gap-2">
              <span className="text-[11px] font-semibold text-[var(--text-primary)]">
                有序条件分支（{node.branches?.length ?? 0} 条）
              </span>
              {!readOnly && (
                <Button
                  type="button"
                  size="sm"
                  variant="secondary"
                  onClick={() => {
                    const nextIndex = (node.branches?.length ?? 0) + 1;
                    // 优先挑选尚未作为直接上游的节点，避免点击新增分支时误连出回边触发环路告警
                    const incomingSet = new Set(incomingIds);
                    const safeDefaultTarget =
                      otherNodes.find((n) => !incomingSet.has(n.id))?.id ?? '';
                    const newBranch: WorkflowConditionBranchPayload = {
                      name: `分支 ${nextIndex}`,
                      expressionType: 'RULE_TREE',
                      expression: serializeRuleTree(createDefaultRuleTree()),
                      targetNodeId: safeDefaultTarget || undefined,
                    };
                    onUpdateNode(nodeId, (prev) => ({
                      ...prev,
                      branches: [...(prev.branches ?? []), newBranch],
                    }));
                    if (safeDefaultTarget) {
                      onConnectEdge(nodeId, safeDefaultTarget);
                    }
                  }}
                  className="h-7 text-[11px]"
                >
                  <Plus className="size-3" aria-hidden="true" />
                  新增分支
                </Button>
              )}
            </div>

            {(node.branches ?? []).length === 0 ? (
              <p className="rounded-md border border-dashed border-[var(--border-strong)] p-2.5 text-[11px] text-[var(--text-muted)]">
                暂无条件分支。请直接从画布拖出连线至下游节点，或点击右上角「新增分支」。
              </p>
            ) : (
              (node.branches ?? []).map((branch, idx) => {
                const exprType: ConditionExpressionType = branch.expressionType ?? 'RULE_TREE';
                const updateBranch = (patch: Partial<WorkflowConditionBranchPayload>) => {
                  onUpdateNode(nodeId, (prev) => {
                    const cloned = [...(prev.branches ?? [])];
                    cloned[idx] = { ...cloned[idx], ...patch };
                    return { ...prev, branches: cloned };
                  });
                };
                return (
                  <div
                    key={`${nodeId}-branch-${idx}`}
                    data-testid={`condition-branch-${idx}`}
                    className="space-y-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5"
                  >
                    <div className="flex items-center justify-between gap-1.5">
                      <Badge tone="info">分支 #{idx + 1}</Badge>
                      {!readOnly && (
                        <Button
                          type="button"
                          size="sm"
                          variant="ghost"
                          aria-label={`删除条件分支 ${idx + 1}`}
                          onClick={() => {
                            const prevTarget = branch.targetNodeId;
                            const nextBranches = (node.branches ?? []).filter((_, i) => i !== idx);
                            onUpdateNode(nodeId, (prev) => ({
                              ...prev,
                              branches: (prev.branches ?? []).filter((_, i) => i !== idx),
                            }));
                            if (
                              prevTarget &&
                              !nextBranches.some((b) => b.targetNodeId === prevTarget) &&
                              node.defaultTargetNodeId !== prevTarget
                            ) {
                              onDisconnectEdge(nodeId, prevTarget);
                            }
                          }}
                          className="h-6 px-1.5"
                        >
                          <Trash2 className="size-3 text-[var(--status-danger)]" aria-hidden="true" />
                        </Button>
                      )}
                    </div>

                    <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                      <div className="space-y-0.5">
                        <label className="block text-[10px] text-[var(--text-muted)]">分支名称</label>
                        <input
                          type="text"
                          disabled={readOnly}
                          aria-label={`分支 ${idx + 1} 名称`}
                          value={branch.name ?? ''}
                          onChange={(e) => updateBranch({ name: e.target.value })}
                          placeholder="例如：高额审批"
                          className={INPUT_CLASS}
                        />
                      </div>
                      <div className="space-y-0.5">
                        <label className="block text-[10px] text-[var(--text-muted)]">目标节点 (targetNodeId)</label>
                        <select
                          disabled={readOnly}
                          aria-label={`分支 ${idx + 1} 目标节点`}
                          value={branch.targetNodeId ?? ''}
                          onChange={(e) => {
                            const prevTarget = branch.targetNodeId;
                            const nextTarget = e.target.value;
                            const nextBranches = (node.branches ?? []).map((b, i) =>
                              i === idx ? { ...b, targetNodeId: nextTarget || undefined } : b,
                            );
                            updateBranch({ targetNodeId: nextTarget || undefined });
                            if (nextTarget) {
                              onConnectEdge(nodeId, nextTarget);
                            }
                            if (
                              prevTarget &&
                              prevTarget !== nextTarget &&
                              !nextBranches.some((b) => b.targetNodeId === prevTarget) &&
                              node.defaultTargetNodeId !== prevTarget
                            ) {
                              onDisconnectEdge(nodeId, prevTarget);
                            }
                          }}
                          className={cn(INPUT_CLASS, 'font-mono-tabular')}
                        >
                          <option value="">请选择下游节点...</option>
                          {otherNodes.map((n) => (
                            <option key={n.id} value={n.id}>
                              {n.id}（{n.name || n.id}）
                            </option>
                          ))}
                        </select>
                      </div>
                    </div>

                    <div className="space-y-0.5">
                      <label className="block text-[10px] text-[var(--text-muted)]">表达式引擎</label>
                      <select
                        disabled={readOnly}
                        aria-label={`分支 ${idx + 1} 表达式引擎`}
                        value={exprType}
                        onChange={(e) => {
                          const nextType = e.target.value as ConditionExpressionType;
                          updateBranch({
                            expressionType: nextType,
                            expression:
                              nextType === 'RULE_TREE'
                                ? serializeRuleTree(createDefaultRuleTree())
                                : 'workflow.input.amount >= 1000',
                          });
                        }}
                        className={INPUT_CLASS}
                      >
                        <option value="RULE_TREE">RULE_TREE（内置零反射结构化条件树）</option>
                        <option value="CEL" disabled={!celEnabled && exprType !== 'CEL'}>
                          CEL 沙箱表达式{celEnabled ? '（已启用）' : '（需装配 plugin-expr-cel）'}
                        </option>
                      </select>
                    </div>

                    {exprType === 'CEL' ? (
                      <div className="space-y-1.5">
                        {!celEnabled && (
                          <div
                            role="status"
                            className="flex items-start gap-1.5 rounded-md border border-amber-500/35 bg-amber-500/10 px-2 py-1.5 text-[11px] text-amber-800 dark:text-amber-200"
                          >
                            <AlertTriangle className="mt-0.5 size-3.5 shrink-0" aria-hidden="true" />
                            <span>当前后端 capabilities.celExpression = false，保存 CEL 表达式将被服务端拦截。</span>
                          </div>
                        )}
                        <textarea
                          rows={3}
                          disabled={readOnly}
                          spellCheck={false}
                          aria-label={`分支 ${idx + 1} CEL 表达式`}
                          value={branch.expression ?? ''}
                          onChange={(e) => updateBranch({ expression: e.target.value })}
                          placeholder="workflow.input.amount >= 1000 && nodes.step1.output.ok == true"
                          className="console-field-input w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] p-2 font-mono-tabular text-[11px] leading-5 text-[var(--text-primary)]"
                        />
                      </div>
                    ) : (
                      <RuleTreeBuilder
                        key={`${nodeId}-rt-${idx}`}
                        value={branch.expression ?? serializeRuleTree(createDefaultRuleTree())}
                        upstreamNodeIds={incomingIds}
                        disabled={readOnly}
                        onChange={(nextJson) => updateBranch({ expression: nextJson })}
                      />
                    )}
                  </div>
                );
              })
            )}
          </div>

          <div className="space-y-1 border-t border-[var(--border-subtle)] pt-2">
            <label htmlFor="wf-cond-default-target" className="block text-[11px] font-medium text-[var(--text-secondary)]">
              默认兜底分支目标 (defaultTargetNodeId，可选)
            </label>
            <select
              id="wf-cond-default-target"
              disabled={readOnly}
              value={node.defaultTargetNodeId ?? ''}
              onChange={(e) => {
                const prevDefault = node.defaultTargetNodeId;
                const nextDefault = e.target.value;
                onUpdateNode(nodeId, (prev) => ({
                  ...prev,
                  defaultTargetNodeId: nextDefault || undefined,
                }));
                if (nextDefault) {
                  onConnectEdge(nodeId, nextDefault);
                }
                if (
                  prevDefault &&
                  prevDefault !== nextDefault &&
                  !(node.branches ?? []).some((b) => b.targetNodeId === prevDefault)
                ) {
                  onDisconnectEdge(nodeId, prevDefault);
                }
              }}
              className={cn(INPUT_CLASS, 'font-mono-tabular')}
            >
              <option value="">（无默认兜底分支）</option>
              {otherNodes.map((n) => (
                <option key={n.id} value={n.id}>
                  {n.id}（{n.name || n.id}）
                </option>
              ))}
            </select>
          </div>
        </fieldset>
      )}

      {/* DELAY 专属配置 */}
      {nodeType === 'DELAY' && (
        <fieldset className="space-y-2.5 rounded-lg border border-amber-500/30 bg-amber-500/[0.04] p-3">
          <legend className="px-1 text-[11px] font-semibold text-[var(--text-primary)]">
            DELAY 延迟挂起配置（零线程占用）
          </legend>
          <div className="space-y-1">
            <label htmlFor="wf-delay-ms" className="block text-[11px] font-medium text-[var(--text-secondary)]">
              延迟毫秒数 (delayMs &gt; 0)
            </label>
            <input
              id="wf-delay-ms"
              type="number"
              min={1}
              step={100}
              disabled={readOnly}
              value={node.delayMs ?? 5000}
              onChange={(e) =>
                onUpdateNode(nodeId, (prev) => ({
                  ...prev,
                  delayMs: Math.max(1, Number(e.target.value) || 1),
                }))
              }
              className={cn(INPUT_CLASS, 'font-mono-tabular')}
            />
          </div>
          {!readOnly && (
            <div className="flex flex-wrap gap-1">
              {DELAY_PRESETS.map((p) => (
                <button
                  key={p.ms}
                  type="button"
                  onClick={() => onUpdateNode(nodeId, (prev) => ({ ...prev, delayMs: p.ms }))}
                  className="cursor-pointer rounded-md border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-2 py-0.5 text-[11px] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
                >
                  {p.label}
                </button>
              ))}
            </div>
          )}
        </fieldset>
      )}

      {/* 出边连线快速管理（兼顾键盘无障碍与拖拽连线） */}
      <div className="space-y-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-2.5">
        <div className="flex items-center gap-1.5 text-[11px] font-semibold text-[var(--text-primary)]">
          <Link2 className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
          下游出边连线（{outgoingIds.length}）
        </div>
        {outgoingIds.length === 0 ? (
          <p className="text-[11px] text-[var(--text-muted)]">暂无下游连线（末端节点）</p>
        ) : (
          <ul className="space-y-1">
            {outgoingIds.map((targetId) => (
              <li
                key={targetId}
                className="flex items-center justify-between gap-2 rounded-md border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-2 py-1 font-mono-tabular text-[11px]"
              >
                <span className="inline-flex items-center gap-1 truncate text-[var(--text-primary)]">
                  <span>{nodeId}</span>
                  <ArrowRight className="size-3 text-[var(--text-muted)]" aria-hidden="true" />
                  <span>{targetId}</span>
                </span>
                {!readOnly && (
                  <button
                    type="button"
                    aria-label={`断开连线 ${nodeId} 到 ${targetId}`}
                    onClick={() => onDisconnectEdge(nodeId, targetId)}
                    className="cursor-pointer rounded p-0.5 text-[var(--text-muted)] hover:bg-rose-500/10 hover:text-[var(--status-danger)]"
                  >
                    <X className="size-3" aria-hidden="true" />
                  </button>
                )}
              </li>
            ))}
          </ul>
        )}

        {!readOnly && availableConnectTargets.length > 0 && (
          <div className="flex items-center gap-1.5 pt-1">
            <select
              aria-label="选择要连线的下游节点"
              value={connectTarget}
              onChange={(e) => setConnectTarget(e.target.value)}
              className={cn(INPUT_CLASS, 'flex-1 font-mono-tabular')}
            >
              <option value="">选择下游节点建立连线...</option>
              {availableConnectTargets.map((n) => (
                <option key={n.id} value={n.id}>
                  {n.id}（{n.name || n.id}）
                </option>
              ))}
            </select>
            <Button
              type="button"
              size="sm"
              variant="secondary"
              disabled={!connectTarget}
              onClick={() => {
                if (connectTarget) {
                  onConnectEdge(nodeId, connectTarget);
                  setConnectTarget('');
                }
              }}
            >
              连线
            </Button>
          </div>
        )}
      </div>
    </div>
  );
}
