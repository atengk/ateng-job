/**
 * 零第三方依赖（无 dagre / lodash）纯 TypeScript 分层拓扑自动布局与 Kahn 无环校验算法。
 *
 * <p>核心流程：1) 校验节点 ID 唯一性、有向边合法性、CONDITION 分支出边一致性与 Kahn 拓扑无环性；
 * 2) 最长路径分层（Longest-Path Layering），天然将并行扇出置于同层、菱形汇合置于下游对齐层；
 * 3) 正/反向重心排序（Barycenter Ordering）减少交叉边；
 * 4) 按层垂直/水平对称居中排布坐标，支持 LR（从左到右，默认）与 TB（从上到下）。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import type { WorkflowDagEdgePayload, WorkflowDagNodePayload } from '../api/types';

export interface LayoutNodeInput {
  id: string;
}

export interface LayoutEdgeInput {
  from: string;
  to: string;
}

export interface LayoutOptions {
  direction?: 'LR' | 'TB';
  nodeWidth?: number;
  nodeHeight?: number;
  layerGap?: number;
  siblingGap?: number;
  paddingX?: number;
  paddingY?: number;
}

export interface TopologyCheckResult {
  valid: boolean;
  hasCycle: boolean;
  topologicalOrder: string[];
  cycleNodeIds: string[];
  errors: string[];
}

export interface AutoLayoutResult {
  positions: Record<string, { x: number; y: number }>;
  layerByNodeId: Record<string, number>;
  topology: TopologyCheckResult;
}

const DEFAULT_LAYOUT_OPTIONS: Required<LayoutOptions> = {
  direction: 'LR',
  nodeWidth: 224,
  nodeHeight: 96,
  layerGap: 92,
  siblingGap: 48,
  paddingX: 48,
  paddingY: 48,
};

/**
 * 基于 Kahn 拓扑排序对 DAG 执行本地即时无环、自环、重复边与 CONDITION 分支出边一致性预检。
 */
