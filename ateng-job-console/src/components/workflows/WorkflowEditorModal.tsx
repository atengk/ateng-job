/**
 * 工作流 DAG 编排工作台抽屉：集成按需懒加载 @xyflow/react 画布、三类节点拖拽/快捷添加、
 * 实时 Kahn 防环与条件出边双向一致同步、服务端预检与乐观锁保存。
 *
 * <p>主流程概览：1) 初始化新建草稿或既有 WorkflowDefinition 节点/边/调度配置；
 * 2) 维护 DAG 节点与有向边双向状态（CONDITION 节点连线与 branches/defaultTargetNodeId 自动同步）；
 * 3) 实时执行 checkWorkflowTopology 本地防环预检，支持一键自动排版与 POST /workflows/validate 服务端校验；
 * 4) 提交 createWorkflow / updateWorkflow（携带乐观锁 version 与变更原因）。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  CheckCircle2,
  ChevronDown,
  Clock,
  Cog,
  GitBranch,
  Maximize2,
  Minimize2,
  Plus,
  ShieldCheck,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type {
  CreateWorkflowRequest,
  MisfirePolicy,
  OverlappingPolicy,
  TriggerConfigPayload,
  TriggerType,
  UpdateWorkflowRequest,
  WorkflowDagEdgePayload,
  WorkflowDagNodePayload,
  WorkflowDefinitionResponse,
  WorkflowFailurePolicy,
  WorkflowNodeType,
} from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import { parseTriggerConfig } from '../../utils/format';
import { createDefaultRuleTree, serializeRuleTree } from '../../utils/ruleTree';
import { autoLayoutWorkflowDag, checkWorkflowTopology } from '../../utils/workflowLayout';
import { Badge } from '../ui/Badge';
import { Button } from '../ui/Button';
import { Dialog } from '../ui/Dialog';
import { CronPreviewPanel } from '../definitions/CronPreviewPanel';
import { WorkflowNodeInspector } from './WorkflowNodeInspector';
import { WORKFLOW_FAILURE_POLICY_OPTIONS } from './workflowStatusMeta';

// 严格通过动态 import() 懒加载 @xyflow/react 画布，保障首屏主包零增长
const LazyWorkflowDagCanvas = lazy(() => import('./WorkflowDagCanvas'));

export interface WorkflowEditorModalProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  editing: WorkflowDefinitionResponse | null;
  readOnly?: boolean;
  onSaved: (saved: WorkflowDefinitionResponse, isNew: boolean) => void;
}

const NODE_ID_REGEX = /^[A-Za-z0-9_-]{1,128}$/;

const INPUT_CLASS =
  'console-field-input h-8 w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';

function nextNodeId(prefix: string, existing: WorkflowDagNodePayload[]): string {
  const taken = new Set(existing.map((n) => n.id).filter(Boolean));
  let idx = 1;
  while (taken.has(`${prefix}_${idx}`)) {
    idx++;
  }
  return `${prefix}_${idx}`;
}

export function WorkflowEditorModal({
  open,
  onOpenChange,
  editing,
  readOnly = false,
  onSaved,
}: WorkflowEditorModalProps) {
  const { bootstrap } = useConsole();
  const queryClient = useQueryClient();
  const isNew = editing === null;
  const celEnabled = Boolean(bootstrap?.capabilities?.celExpression);

  // 拉取同租户 JobDefinition 供 TASK 节点下拉绑定，以及排除日历列表
  const definitionsQuery = useQuery({
    queryKey: ['definitions', 'workflow-picker'],
    queryFn: () => adminApi.listDefinitions({ page: 1, size: 100 }),
    enabled: open,
  });

  const calendarsQuery = useQuery({
    queryKey: ['calendars', 'workflow-picker'],
    queryFn: () => adminApi.listCalendars({ includeGlobal: true, page: 1, size: 100 }),
    enabled: open,
  });

  // 同名 calendarKey 按租户优先于 global 归并，避免下拉框出现重复选项
  const resolvedCalendarOptions = useMemo(() => {
    const map = new Map<string, { calendarKey: string; displayName: string; isGlobal: boolean }>();
    for (const cal of calendarsQuery.data?.items ?? []) {
      if (!cal.calendarKey) continue;
      const isGlobal = cal.tenantId === 'global';
      const existing = map.get(cal.calendarKey);
      if (!existing || (existing.isGlobal && !isGlobal)) {
        map.set(cal.calendarKey, {
          calendarKey: cal.calendarKey,
          displayName: cal.displayName ?? cal.calendarKey,
          isGlobal,
        });
      }
    }
    return Array.from(map.values()).sort((a, b) => a.calendarKey.localeCompare(b.calendarKey));
  }, [calendarsQuery.data]);

  // ===== 表单与 DAG 状态 =====
  const [workflowKey, setWorkflowKey] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [description, setDescription] = useState('');
  // 后端 WorkflowDefinitionLifecycleCoordinator 仅支持 MANUAL 与 CRON 两种触发类型
  const [triggerType, setTriggerType] = useState<'MANUAL' | 'CRON'>('MANUAL');
  const [cronExpr, setCronExpr] = useState('0 */15 * * * *');
  const [zoneId, setZoneId] = useState('Asia/Shanghai');
  const [calendarKey, setCalendarKey] = useState('');
  const [failurePolicy, setFailurePolicy] = useState<WorkflowFailurePolicy>('FAIL_FAST');
  const [overlappingPolicy, setOverlappingPolicy] = useState<OverlappingPolicy>('SKIP');
  const [misfirePolicy, setMisfirePolicy] = useState<MisfirePolicy>('IGNORE');
  const [defaultInput, setDefaultInput] = useState('');
  const [enabled, setEnabled] = useState(true);
  const [reason, setReason] = useState('');
  const [scheduleExpanded, setScheduleExpanded] = useState(false);

  const [nodes, setNodes] = useState<WorkflowDagNodePayload[]>([]);
  const [edges, setEdges] = useState<WorkflowDagEdgePayload[]>([]);
  const [selectedNodeId, setSelectedNodeId] = useState<string | null>(null);
  const nodesRef = useRef<WorkflowDagNodePayload[]>([]);
  nodesRef.current = nodes;

  const [formError, setFormError] = useState<string | null>(null);
  const [validateInfo, setValidateInfo] = useState<string | null>(null);
  const [validating, setValidating] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [canvasExpanded, setCanvasExpanded] = useState(false);
  const initialSnapshotRef = useRef<string>('');
  const sessionSeqRef = useRef(0);

  useEffect(() => {
    sessionSeqRef.current += 1;
    setValidating(false);
    setSubmitting(false);
    if (!open) return;
    setFormError(null);
    setValidateInfo(null);
    setReason('');

    if (editing) {
      const cfg = parseTriggerConfig(editing.triggerConfig);
      setWorkflowKey(editing.workflowKey ?? '');
      setDisplayName(editing.displayName ?? '');
      setDescription(editing.description ?? '');
      setTriggerType(editing.triggerType === 'CRON' ? 'CRON' : 'MANUAL');
      setCronExpr(cfg.cron ?? '0 */15 * * * *');
      setZoneId(cfg.zoneId ?? 'Asia/Shanghai');
      setCalendarKey(editing.calendarKey ?? '');
      setFailurePolicy(editing.failurePolicy ?? 'FAIL_FAST');
      setOverlappingPolicy(editing.overlappingPolicy ?? 'SKIP');
      setMisfirePolicy(editing.misfirePolicy ?? 'IGNORE');
      setDefaultInput(editing.defaultInput ?? '');
      setEnabled(Boolean(editing.enabled));
      const initialNodes = (editing.dag?.nodes ?? []).map((n) => ({
        ...n,
        branches: n.branches ? n.branches.map((b) => ({ ...b })) : undefined,
        position: n.position ? { ...n.position } : undefined,
      }));
      const initialEdges = (editing.dag?.edges ?? []).map((e) => ({ ...e }));
      setNodes(initialNodes);
      setEdges(initialEdges);
      setSelectedNodeId(initialNodes[0]?.id ?? null);
      setScheduleExpanded(false);
      setCanvasExpanded(false);
      initialSnapshotRef.current = JSON.stringify({
        workflowKey: editing.workflowKey ?? '',
        displayName: editing.displayName ?? '',
        description: editing.description ?? '',
        triggerType: editing.triggerType === 'CRON' ? 'CRON' : 'MANUAL',
        cronExpr: cfg.cron ?? '0 */15 * * * *',
        zoneId: cfg.zoneId ?? 'Asia/Shanghai',
        calendarKey: editing.calendarKey ?? '',
        failurePolicy: editing.failurePolicy ?? 'FAIL_FAST',
        overlappingPolicy: editing.overlappingPolicy ?? 'SKIP',
        misfirePolicy: editing.misfirePolicy ?? 'IGNORE',
        defaultInput: editing.defaultInput ?? '',
        enabled: Boolean(editing.enabled),
        nodes: initialNodes,
        edges: initialEdges,
      });
    } else {
      setWorkflowKey('');
      setDisplayName('');
      setDescription('');
      setTriggerType('MANUAL');
      setCronExpr('0 */15 * * * *');
      setZoneId('Asia/Shanghai');
      setCalendarKey('');
      setFailurePolicy('FAIL_FAST');
      setOverlappingPolicy('SKIP');
      setMisfirePolicy('IGNORE');
      setDefaultInput('');
      setEnabled(true);
      setNodes([]);
      setEdges([]);
      setSelectedNodeId(null);
      setScheduleExpanded(false);
      setCanvasExpanded(false);
      initialSnapshotRef.current = JSON.stringify({
        workflowKey: '',
        displayName: '',
        description: '',
        triggerType: 'MANUAL',
        cronExpr: '0 */15 * * * *',
        zoneId: 'Asia/Shanghai',
        calendarKey: '',
        failurePolicy: 'FAIL_FAST',
        overlappingPolicy: 'SKIP',
        misfirePolicy: 'IGNORE',
        defaultInput: '',
        enabled: true,
        nodes: [],
        edges: [],
      });
    }
  }, [open, editing]);

  const currentSnapshot = useMemo(
    () =>
      JSON.stringify({
        workflowKey,
        displayName,
        description,
        triggerType,
        cronExpr,
        zoneId,
        calendarKey,
        failurePolicy,
        overlappingPolicy,
        misfirePolicy,
        defaultInput,
        enabled,
        nodes,
        edges,
      }),
    [
      workflowKey,
      displayName,
      description,
      triggerType,
      cronExpr,
      zoneId,
      calendarKey,
      failurePolicy,
      overlappingPolicy,
      misfirePolicy,
      defaultInput,
      enabled,
      nodes,
      edges,
    ],
  );
  const isDirty = open && !readOnly && initialSnapshotRef.current !== '' && currentSnapshot !== initialSnapshotRef.current;

  const topology = useMemo(() => checkWorkflowTopology(nodes, edges), [nodes, edges]);
  const selectedNode = useMemo(
    () => nodes.find((n) => n.id === selectedNodeId) ?? null,
    [nodes, selectedNodeId],
  );

  // ===== DAG 编辑操作（含 CONDITION 出边 ↔ 分支自动双向同步） =====

  const addNodeAt = useCallback(
    (type: WorkflowNodeType, position?: { x: number; y: number }) => {
      const existing = nodesRef.current;
      const prefix = type === 'CONDITION' ? 'cond' : type === 'DELAY' ? 'delay' : 'task';
      const id = nextNodeId(prefix, existing);
      const defaultDef = definitionsQuery.data?.items?.[0]?.definitionKey;
      const autoPos = position ?? {
        x: 64 + (existing.length % 4) * 280,
        y: 64 + Math.floor(existing.length / 4) * 140,
      };
      const created: WorkflowDagNodePayload =
        type === 'TASK'
          ? {
              id,
              name: `任务 ${id}`,
              type: 'TASK',
              joinPolicy: 'ALL_SUCCESS',
              definitionKey: defaultDef,
              continueOnFailure: false,
              position: autoPos,
            }
          : type === 'CONDITION'
            ? {
                id,
                name: `条件 ${id}`,
                type: 'CONDITION',
                joinPolicy: 'ALL_SUCCESS',
                matchMode: 'FIRST_MATCH',
                branches: [],
                position: autoPos,
              }
            : {
                id,
                name: `延迟 ${id}`,
                type: 'DELAY',
                joinPolicy: 'ALL_SUCCESS',
                delayMs: 5_000,
                position: autoPos,
              };
      setNodes((prev) => [...prev, created]);
      setSelectedNodeId(id);
      setValidateInfo(null);
    },
    [definitionsQuery.data],
  );

  const handleConnectEdge = useCallback((from: string, to: string) => {
    if (!from || !to || from === to) return;
    setEdges((prev) => {
      if (prev.some((e) => e.from === from && e.to === to)) {
        return prev;
      }
      return [...prev, { from, to }];
    });
    // 若源节点是 CONDITION 且尚无分支或默认目标指向 to，自动补齐一条规则树分支保持双向一致
    setNodes((prev) =>
      prev.map((n) => {
        if (n.id !== from || n.type !== 'CONDITION') return n;
        const branches = n.branches ?? [];
        const alreadyBound =
          branches.some((b) => b.targetNodeId === to) || n.defaultTargetNodeId === to;
        if (alreadyBound) return n;
        const emptyIdx = branches.findIndex((b) => !b.targetNodeId);
        if (emptyIdx >= 0) {
          const cloned = [...branches];
          cloned[emptyIdx] = { ...cloned[emptyIdx], targetNodeId: to };
          return { ...n, branches: cloned };
        }
        return {
          ...n,
          branches: [
            ...branches,
            {
              name: `分支 ${branches.length + 1}`,
              expressionType: 'RULE_TREE',
              expression: serializeRuleTree(createDefaultRuleTree()),
              targetNodeId: to,
            },
          ],
        };
      }),
    );
    setValidateInfo(null);
  }, []);

  const handleRemoveEdges = useCallback((removed: Array<{ from: string; to: string }>) => {
    if (removed.length === 0) return;
    const removedSet = new Set(removed.map((r) => `${r.from}->${r.to}`));
    setEdges((prev) => prev.filter((e) => !removedSet.has(`${e.from}->${e.to}`)));
    setNodes((prev) =>
      prev.map((n) => {
        if (n.type !== 'CONDITION' || !n.id) return n;
        const removedTargets = new Set(
          removed.filter((r) => r.from === n.id).map((r) => r.to),
        );
        if (removedTargets.size === 0) return n;
        return {
          ...n,
          branches: (n.branches ?? []).filter(
            (b) => !b.targetNodeId || !removedTargets.has(b.targetNodeId),
          ),
          defaultTargetNodeId:
            n.defaultTargetNodeId && removedTargets.has(n.defaultTargetNodeId)
              ? undefined
              : n.defaultTargetNodeId,
        };
      }),
    );
    setValidateInfo(null);
  }, []);

  const handleUpdateNode = useCallback(
    (nodeId: string, updater: (prev: WorkflowDagNodePayload) => WorkflowDagNodePayload) => {
      setNodes((prev) => prev.map((n) => (n.id === nodeId ? updater(n) : n)));
      setValidateInfo(null);
    },
    [],
  );

  const handleRenameNodeId = useCallback(
    (oldId: string, newId: string): string | null => {
      if (!NODE_ID_REGEX.test(newId)) {
        return '节点 ID 仅允许 1..128 位字母、数字、下划线或连字符';
      }
      if (nodes.some((n) => n.id === newId && n.id !== oldId)) {
        return `节点 ID [${newId}] 已存在`;
      }
      setNodes((prev) =>
        prev.map((n) => {
          const updatedId = n.id === oldId ? newId : n.id;
          if (n.type === 'CONDITION') {
            return {
              ...n,
              id: updatedId,
              branches: (n.branches ?? []).map((b) =>
                b.targetNodeId === oldId ? { ...b, targetNodeId: newId } : b,
              ),
              defaultTargetNodeId:
                n.defaultTargetNodeId === oldId ? newId : n.defaultTargetNodeId,
            };
          }
          return { ...n, id: updatedId };
        }),
      );
      setEdges((prev) =>
        prev.map((e) => ({
          from: e.from === oldId ? newId : e.from,
          to: e.to === oldId ? newId : e.to,
        })),
      );
      setSelectedNodeId((prev) => (prev === oldId ? newId : prev));
      setValidateInfo(null);
      return null;
    },
    [nodes],
  );

  const handleDeleteNodes = useCallback((nodeIds: string[]) => {
    if (nodeIds.length === 0) return;
    const removedSet = new Set(nodeIds);
    setNodes((prev) =>
      prev
        .filter((n) => !n.id || !removedSet.has(n.id))
        .map((n) => {
          if (n.type !== 'CONDITION') return n;
          return {
            ...n,
            branches: (n.branches ?? []).filter(
              (b) => !b.targetNodeId || !removedSet.has(b.targetNodeId),
            ),
            defaultTargetNodeId:
              n.defaultTargetNodeId && removedSet.has(n.defaultTargetNodeId)
                ? undefined
                : n.defaultTargetNodeId,
          };
        }),
    );
    setEdges((prev) =>
      prev.filter(
        (e) =>
          (!e.from || !removedSet.has(e.from)) && (!e.to || !removedSet.has(e.to)),
      ),
    );
    setSelectedNodeId((prev) => (prev && removedSet.has(prev) ? null : prev));
    setValidateInfo(null);
  }, []);

  const handleDeleteNode = useCallback(
    (nodeId: string) => handleDeleteNodes([nodeId]),
    [handleDeleteNodes],
  );

  const handleNodesPositionChange = useCallback(
    (positions: Record<string, { x: number; y: number }>) => {
      setNodes((prev) =>
        prev.map((n) => (n.id && positions[n.id] ? { ...n, position: positions[n.id] } : n)),
      );
    },
    [],
  );

  const handleAutoLayout = useCallback(() => {
    setNodes((prev) => {
      const laid = autoLayoutWorkflowDag(prev, edges);
      return prev.map((n) =>
        n.id && laid.positions[n.id] ? { ...n, position: laid.positions[n.id] } : n,
      );
    });
  }, [edges]);

  // ===== 构造规范 DAG 载荷、服务端预检与提交保存 =====

  const buildCanonicalDag = () => ({
    nodes: nodes.map((n) => ({
      ...n,
      position: n.position
        ? { x: Math.round(n.position.x ?? 0), y: Math.round(n.position.y ?? 0) }
        : undefined,
    })),
    edges: edges.filter((e) => e.from && e.to),
  });

  const buildTriggerConfig = (): string => {
    if (triggerType === 'CRON') {
      const payload: TriggerConfigPayload = {
        cron: cronExpr.trim(),
        zoneId: zoneId.trim() || 'UTC',
      };
      return JSON.stringify(payload);
    }
    return JSON.stringify({});
  };

  const handleServerValidate = async () => {
    setFormError(null);
    setValidateInfo(null);
    if (!topology.valid) {
      setFormError(topology.errors[0]);
      return;
    }
    const reqSeq = sessionSeqRef.current;
    setValidating(true);
    try {
      const res = await adminApi.validateWorkflowDag({ dag: buildCanonicalDag() });
      if (sessionSeqRef.current !== reqSeq) return;
      const groups = res.referencedWorkerGroups?.join(', ') || '无';
      setValidateInfo(
        `服务端预检通过 · 拓扑序（${res.topologicalOrder?.length ?? 0} 节点）· 引用工作组：${groups}`,
      );
    } catch (err) {
      if (sessionSeqRef.current !== reqSeq) return;
      setFormError(err instanceof AdminApiError ? err.message : '服务端 DAG 预检失败');
    } finally {
      if (sessionSeqRef.current === reqSeq) {
        setValidating(false);
      }
    }
  };

  const handleSave = async () => {
    setFormError(null);
    setValidateInfo(null);

    if (isNew && workflowKey.trim().length === 0) {
      setFormError('workflowKey 不能为空');
      return;
    }
    if (!topology.valid) {
      setFormError(topology.errors[0]);
      return;
    }
    const missingTaskDef = nodes.find((n) => n.type === 'TASK' && !n.definitionKey?.trim());
    if (missingTaskDef) {
      setFormError(`TASK 节点 [${missingTaskDef.id}] 必须绑定同租户下已存在的 JobDefinition`);
      setSelectedNodeId(missingTaskDef.id ?? null);
      return;
    }
    const trimmedInput = defaultInput.trim();
    if (trimmedInput.length > 0) {
      try {
        JSON.parse(trimmedInput);
      } catch (err) {
        setFormError(`默认全局入参 JSON 非法：${err instanceof Error ? err.message : String(err)}`);
        return;
      }
    }

    const reqSeq = sessionSeqRef.current;
    setSubmitting(true);
    try {
      const dag = buildCanonicalDag();
      if (isNew) {
        const body: CreateWorkflowRequest = {
          workflowKey: workflowKey.trim(),
          displayName: displayName.trim() || workflowKey.trim(),
          description: description.trim() || undefined,
          dag,
          triggerType: triggerType as TriggerType,
          triggerConfig: buildTriggerConfig(),
          calendarKey: calendarKey.trim() || undefined,
          defaultInput: trimmedInput || undefined,
          failurePolicy,
          overlappingPolicy,
          misfirePolicy,
          enabled,
          reason: reason.trim() || undefined,
        };
        const created = await adminApi.createWorkflow(body);
        if (sessionSeqRef.current !== reqSeq) return;
        onSaved(created, true);
        onOpenChange(false);
      } else {
        const body: UpdateWorkflowRequest = {
          displayName: displayName.trim() || editing.workflowKey,
          description: description.trim(),
          dag,
          triggerType: triggerType as TriggerType,
          triggerConfig: buildTriggerConfig(),
          calendarKey: calendarKey.trim(),
          defaultInput: trimmedInput,
          failurePolicy,
          overlappingPolicy,
          misfirePolicy,
          enabled,
          reason: reason.trim() || undefined,
          version: editing.version,
        };
        const updated = await adminApi.updateWorkflow(editing.workflowKey ?? '', body);
        if (sessionSeqRef.current !== reqSeq) return;
        onSaved(updated, false);
        onOpenChange(false);
      }
    } catch (err) {
      if (sessionSeqRef.current !== reqSeq) return;
      if (err instanceof AdminApiError && !isNew && err.code === 'VERSION_CONFLICT') {
        void queryClient.invalidateQueries({ queryKey: ['workflows'] });
        setFormError(`发生乐观锁版本冲突（${err.message}），列表已自动刷新，请关闭后重新打开编辑。`);
      } else if (err instanceof AdminApiError && err.code === 'WORKFLOW_ALREADY_EXISTS') {
        setFormError(`工作流键 [${workflowKey.trim()}] 已存在，请更换后重试。`);
      } else if (err instanceof AdminApiError) {
        setFormError(`[${err.code}] ${err.message}`);
      } else {
        setFormError('保存工作流定义失败');
      }
    } finally {
      if (sessionSeqRef.current === reqSeq) {
        setSubmitting(false);
      }
    }
  };

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      variant="drawer"
      resizable
      dirty={isDirty && !submitting}
      maxWidthClass={canvasExpanded ? 'max-w-[98vw]' : 'max-w-[min(96vw,1380px)]'}
      title={
        readOnly && editing
          ? `查看工作流拓扑（只读）：${editing.workflowKey}`
          : isNew
            ? '新建工作流 DAG 编排'
            : `工作流编排画布：${editing.workflowKey}`
      }
      description={
        readOnly && editing
          ? `只读拓扑预览 · 当前乐观锁版本 v${editing.version ?? 0}（缺少 definition:write 权限不可修改）`
          : isNew
            ? '支持 TASK / CONDITION / DELAY 三类节点编排、Kahn 防环预检与纯前端分层拓扑自动排版'
            : `当前乐观锁版本 v${editing.version ?? 0} · 保存自动生成 Append-Only 修订记录`
      }
      headerActions={
        <Button
          type="button"
          size="sm"
          variant="ghost"
          onClick={() => setCanvasExpanded((prev) => !prev)}
          title={canvasExpanded ? '还原画布尺寸' : '放大画布区域'}
        >
          {canvasExpanded ? (
            <>
              <Minimize2 className="size-3.5" aria-hidden="true" />
              还原画布
            </>
          ) : (
            <>
              <Maximize2 className="size-3.5" aria-hidden="true" />
              放大画布
            </>
          )}
        </Button>
      }
      footer={
        readOnly ? (
          <Button type="button" variant="secondary" onClick={() => onOpenChange(false)}>
            关闭
          </Button>
        ) : (
          <>
            <Button type="button" variant="ghost" onClick={() => void handleServerValidate()} disabled={validating || submitting}>
              <ShieldCheck className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
              {validating ? '预检中...' : '服务端预检'}
            </Button>
            <Button type="button" variant="secondary" onClick={() => onOpenChange(false)} disabled={submitting}>
              取消
            </Button>
            <Button
              type="button"
              variant="primary"
              data-testid="workflow-save-btn"
              onClick={() => void handleSave()}
              disabled={submitting}
            >
              {submitting ? '保存中...' : isNew ? '创建工作流' : '保存编排变更'}
            </Button>
          </>
        )
      }
    >
      <div className="space-y-3.5">
        {/* 顶栏基础属性与折叠调度设置 */}
        <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3 space-y-3">
          <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2 lg:grid-cols-4">
            <div className="space-y-1">
              <label htmlFor="wf-key" className="block text-[11px] font-medium text-[var(--text-secondary)]">
                工作流键 (workflowKey) <span className="text-[var(--status-danger)]">*</span>
              </label>
              <input
                id="wf-key"
                type="text"
                disabled={!isNew}
                value={workflowKey}
                onChange={(e) => setWorkflowKey(e.target.value)}
                autoCorrect="off"
                autoCapitalize="none"
                spellCheck={false}
                placeholder="order-fulfillment-dag"
                className={`${INPUT_CLASS} font-mono-tabular disabled:opacity-60`}
              />
            </div>

            <div className="space-y-1">
              <label htmlFor="wf-display-name" className="block text-[11px] font-medium text-[var(--text-secondary)]">
                展示名称
              </label>
              <input
                id="wf-display-name"
                type="text"
                value={displayName}
                onChange={(e) => setDisplayName(e.target.value)}
                placeholder="订单履约条件编排"
                className={INPUT_CLASS}
              />
            </div>

            <div className="space-y-1">
              <label htmlFor="wf-failure-policy" className="block text-[11px] font-medium text-[var(--text-secondary)]">
                失败收敛策略 (failurePolicy)
              </label>
              <select
                id="wf-failure-policy"
                value={failurePolicy}
                onChange={(e) => setFailurePolicy(e.target.value as WorkflowFailurePolicy)}
                className={INPUT_CLASS}
              >
                {WORKFLOW_FAILURE_POLICY_OPTIONS.map((opt) => (
                  <option key={opt.value} value={opt.value}>
                    {opt.label}
                  </option>
                ))}
              </select>
            </div>

            <div className="space-y-1">
              <label htmlFor="wf-reason" className="block text-[11px] font-medium text-[var(--text-secondary)]">
                变更原因（记入 WorkflowRevision）
              </label>
              <input
                id="wf-reason"
                type="text"
                value={reason}
                onChange={(e) => setReason(e.target.value)}
                placeholder={isNew ? '初始化条件工作流' : '调整分支条件与汇聚策略'}
                className={INPUT_CLASS}
              />
            </div>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-2 border-t border-[var(--border-subtle)] pt-2">
            <div className="flex flex-wrap items-center gap-3 text-xs">
              <label className="inline-flex cursor-pointer items-center gap-1.5">
                <input
                  id="wf-enabled"
                  type="checkbox"
                  checked={enabled}
                  onChange={(e) => setEnabled(e.target.checked)}
                  className="size-4 accent-[var(--brand)]"
                />
                <span>保存后启用工作流</span>
              </label>
              <span className="font-mono-tabular text-[11px] text-[var(--text-muted)]">
                触发：{triggerType}
              </span>
            </div>

            <Button
              type="button"
              size="sm"
              variant="ghost"
              aria-expanded={scheduleExpanded}
              onClick={() => setScheduleExpanded((prev) => !prev)}
            >
              <ChevronDown
                className={`size-3.5 transition-transform duration-200 ${scheduleExpanded ? 'rotate-180' : ''}`}
                aria-hidden="true"
              />
              {scheduleExpanded ? '收起调度与全局入参' : '展开调度与全局入参'}
            </Button>
          </div>

          <div
            aria-hidden={!scheduleExpanded || undefined}
            {...(!scheduleExpanded ? { inert: true } : {})}
            className={`grid transition-[grid-template-rows,opacity] duration-220 ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-opacity ${
              scheduleExpanded ? 'grid-rows-[1fr] opacity-100' : 'grid-rows-[0fr] opacity-0'
            }`}
          >
            <div className="min-h-0 overflow-hidden">
              <div className="grid grid-cols-1 gap-3 border-t border-[var(--border-subtle)] pt-3 sm:grid-cols-2 lg:grid-cols-3">
              <div className="space-y-1">
                <label htmlFor="wf-trigger-type" className="block text-[11px] text-[var(--text-secondary)]">
                  触发类型
                </label>
                <select
                  id="wf-trigger-type"
                  value={triggerType}
                  onChange={(e) => setTriggerType(e.target.value === 'CRON' ? 'CRON' : 'MANUAL')}
                  className={INPUT_CLASS}
                >
                  <option value="MANUAL">MANUAL（手动 / API 触发）</option>
                  <option value="CRON">CRON（6 位 Cron 表达式）</option>
                </select>
              </div>

              <div className="space-y-1">
                <label htmlFor="wf-calendar-key" className="block text-[11px] text-[var(--text-secondary)]">
                  排除日历 (calendarKey，可选)
                </label>
                <select
                  id="wf-calendar-key"
                  disabled={readOnly}
                  value={calendarKey}
                  onChange={(e) => setCalendarKey(e.target.value)}
                  className={`${INPUT_CLASS} font-mono-tabular`}
                >
                  <option value="">（不绑定排除日历）</option>
                  {resolvedCalendarOptions.map((cal) => (
                    <option key={cal.calendarKey} value={cal.calendarKey}>
                      {cal.calendarKey} — {cal.displayName}
                      {cal.isGlobal ? ' [global]' : ''}
                    </option>
                  ))}
                </select>
              </div>

              <div className="space-y-1">
                <label htmlFor="wf-description" className="block text-[11px] text-[var(--text-secondary)]">
                  工作流说明
                </label>
                <input
                  id="wf-description"
                  type="text"
                  value={description}
                  onChange={(e) => setDescription(e.target.value)}
                  className={INPUT_CLASS}
                />
              </div>

              {triggerType === 'CRON' && (
                <>
                  <div className="space-y-1">
                    <label htmlFor="wf-cron" className="block text-[11px] text-[var(--text-secondary)]">
                      6 位 Cron 表达式
                    </label>
                    <input
                      id="wf-cron"
                      type="text"
                      value={cronExpr}
                      onChange={(e) => setCronExpr(e.target.value)}
                      className={`${INPUT_CLASS} font-mono-tabular`}
                    />
                  </div>
                  <div className="space-y-1">
                    <label htmlFor="wf-zone" className="block text-[11px] text-[var(--text-secondary)]">
                      IANA 时区
                    </label>
                    <input
                      id="wf-zone"
                      type="text"
                      value={zoneId}
                      onChange={(e) => setZoneId(e.target.value)}
                      className={`${INPUT_CLASS} font-mono-tabular`}
                    />
                  </div>
                  <div className="sm:col-span-2 lg:col-span-3">
                    <CronPreviewPanel expression={cronExpr} zoneId={zoneId} calendarKey={calendarKey} count={3} />
                  </div>
                </>
              )}

              <div className="space-y-1">
                <label htmlFor="wf-overlap" className="block text-[11px] text-[var(--text-secondary)]">
                  重叠策略
                </label>
                <select
                  id="wf-overlap"
                  value={overlappingPolicy}
                  onChange={(e) => setOverlappingPolicy(e.target.value as OverlappingPolicy)}
                  className={INPUT_CLASS}
                >
                  <option value="SKIP">SKIP</option>
                  <option value="QUEUE">QUEUE</option>
                  <option value="CONCURRENT">CONCURRENT</option>
                  <option value="CANCEL_PREVIOUS">CANCEL_PREVIOUS</option>
                </select>
              </div>

              <div className="space-y-1">
                <label htmlFor="wf-misfire" className="block text-[11px] text-[var(--text-secondary)]">
                  漏跑策略
                </label>
                <select
                  id="wf-misfire"
                  value={misfirePolicy}
                  onChange={(e) => setMisfirePolicy(e.target.value as MisfirePolicy)}
                  className={INPUT_CLASS}
                >
                  <option value="IGNORE">IGNORE</option>
                  <option value="FIRE_ONCE">FIRE_ONCE</option>
                </select>
              </div>

              <div className="space-y-1 sm:col-span-2 lg:col-span-3">
                <label htmlFor="wf-default-input" className="block text-[11px] text-[var(--text-secondary)]">
                  默认全局入参 JSON（workflow.input，可选）
                </label>
                <textarea
                  id="wf-default-input"
                  rows={3}
                  spellCheck={false}
                  value={defaultInput}
                  onChange={(e) => setDefaultInput(e.target.value)}
                  placeholder='{"orderNo": "ORD-001", "amount": 200}'
                  className="console-field-input w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] p-2 font-mono-tabular text-xs text-[var(--text-primary)]"
                />
              </div>
              </div>
            </div>
          </div>
        </div>

        {/* 节点组件面板 + 本地实时防环/拓扑提示 */}
        {!readOnly && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 py-2">
            <div className="flex flex-wrap items-center gap-1.5">
              <span className="text-[11px] font-medium text-[var(--text-muted)]">拖拽或点击添加节点：</span>
              {(
                [
                  { type: 'TASK', label: '任务 TASK', icon: Cog, testId: 'palette-add-task' },
                  { type: 'CONDITION', label: '条件 CONDITION', icon: GitBranch, testId: 'palette-add-condition' },
                  { type: 'DELAY', label: '延迟 DELAY', icon: Clock, testId: 'palette-add-delay' },
                ] as const
              ).map((item) => {
                const Icon = item.icon;
                return (
                  <button
                    key={item.type}
                    type="button"
                    draggable
                    data-testid={item.testId}
                    onDragStart={(ev) => {
                      ev.dataTransfer.setData('application/ateng-workflow-node-type', item.type);
                      ev.dataTransfer.effectAllowed = 'move';
                    }}
                    onClick={() => addNodeAt(item.type)}
                    className="inline-flex h-7 cursor-grab items-center gap-1 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-panel)] px-2.5 text-xs font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--brand)] hover:text-[var(--brand)] active:cursor-grabbing"
                  >
                    <Plus className="size-3" aria-hidden="true" />
                    <Icon className="size-3.5" aria-hidden="true" />
                    {item.label}
                  </button>
                );
              })}
            </div>

            <div className="flex flex-wrap items-center gap-2 text-xs">
              <Badge tone={topology.valid ? 'ok' : topology.hasCycle ? 'danger' : 'warn'}>
                {topology.valid
                  ? `拓扑合法 · ${nodes.length} 节点 / ${edges.length} 边`
                  : topology.hasCycle
                    ? '检测到环路！'
                    : `待完善（${topology.errors.length} 项）`}
              </Badge>
            </div>
          </div>
        )}

        {/* 即时拓扑告警 / 预检反馈 / 提交错误 */}
        {!topology.valid && nodes.length > 0 && (
          <div
            role="alert"
            data-testid="workflow-topology-alert"
            className="flex items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
          >
            <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <ul className="list-disc space-y-0.5 pl-4">
              {topology.errors.map((err, i) => (
                <li key={i}>{err}</li>
              ))}
            </ul>
          </div>
        )}

        {validateInfo && (
          <div
            role="status"
            data-testid="workflow-validate-ok"
            className="flex items-center gap-2 rounded-lg border border-emerald-500/40 bg-emerald-500/10 px-3 py-2 text-xs text-emerald-700 dark:text-emerald-300"
          >
            <CheckCircle2 className="size-4 shrink-0" aria-hidden="true" />
            <span>{validateInfo}</span>
          </div>
        )}

        {formError && (
          <div
            role="alert"
            data-testid="workflow-editor-error"
            className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
          >
            <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>{formError}</span>
          </div>
        )}

        {/* 主画布 + 右侧节点属性检查器分栏 */}
        <div className="grid min-h-0 grid-cols-1 gap-3 lg:grid-cols-[minmax(0,1fr)_370px]">
          <div className={canvasExpanded ? 'min-h-0 h-[calc(100dvh-230px)]' : 'min-h-0 h-[400px] lg:h-[460px]'}>
            <Suspense
              fallback={
                <div className="flex h-full items-center justify-center rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] text-xs text-[var(--text-muted)]">
                  正在按需加载 DAG 可视化画布...
                </div>
              }
            >
              <LazyWorkflowDagCanvas
                mode={readOnly ? 'run' : 'edit'}
                nodes={nodes}
                edges={edges}
                selectedNodeId={selectedNodeId}
                cycleNodeIds={topology.cycleNodeIds}
                onSelectNode={setSelectedNodeId}
                onNodesPositionChange={readOnly ? undefined : handleNodesPositionChange}
                onRemoveNodes={readOnly ? undefined : handleDeleteNodes}
                onConnectEdge={readOnly ? undefined : handleConnectEdge}
                onRemoveEdges={readOnly ? undefined : handleRemoveEdges}
                onDropNewNode={readOnly ? undefined : addNodeAt}
                onAutoLayout={readOnly ? undefined : handleAutoLayout}
              />
            </Suspense>
          </div>

          <div
            className={
              canvasExpanded
                ? 'min-h-0 max-h-[calc(100dvh-230px)] overflow-y-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)]'
                : 'min-h-0 max-h-[460px] overflow-y-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)]'
            }
          >
            <WorkflowNodeInspector
              key={selectedNode?.id ?? 'none'}
              node={selectedNode}
              allNodes={nodes}
              allEdges={edges}
              definitions={definitionsQuery.data?.items ?? []}
              celEnabled={celEnabled}
              readOnly={readOnly}
              onUpdateNode={handleUpdateNode}
              onRenameNodeId={handleRenameNodeId}
              onDeleteNode={handleDeleteNode}
              onConnectEdge={handleConnectEdge}
              onDisconnectEdge={(from, to) => handleRemoveEdges([{ from, to }])}
            />
          </div>
        </div>
      </div>
    </Dialog>
  );
}
