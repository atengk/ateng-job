/**
 * 按需懒加载的 @xyflow/react DAG 可视化画布（全仓库唯一导入 @xyflow/react 及其样式的模块）。
 *
 * <p>同时承载两种模式：
 * - edit 模式：支持拖拽添加 TASK / CONDITION / DELAY 节点、节点拖动、手柄连线（拦截自环与重复边）、
 *   选中节点/连线删除与一键拓扑自动排版；
 * - run 模式：按 WorkflowNodeRun 7 态实时着色、展示「复用快照」徽章与延迟等待倒计时，点击任意节点触发钻取。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import '@xyflow/react/dist/style.css';
import './workflow-canvas.css';

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Background,
  BackgroundVariant,
  Controls,
  Handle,
  MarkerType,
  MiniMap,
  Position,
  ReactFlow,
  ReactFlowProvider,
  useReactFlow,
  type Connection,
  type Edge,
  type Node,
  type NodeProps,
  type NodeTypes,
  type OnEdgesChange,
  type OnNodesChange,
} from '@xyflow/react';
import {
  Clock,
  Cog,
  GitBranch,
  History,
  Map as MapIcon,
  Maximize2,
  Sparkles,
} from 'lucide-react';
import type {
  WorkflowDagEdgePayload,
  WorkflowDagNodePayload,
  WorkflowNodeRunResponse,
  WorkflowNodeType,
} from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import { formatDurationMs, formatFutureCountdown } from '../../utils/format';
import { autoLayoutWorkflowDag } from '../../utils/workflowLayout';
import { cn } from '../ui/cn';
import {
  WORKFLOW_NODE_STATUS_META,
  WORKFLOW_NODE_TYPE_META,
} from './workflowStatusMeta';

// ===== 自定义节点数据结构与渲染器 =====

interface DagFlowNodeData extends Record<string, unknown> {
  dagNode: WorkflowDagNodePayload;
  nodeRun?: WorkflowNodeRunResponse;
  isCycle?: boolean;
  isRunMode: boolean;
}

type DagFlowNode = Node<DagFlowNodeData, 'workflowNode'>;

function WorkflowCustomNode({ data, selected }: NodeProps<DagFlowNode>) {
  const { dagNode, nodeRun, isCycle, isRunMode } = data;
  const nodeType: WorkflowNodeType = dagNode.type ?? 'TASK';
  const typeMeta = WORKFLOW_NODE_TYPE_META[nodeType];
  const runMeta = nodeRun?.status ? WORKFLOW_NODE_STATUS_META[nodeRun.status] : undefined;

  const TypeIcon = nodeType === 'CONDITION' ? GitBranch : nodeType === 'DELAY' ? Clock : Cog;

  const delayCountdown =
    isRunMode && nodeRun?.status === 'WAITING_DELAY' && nodeRun.resumeAt
      ? formatFutureCountdown(nodeRun.resumeAt)
      : null;

  const subtitle =
    nodeType === 'TASK'
      ? dagNode.definitionKey || '未绑定 JobDefinition'
      : nodeType === 'CONDITION'
        ? `${dagNode.branches?.length ?? 0} 条条件分支${dagNode.defaultTargetNodeId ? ' + 默认' : ''}`
        : delayCountdown
          ? `挂起等待 · 预计 ${delayCountdown}`
          : `延迟 ${formatDurationMs(dagNode.delayMs ?? 0)}`;

  return (
    <div
      data-testid={`workflow-node-${dagNode.id}`}
      data-node-status={nodeRun?.status ?? 'DRAFT'}
      className={cn(
        'w-[224px] rounded-xl border px-3 py-2.5 text-left transition-all shadow-xs',
        isRunMode && runMeta
          ? cn(runMeta.borderClass, runMeta.bgClass)
          : isCycle
            ? 'border-rose-500 bg-rose-500/[0.08] ring-2 ring-rose-500/30'
            : selected
              ? 'border-[var(--brand)] bg-[var(--surface-panel)] ring-2 ring-[var(--brand-soft)]'
              : 'border-[var(--border-strong)] bg-[var(--surface-panel)] hover:border-[var(--brand)]/60',
      )}
    >
      <Handle type="target" position={Position.Left} aria-label={`节点 ${dagNode.id} 输入连线点`} />

      <div className="flex items-center justify-between gap-1.5">
        <span
          className={cn(
            'inline-flex items-center gap-1 rounded border px-1.5 py-0.5 font-mono-tabular text-[10px] font-semibold',
            typeMeta.accentClass,
          )}
        >
          <TypeIcon className="size-3" aria-hidden="true" />
          {typeMeta.badgeText}
        </span>

        <div className="flex items-center gap-1">
          {isRunMode && nodeRun?.reusedFromExecutionId && (
            <span
              data-testid={`workflow-node-reused-${dagNode.id}`}
              className="inline-flex items-center gap-0.5 rounded border border-violet-500/35 bg-violet-500/12 px-1.5 py-0.5 text-[10px] font-semibold text-violet-700 dark:text-violet-300"
            >
              <History className="size-2.5" aria-hidden="true" />
              复用快照
            </span>
          )}
          {isRunMode && runMeta && (
            <span className="inline-flex items-center gap-1 rounded bg-[var(--surface-elevated)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--text-primary)]">
              <span className={cn('size-1.5 rounded-full', runMeta.dotClass)} aria-hidden="true" />
              {runMeta.shortLabel}
            </span>
          )}
        </div>
      </div>

      <p
        title={dagNode.name ?? dagNode.id}
        className="mt-1.5 truncate text-xs font-semibold text-[var(--text-primary)]"
      >
        {dagNode.name || dagNode.id}
      </p>
      <p
        title={subtitle}
        className="mt-0.5 truncate font-mono-tabular text-[11px] text-[var(--text-secondary)]"
      >
        {subtitle}
      </p>

      <div className="mt-1.5 flex items-center justify-between gap-1 text-[10px] font-mono-tabular text-[var(--text-muted)]">
        <span className="truncate">#{dagNode.id}</span>
        {dagNode.joinPolicy && dagNode.joinPolicy !== 'ALL_SUCCESS' && (
          <span className="shrink-0 rounded bg-[var(--surface-elevated)] px-1 py-0.5 text-[9px]">
            {dagNode.joinPolicy === 'ALL_ACTIVE_SUCCESS' ? '菱形汇合' : 'ALL_DONE'}
          </span>
        )}
      </div>

      <Handle type="source" position={Position.Right} aria-label={`节点 ${dagNode.id} 输出连线点`} />
    </div>
  );
}

const NODE_TYPES: NodeTypes = {
  workflowNode: WorkflowCustomNode,
};

// 编辑模式画布受右侧属性面板挤压相对较窄，适度放大四周留白（涵盖左右 Handle 突出宽度与顶部工具条），
// 防止 5 节点以上菱形拓扑在初始适配时左右边框贴边；同时限制 maxZoom 避免少量节点过度放大。
const EDIT_FIT_VIEW_PADDING = 0.16;
const RUN_FIT_VIEW_PADDING = 0.14;
const FIT_VIEW_MAX_ZOOM = 1.05;

// ===== 画布组件对外 Props 与内部实现 =====

export interface WorkflowDagCanvasProps {
  mode: 'edit' | 'run';
  nodes: WorkflowDagNodePayload[];
  edges: WorkflowDagEdgePayload[];
  nodeRuns?: WorkflowNodeRunResponse[];
  selectedNodeId?: string | null;
  cycleNodeIds?: string[];
  onSelectNode?: (nodeId: string | null) => void;
  onNodesPositionChange?: (positions: Record<string, { x: number; y: number }>) => void;
  onRemoveNodes?: (nodeIds: string[]) => void;
  onConnectEdge?: (from: string, to: string) => void;
  onRemoveEdges?: (edges: Array<{ from: string; to: string }>) => void;
  onDropNewNode?: (nodeType: WorkflowNodeType, position: { x: number; y: number }) => void;
  onAutoLayout?: () => void;
  className?: string;
}

function WorkflowDagCanvasInner({
  mode,
  nodes,
  edges,
  nodeRuns,
  selectedNodeId,
  cycleNodeIds = [],
  onSelectNode,
  onNodesPositionChange,
  onRemoveNodes,
  onConnectEdge,
  onRemoveEdges,
  onDropNewNode,
  onAutoLayout,
  className,
}: WorkflowDagCanvasProps) {
  const { effectiveTheme } = useConsole();
  const { screenToFlowPosition, fitView } = useReactFlow();
  const wrapperRef = useRef<HTMLDivElement>(null);
  const lastFittedSigRef = useRef<string | null>(null);
  const fitRafRef = useRef<number | null>(null);
  const [measuredMap, setMeasuredMap] = useState<Record<string, { width?: number; height?: number }>>({});
  const [selectedEdgeIds, setSelectedEdgeIds] = useState<Set<string>>(() => new Set());
  // 小地图默认折叠，避免在运行追踪与窄视口下遮挡右下角节点与连线，可一键按需展开
  const [showMiniMap, setShowMiniMap] = useState(false);
  const fitViewPadding = mode === 'edit' ? EDIT_FIT_VIEW_PADDING : RUN_FIT_VIEW_PADDING;

  const cycleSet = useMemo(() => new Set(cycleNodeIds), [cycleNodeIds]);
  const nodeRunMap = useMemo(() => {
    const map = new Map<string, WorkflowNodeRunResponse>();
    for (const nr of nodeRuns ?? []) {
      if (nr.nodeId) {
        map.set(nr.nodeId, nr);
      }
    }
    return map;
  }, [nodeRuns]);

  // 缺省坐标时实时使用纯 TS 分层自动布局补齐（保证旧快照或无坐标 DAG 依然美观可读）
  const fallbackPositions = useMemo(() => {
    const missingAny = nodes.some(
      (n) => !n.position || typeof n.position.x !== 'number' || typeof n.position.y !== 'number',
    );
    if (!missingAny) {
      return {};
    }
    return autoLayoutWorkflowDag(nodes, edges).positions;
  }, [nodes, edges]);

  const flowNodes: DagFlowNode[] = useMemo(
    () =>
      nodes
        .filter((n): n is WorkflowDagNodePayload & { id: string } => Boolean(n.id))
        .map((n) => {
          const pos =
            n.position && typeof n.position.x === 'number' && typeof n.position.y === 'number'
              ? { x: n.position.x, y: n.position.y }
              : fallbackPositions[n.id] ?? { x: 48, y: 48 };
          return {
            id: n.id,
            type: 'workflowNode',
            position: pos,
            measured: measuredMap[n.id],
            selected: selectedNodeId === n.id,
            draggable: mode === 'edit',
            data: {
              dagNode: n,
              nodeRun: nodeRunMap.get(n.id),
              isCycle: cycleSet.has(n.id),
              isRunMode: mode === 'run',
            },
          };
        }),
    [nodes, fallbackPositions, measuredMap, selectedNodeId, mode, nodeRunMap, cycleSet],
  );

  // 为 CONDITION 出边标注分支名称或「默认」标签
  const conditionEdgeLabelMap = useMemo(() => {
    const map = new Map<string, string>();
    for (const n of nodes) {
      if (n.type !== 'CONDITION' || !n.id) continue;
      for (const [idx, b] of (n.branches ?? []).entries()) {
        if (b.targetNodeId) {
          map.set(`${n.id}->${b.targetNodeId}`, b.name?.trim() || `分支 #${idx + 1}`);
        }
      }
      if (n.defaultTargetNodeId) {
        const key = `${n.id}->${n.defaultTargetNodeId}`;
        if (!map.has(key)) {
          map.set(key, '默认');
        }
      }
    }
    return map;
  }, [nodes]);

  const flowEdges: Edge[] = useMemo(
    () =>
      edges
        .filter((e): e is { from: string; to: string } => Boolean(e.from && e.to))
        .map((e) => {
          const edgeKey = `${e.from}->${e.to}`;
          const targetRun = nodeRunMap.get(e.to);
          const sourceRun = nodeRunMap.get(e.from);
          const isAnimated = mode === 'run' && targetRun?.status === 'RUNNING';
          const strokeColor =
            mode === 'run'
              ? targetRun?.status === 'SKIPPED'
                ? 'var(--text-muted)'
                : sourceRun?.status === 'SUCCEEDED' &&
                    (targetRun?.status === 'SUCCEEDED' || targetRun?.status === 'RUNNING')
                  ? 'var(--status-ok)'
                  : targetRun?.status === 'FAILED'
                    ? 'var(--status-danger)'
                    : 'var(--border-strong)'
              : cycleSet.has(e.from) && cycleSet.has(e.to)
                ? 'var(--status-danger)'
                : 'var(--border-strong)';

          return {
            id: edgeKey,
            source: e.from,
            target: e.to,
            label: conditionEdgeLabelMap.get(edgeKey),
            animated: isAnimated,
            selectable: mode === 'edit',
            selected: mode === 'edit' && selectedEdgeIds.has(edgeKey),
            markerEnd: {
              type: MarkerType.ArrowClosed,
              width: 16,
              height: 16,
              color: strokeColor,
            },
            style: {
              stroke: strokeColor,
              strokeWidth: 2,
              strokeDasharray: mode === 'run' && targetRun?.status === 'SKIPPED' ? '5 4' : undefined,
            },
          };
        }),
    [edges, mode, nodeRunMap, cycleSet, conditionEdgeLabelMap, selectedEdgeIds],
  );

  const topologyFitSig = useMemo(
    () => `${flowNodes.map((n) => n.id).join('|')}::${flowEdges.length}`,
    [flowNodes, flowEdges.length],
  );
  const allNodesMeasured =
    flowNodes.length > 0 && flowNodes.every((n) => Boolean(measuredMap[n.id]?.width));

  useEffect(() => {
    if (flowNodes.length === 0) {
      lastFittedSigRef.current = null;
      return;
    }
    // 优先等全部节点完成真实 DOM 尺寸测量后再 fitView，避免按未测量宽度误算缩放导致两端裁剪
    const fitKey = `${topologyFitSig}:${allNodesMeasured ? 'm' : 'i'}`;
    if (lastFittedSigRef.current === fitKey) {
      return;
    }
    if (!allNodesMeasured && lastFittedSigRef.current === `${topologyFitSig}:m`) {
      return;
    }
    lastFittedSigRef.current = fitKey;
    if (fitRafRef.current !== null) {
      window.cancelAnimationFrame(fitRafRef.current);
    }
    fitRafRef.current = window.requestAnimationFrame(() => {
      fitRafRef.current = null;
      void fitView({ padding: fitViewPadding, maxZoom: FIT_VIEW_MAX_ZOOM, duration: allNodesMeasured ? 180 : 0 });
    });
    return () => {
      if (fitRafRef.current !== null) {
        window.cancelAnimationFrame(fitRafRef.current);
        fitRafRef.current = null;
      }
    };
  }, [flowNodes.length, topologyFitSig, allNodesMeasured, fitView, fitViewPadding]);

  // 监听画布容器尺寸变化（例如上方预检提示条展开或视口缩放），自动平滑重新居中适配
  useEffect(() => {
    const el = wrapperRef.current;
    if (!el || typeof ResizeObserver === 'undefined') {
      return;
    }
    let lastW = el.clientWidth;
    let lastH = el.clientHeight;
    let timer: number | null = null;
    const observer = new ResizeObserver((entries) => {
      const rect = entries[0]?.contentRect;
      if (!rect) return;
      const nextW = Math.round(rect.width);
      const nextH = Math.round(rect.height);
      if (Math.abs(nextW - lastW) < 4 && Math.abs(nextH - lastH) < 4) {
        return;
      }
      lastW = nextW;
      lastH = nextH;
      if (timer !== null) {
        window.clearTimeout(timer);
      }
      timer = window.setTimeout(() => {
        void fitView({ padding: fitViewPadding, maxZoom: FIT_VIEW_MAX_ZOOM, duration: 150 });
      }, 80);
    });
    observer.observe(el);
    return () => {
      observer.disconnect();
      if (timer !== null) {
        window.clearTimeout(timer);
      }
    };
  }, [fitView, fitViewPadding]);

  const handleNodesChange: OnNodesChange<DagFlowNode> = useCallback(
    (changes) => {
      // 保留 @xyflow/react v13 测量到的真实节点宽高，避免受控重建丢失句柄与边锚点
      const dimChanges = changes.getByType('dimensions');
      if (dimChanges.length > 0) {
        setMeasuredMap((prev) => {
          let next: Record<string, { width?: number; height?: number }> | null = null;
          for (const ch of dimChanges) {
            if (!ch.dimensions) continue;
            const cur = prev[ch.id];
            if (cur?.width === ch.dimensions.width && cur?.height === ch.dimensions.height) {
              continue;
            }
            if (!next) next = { ...prev };
            next[ch.id] = { width: ch.dimensions.width, height: ch.dimensions.height };
          }
          return next ?? prev;
        });
      }

      if (mode !== 'edit') return;

      const removedNodeIds = changes.getByType('remove').map((ch) => ch.id);
      if (removedNodeIds.length > 0 && onRemoveNodes) {
        onRemoveNodes(removedNodeIds);
      }

      if (!onNodesPositionChange) return;
      const moved: Record<string, { x: number; y: number }> = {};
      let hasMoved = false;
      for (const ch of changes.getByType('position')) {
        if (ch.position) {
          moved[ch.id] = { x: Math.round(ch.position.x), y: Math.round(ch.position.y) };
          hasMoved = true;
        }
      }
      if (hasMoved) {
        onNodesPositionChange(moved);
      }
    },
    [mode, onNodesPositionChange, onRemoveNodes],
  );

  const handleEdgesChange: OnEdgesChange<Edge> = useCallback(
    (changes) => {
      if (mode !== 'edit') return;
      const selectChanges = changes.getByType('select');
      if (selectChanges.length > 0) {
        setSelectedEdgeIds((prev) => {
          const next = new Set(prev);
          for (const ch of selectChanges) {
            if (ch.selected) {
              next.add(ch.id);
            } else {
              next.delete(ch.id);
            }
          }
          return next;
        });
      }

      if (!onRemoveEdges) return;
      const removed: Array<{ from: string; to: string }> = [];
      for (const ch of changes.getByType('remove')) {
        const [from, to] = ch.id.split('->');
        if (from && to) {
          removed.push({ from, to });
        }
      }
      if (removed.length > 0) {
        onRemoveEdges(removed);
      }
    },
    [mode, onRemoveEdges],
  );

  const handleConnect = useCallback(
    (conn: Connection) => {
      if (mode !== 'edit' || !onConnectEdge) return;
      if (!conn.source || !conn.target || conn.source === conn.target) {
        return;
      }
      onConnectEdge(conn.source, conn.target);
    },
    [mode, onConnectEdge],
  );

  const handleDragOver = useCallback((event: React.DragEvent) => {
    if (mode !== 'edit') return;
    event.preventDefault();
    event.dataTransfer.dropEffect = 'move';
  }, [mode]);

  const handleDrop = useCallback(
    (event: React.DragEvent) => {
      if (mode !== 'edit' || !onDropNewNode) return;
      event.preventDefault();
      const rawType = event.dataTransfer.getData('application/ateng-workflow-node-type');
      if (rawType !== 'TASK' && rawType !== 'CONDITION' && rawType !== 'DELAY') {
        return;
      }
      const pos = screenToFlowPosition({ x: event.clientX, y: event.clientY });
      onDropNewNode(rawType, { x: Math.round(pos.x), y: Math.round(pos.y) });
    },
    [mode, onDropNewNode, screenToFlowPosition],
  );

  return (
    <div
      ref={wrapperRef}
      data-testid="workflow-dag-canvas"
      onDragOver={handleDragOver}
      onDrop={handleDrop}
      className={cn(
        'relative h-full min-h-[300px] w-full overflow-hidden rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)]',
        className,
      )}
    >
      {/* 画布右上角悬浮工具胶囊（自动排版 + 适应视口 + 小地图开关） */}
      <div className="pointer-events-auto absolute right-3 top-3 z-10 flex items-center gap-1.5">
        {mode === 'edit' && onAutoLayout && (
          <button
            type="button"
            data-testid="workflow-auto-layout-btn"
            onClick={() => {
              onAutoLayout();
              if (fitRafRef.current !== null) {
                window.cancelAnimationFrame(fitRafRef.current);
              }
              fitRafRef.current = window.requestAnimationFrame(() => {
                fitRafRef.current = window.requestAnimationFrame(() => {
                  fitRafRef.current = null;
                  void fitView({ padding: fitViewPadding, maxZoom: FIT_VIEW_MAX_ZOOM, duration: 220 });
                });
              });
            }}
            className="inline-flex h-8 cursor-pointer items-center gap-1.5 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-panel)]/95 px-2.5 text-xs font-medium text-[var(--text-primary)] shadow-xs backdrop-blur-sm transition-colors hover:bg-[var(--surface-hover)] focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
          >
            <Sparkles className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
            自动排版
          </button>
        )}
        <button
          type="button"
          aria-label="适应画布视口"
          title="适应画布视口"
          onClick={() => {
            if (fitRafRef.current !== null) {
              window.cancelAnimationFrame(fitRafRef.current);
              fitRafRef.current = null;
            }
            void fitView({ padding: fitViewPadding, maxZoom: FIT_VIEW_MAX_ZOOM, duration: 200 });
          }}
          className="inline-flex h-8 cursor-pointer items-center gap-1 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-panel)]/95 px-2 text-xs font-medium text-[var(--text-secondary)] shadow-xs backdrop-blur-sm transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
        >
          <Maximize2 className="size-3.5" aria-hidden="true" />
          居中
        </button>
        <button
          type="button"
          data-testid="workflow-minimap-toggle"
          aria-pressed={showMiniMap}
          aria-label={showMiniMap ? '隐藏缩略小地图' : '显示缩略小地图'}
          title={showMiniMap ? '隐藏缩略小地图' : '显示缩略小地图'}
          onClick={() => setShowMiniMap((prev) => !prev)}
          className={cn(
            'inline-flex h-8 cursor-pointer items-center gap-1 rounded-lg border px-2 text-xs font-medium shadow-xs backdrop-blur-sm transition-colors focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
            showMiniMap
              ? 'border-[var(--brand)]/45 bg-[var(--brand-soft)] text-[var(--brand)]'
              : 'border-[var(--border-strong)] bg-[var(--surface-panel)]/95 text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)]',
          )}
        >
          <MapIcon className="size-3.5" aria-hidden="true" />
          小地图
        </button>
      </div>

      <ReactFlow
        className={cn('ateng-workflow-flow', effectiveTheme === 'dark' ? 'dark' : 'light')}
        nodes={flowNodes}
        edges={flowEdges}
        nodeTypes={NODE_TYPES}
        onNodesChange={handleNodesChange}
        onEdgesChange={handleEdgesChange}
        onConnect={handleConnect}
        onNodeClick={(_ev, node) => onSelectNode?.(node.id)}
        onPaneClick={() => onSelectNode?.(null)}
        nodesDraggable={mode === 'edit'}
        nodesConnectable={mode === 'edit'}
        elementsSelectable
        elevateEdgesOnSelect={false}
        deleteKeyCode={mode === 'edit' ? ['Backspace', 'Delete'] : null}
        minZoom={0.2}
        maxZoom={1.8}
        fitView
        fitViewOptions={{ padding: fitViewPadding, maxZoom: FIT_VIEW_MAX_ZOOM }}
        proOptions={{ hideAttribution: true }}
      >
        <Background
          variant={BackgroundVariant.Dots}
          gap={18}
          size={1.2}
          color={effectiveTheme === 'dark' ? 'rgba(148,163,184,0.22)' : 'rgba(100,116,139,0.28)'}
        />
        <Controls showInteractive={false} />
        {showMiniMap && (
          <MiniMap
            pannable
            zoomable
            nodeStrokeWidth={2}
            style={{ width: 144, height: 90 }}
            nodeColor={(n) => {
              const st = (n.data as DagFlowNodeData | undefined)?.nodeRun?.status;
              if (st === 'SUCCEEDED') return '#10b981';
              if (st === 'FAILED') return '#f43f5e';
              if (st === 'RUNNING') return '#0ea5e9';
              if (st === 'WAITING_DELAY' || st === 'CANCELLED') return '#f59e0b';
              return effectiveTheme === 'dark' ? '#475569' : '#cbd5e1';
            }}
          />
        )}
      </ReactFlow>
    </div>
  );
}

export default function WorkflowDagCanvas(props: WorkflowDagCanvasProps) {
  return (
    <ReactFlowProvider>
      <WorkflowDagCanvasInner {...props} />
    </ReactFlowProvider>
  );
}