export function checkWorkflowTopology(
  nodes: ReadonlyArray<WorkflowDagNodePayload | LayoutNodeInput>,
  edges: ReadonlyArray<WorkflowDagEdgePayload | LayoutEdgeInput>,
): TopologyCheckResult {
  const errors: string[] = [];
  const nodeIds: string[] = [];
  const nodeSet = new Set<string>();
  const outgoing = new Map<string, Set<string>>();
  const inDegree = new Map<string, number>();

  for (const node of nodes) {
    const id = (node.id ?? '').trim();
    if (!id) {
      errors.push('存在空节点 ID');
      continue;
    }
    if (nodeSet.has(id)) {
      errors.push(`存在重复节点 ID：${id}`);
      continue;
    }
    nodeSet.add(id);
    nodeIds.push(id);
    outgoing.set(id, new Set());
    inDegree.set(id, 0);
  }

  if (nodeIds.length === 0) {
    errors.push('工作流 DAG 至少需要包含 1 个节点');
  }

  for (const edge of edges) {
    const from = (edge.from ?? '').trim();
    const to = (edge.to ?? '').trim();
    if (!from || !to) {
      errors.push('存在缺少起点或终点的有向边');
      continue;
    }
    if (!nodeSet.has(from) || !nodeSet.has(to)) {
      errors.push(`有向边引用了不存在的节点：${from} → ${to}`);
      continue;
    }
    if (from === to) {
      errors.push(`检测到节点自环：${from} → ${to}`);
      continue;
    }
    const targets = outgoing.get(from)!;
    if (targets.has(to)) {
      errors.push(`存在重复有向边：${from} → ${to}`);
      continue;
    }
    targets.add(to);
    inDegree.set(to, (inDegree.get(to) ?? 0) + 1);
  }

  // Kahn 拓扑排序检测直接或间接环路
  const remaining = new Map(inDegree);
  const queue: string[] = [];
  for (const id of nodeIds) {
    if ((remaining.get(id) ?? 0) === 0) {
      queue.push(id);
    }
  }
  const topologicalOrder: string[] = [];
  let head = 0;
  while (head < queue.length) {
    const current = queue[head++];
    topologicalOrder.push(current);
    for (const next of outgoing.get(current) ?? []) {
      const deg = (remaining.get(next) ?? 0) - 1;
      remaining.set(next, deg);
      if (deg === 0) {
        queue.push(next);
      }
    }
  }

  const cycleNodeIds = nodeIds.filter((id) => (remaining.get(id) ?? 0) > 0);
  const hasSelfLoop = edges.some((e) => {
    const from = (e.from ?? '').trim();
    const to = (e.to ?? '').trim();
    return Boolean(from) && from === to;
  });
  const hasCycle = cycleNodeIds.length > 0 || hasSelfLoop;
  if (cycleNodeIds.length > 0) {
    errors.push(`检测到 DAG 环路（请断开循环连线）：${cycleNodeIds.join(' → ')}`);
  }

  // 额外预检 CONDITION 节点的分支与出边双向一致性
  for (const rawNode of nodes) {
    const full = rawNode as WorkflowDagNodePayload;
    const nodeId = (full.id ?? '').trim();
    if (full.type !== 'CONDITION' || !nodeId) {
      continue;
    }
    const outTargets = outgoing.get(nodeId) ?? new Set<string>();
    const branches = full.branches ?? [];
    if (branches.length === 0) {
      errors.push(`CONDITION 节点 [${nodeId}] 至少需要配置 1 条条件分支`);
    }
    const bound = new Set<string>();
    for (const b of branches) {
      const targetId = (b.targetNodeId ?? '').trim();
      if (targetId) {
        bound.add(targetId);
        if (!outTargets.has(targetId)) {
          errors.push(`CONDITION 节点 [${nodeId}] 分支目标 [${targetId}] 缺少对应连线`);
        }
      }
    }
    const defaultTarget = (full.defaultTargetNodeId ?? '').trim();
    if (defaultTarget) {
      bound.add(defaultTarget);
      if (!outTargets.has(defaultTarget)) {
        errors.push(`CONDITION 节点 [${nodeId}] 默认分支目标 [${defaultTarget}] 缺少对应连线`);
      }
    }
    for (const t of outTargets) {
      if (!bound.has(t)) {
        errors.push(`CONDITION 节点 [${nodeId}] 的出边 → [${t}] 尚未绑定到任何条件分支或默认分支`);
      }
    }
  }

  return {
    valid: errors.length === 0,
    hasCycle,
    topologicalOrder,
    cycleNodeIds,
    errors,
  };
}

/**
 * 纯 TypeScript 分层拓扑自动布局：最长路径分层 + 双向重心降交叉 + 层内对称居中（支持菱形分支精准对齐）。
 */
