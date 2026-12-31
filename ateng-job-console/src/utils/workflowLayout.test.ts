/**
 * 分层拓扑自动布局与 Kahn 无环校验单元测试（覆盖顺序、并行扇出、菱形汇聚居中对齐、环路与条件出边校验）。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { describe, expect, it } from 'vitest';
import { autoLayoutWorkflowDag, checkWorkflowTopology } from './workflowLayout';

describe('workflowLayout 分层拓扑自动布局与无环校验', () => {
  it('顺序链 A → B → C 严格递增分层且保持同水平线对齐', () => {
    const result = autoLayoutWorkflowDag(
      [{ id: 'A' }, { id: 'B' }, { id: 'C' }],
      [
        { from: 'A', to: 'B' },
        { from: 'B', to: 'C' },
      ],
    );

    expect(result.topology.valid).toBe(true);
    expect(result.topology.hasCycle).toBe(false);
    expect(result.topology.topologicalOrder).toEqual(['A', 'B', 'C']);
    expect(result.layerByNodeId).toEqual({ A: 0, B: 1, C: 2 });
    expect(result.positions.A.x).toBeLessThan(result.positions.B.x);
    expect(result.positions.B.x).toBeLessThan(result.positions.C.x);
    expect(result.positions.A.y).toBe(result.positions.B.y);
    expect(result.positions.B.y).toBe(result.positions.C.y);
  });

  it('并行扇出与菱形汇聚 A → {B, C} → D 对称居中对齐（A 与 D 共中轴，B/C 分居上下）', () => {
    const result = autoLayoutWorkflowDag(
      [{ id: 'start' }, { id: 'branch_fast' }, { id: 'branch_slow' }, { id: 'join_end' }],
      [
        { from: 'start', to: 'branch_fast' },
        { from: 'start', to: 'branch_slow' },
        { from: 'branch_fast', to: 'join_end' },
        { from: 'branch_slow', to: 'join_end' },
      ],
      { direction: 'LR' },
    );

    expect(result.topology.valid).toBe(true);
    expect(result.layerByNodeId).toEqual({
      start: 0,
      branch_fast: 1,
      branch_slow: 1,
      join_end: 2,
    });
    expect(result.positions.start.y).toBe(result.positions.join_end.y);
    expect(result.positions.branch_fast.x).toBe(result.positions.branch_slow.x);
    expect(result.positions.branch_fast.y).toBeLessThan(result.positions.start.y);
    expect(result.positions.branch_slow.y).toBeGreaterThan(result.positions.start.y);
    // 距离中轴对称
    expect(result.positions.start.y - result.positions.branch_fast.y).toBe(
      result.positions.branch_slow.y - result.positions.start.y,
    );
  });

  it('跨层菱形汇聚使用最长路径分层避免汇聚节点提前排在中间层', () => {
    // A -> B -> C -> E，同时 A -> D -> E：E 应在 layer 3，不与 C 重叠
    const result = autoLayoutWorkflowDag(
      [{ id: 'A' }, { id: 'B' }, { id: 'C' }, { id: 'D' }, { id: 'E' }],
      [
        { from: 'A', to: 'B' },
        { from: 'B', to: 'C' },
        { from: 'C', to: 'E' },
        { from: 'A', to: 'D' },
        { from: 'D', to: 'E' },
      ],
    );

    expect(result.layerByNodeId.A).toBe(0);
    expect(result.layerByNodeId.B).toBe(1);
    expect(result.layerByNodeId.D).toBe(1);
    expect(result.layerByNodeId.C).toBe(2);
    expect(result.layerByNodeId.E).toBe(3);
    expect(result.positions.E.x).toBeGreaterThan(result.positions.C.x);
  });

  it('精准检测自环、直接/间接环路及 CONDITION 出边未绑定错误，且带环草稿仍可安全排版', () => {
    const cycleCheck = checkWorkflowTopology(
      [{ id: 'n1' }, { id: 'n2' }, { id: 'n3' }],
      [
        { from: 'n1', to: 'n2' },
        { from: 'n2', to: 'n3' },
        { from: 'n3', to: 'n1' },
      ],
    );
    expect(cycleCheck.valid).toBe(false);
    expect(cycleCheck.hasCycle).toBe(true);
    expect(cycleCheck.cycleNodeIds).toEqual(['n1', 'n2', 'n3']);

    // 即使草稿存在环路，自动排版仍应安全返回所有节点坐标而不崩溃
    const cycleLayout = autoLayoutWorkflowDag(
      [{ id: 'n1' }, { id: 'n2' }],
      [
        { from: 'n1', to: 'n2' },
        { from: 'n2', to: 'n1' },
      ],
    );
    expect(cycleLayout.topology.hasCycle).toBe(true);
    expect(Object.keys(cycleLayout.positions)).toEqual(['n1', 'n2']);

    // CONDITION 节点存在未绑定出边时被前置拦截
    const condCheck = checkWorkflowTopology(
      [
        {
          id: 'cond',
          type: 'CONDITION',
          branches: [{ name: 'ok', expressionType: 'RULE_TREE', expression: '{}', targetNodeId: 't1' }],
        },
        { id: 't1', type: 'TASK', definitionKey: 'job-a' },
        { id: 't2', type: 'TASK', definitionKey: 'job-b' },
      ],
      [
        { from: 'cond', to: 't1' },
        { from: 'cond', to: 't2' },
      ],
    );
    expect(condCheck.valid).toBe(false);
    expect(condCheck.errors.some((e) => e.includes('t2'))).toBe(true);
  });
});