export function autoLayoutWorkflowDag(
  nodes: ReadonlyArray<WorkflowDagNodePayload | LayoutNodeInput>,
  edges: ReadonlyArray<WorkflowDagEdgePayload | LayoutEdgeInput>,
  options: LayoutOptions = {},
): AutoLayoutResult {
  const cfg = { ...DEFAULT_LAYOUT_OPTIONS, ...options };
  const topology = checkWorkflowTopology(nodes, edges);

  const uniqueIds: string[] = [];
  const seen = new Set<string>();
  for (const n of nodes) {
    const id = (n.id ?? '').trim();
    if (id && !seen.has(id)) {
      seen.add(id);
      uniqueIds.push(id);
    }
  }

  if (uniqueIds.length === 0) {
    return { positions: {}, layerByNodeId: {}, topology };
  }

  // 1. 构造无环有效边集合（遇草稿环路时按顺序剥离回边，确保排版不崩溃）
  const orderIndex = new Map<string, number>();
  const orderedIds = [
    ...topology.topologicalOrder,
    ...uniqueIds.filter((id) => !topology.topologicalOrder.includes(id)),
  ];
  orderedIds.forEach((id, idx) => orderIndex.set(id, idx));

  const preds = new Map<string, string[]>();
  const succs = new Map<string, string[]>();
  for (const id of orderedIds) {
    preds.set(id, []);
    succs.set(id, []);
  }
  const edgeDedup = new Set<string>();
  for (const e of edges) {
    const from = (e.from ?? '').trim();
    const to = (e.to ?? '').trim();
    if (!from || !to || from === to || !seen.has(from) || !seen.has(to)) {
      continue;
    }
    const key = `${from}->${to}`;
    if (edgeDedup.has(key)) continue;
    if ((orderIndex.get(from) ?? 0) < (orderIndex.get(to) ?? 0)) {
      edgeDedup.add(key);
      succs.get(from)!.push(to);
      preds.get(to)!.push(from);
    }
  }

  // 2. 最长路径分层（Longest-Path Layering），确保菱形汇聚节点位于最深上游的下一层
  const layerByNodeId: Record<string, number> = {};
  for (const id of orderedIds) {
    const incoming = preds.get(id) ?? [];
    if (incoming.length === 0) {
      layerByNodeId[id] = 0;
    } else {
      let maxPredLayer = 0;
      for (const p of incoming) {
        maxPredLayer = Math.max(maxPredLayer, layerByNodeId[p] ?? 0);
      }
      layerByNodeId[id] = maxPredLayer + 1;
    }
  }

  // 3. 组织层级桶并执行正/反向重心排序（Barycenter Sweep）减少连线交叉
  const maxLayer = Math.max(0, ...Object.values(layerByNodeId));
  const layers: string[][] = Array.from({ length: maxLayer + 1 }, () => []);
  for (const id of orderedIds) {
    layers[layerByNodeId[id]].push(id);
  }

  const sortLayerByNeighbors = (layerIdx: number, neighborLayerIdx: number, neighborMap: Map<string, string[]>) => {
    const refPos = new Map<string, number>();
    layers[neighborLayerIdx].forEach((id, idx) => refPos.set(id, idx));
    const currentPos = new Map<string, number>();
    layers[layerIdx].forEach((id, idx) => currentPos.set(id, idx));
    layers[layerIdx].sort((a, b) => {
      const score = (id: string) => {
        const neighbors = (neighborMap.get(id) ?? []).filter((n) => refPos.has(n));
        if (neighbors.length === 0) {
          return currentPos.get(id) ?? 0;
        }
        return neighbors.reduce((sum, n) => sum + (refPos.get(n) ?? 0), 0) / neighbors.length;
      };
      const diff = score(a) - score(b);
      return diff !== 0 ? diff : (currentPos.get(a) ?? 0) - (currentPos.get(b) ?? 0);
    });
  };

  for (let pass = 0; pass < 2; pass++) {
    for (let l = 1; l <= maxLayer; l++) {
      sortLayerByNeighbors(l, l - 1, preds);
    }
    for (let l = maxLayer - 1; l >= 0; l--) {
      sortLayerByNeighbors(l, l + 1, succs);
    }
  }

  // 4. 对称居中坐标计算：单节点层与多节点层沿主轴中心对齐（菱形起终点精准共线）
  const maxBreadthCount = Math.max(1, ...layers.map((bucket) => bucket.length));
  const primaryStep = cfg.direction === 'LR' ? cfg.nodeWidth + cfg.layerGap : cfg.nodeHeight + cfg.layerGap;
  const crossStep = cfg.direction === 'LR' ? cfg.nodeHeight + cfg.siblingGap : cfg.nodeWidth + cfg.siblingGap;
  const maxSpan = (maxBreadthCount - 1) * crossStep;

  const positions: Record<string, { x: number; y: number }> = {};
  layers.forEach((bucket, layerIdx) => {
    const span = (bucket.length - 1) * crossStep;
    const crossOffset = (maxSpan - span) / 2;
    bucket.forEach((id, itemIdx) => {
      const primary = (cfg.direction === 'LR' ? cfg.paddingX : cfg.paddingY) + layerIdx * primaryStep;
      const cross = (cfg.direction === 'LR' ? cfg.paddingY : cfg.paddingX) + crossOffset + itemIdx * crossStep;
      positions[id] =
        cfg.direction === 'LR'
          ? { x: Math.round(primary), y: Math.round(cross) }
          : { x: Math.round(cross), y: Math.round(primary) };
    });
  });

  return { positions, layerByNodeId, topology };
}
