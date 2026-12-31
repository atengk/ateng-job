/**
 * 工作流定义、运行态与节点 7 态视觉元数据（独立常量模块，供列表、抽屉与懒加载画布共享）。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import type {
  WorkflowFailurePolicy,
  WorkflowJoinPolicy,
  WorkflowNodeRunStatus,
  WorkflowNodeType,
  WorkflowRunStatus,
} from '../../api/types';
import type { BadgeTone } from '../ui/Badge';

export const WORKFLOW_RUN_STATUS_META: Record<
  WorkflowRunStatus,
  { label: string; tone: BadgeTone; dotClass: string }
> = {
  PENDING: { label: 'PENDING 待调度', tone: 'info', dotClass: 'bg-sky-400' },
  RUNNING: { label: 'RUNNING 运行中', tone: 'info', dotClass: 'bg-sky-500 animate-pulse' },
  SUCCEEDED: { label: 'SUCCEEDED 成功', tone: 'ok', dotClass: 'bg-emerald-500' },
  FAILED: { label: 'FAILED 失败', tone: 'danger', dotClass: 'bg-rose-500' },
  CANCELLED: { label: 'CANCELLED 已中止', tone: 'warn', dotClass: 'bg-amber-500' },
  DISCARDED: { label: 'DISCARDED 已丢弃', tone: 'neutral', dotClass: 'bg-slate-400' },
};

export const WORKFLOW_NODE_STATUS_META: Record<
  WorkflowNodeRunStatus,
  {
    label: string;
    shortLabel: string;
    tone: BadgeTone;
    borderClass: string;
    bgClass: string;
    dotClass: string;
  }
> = {
  PENDING: {
    label: 'PENDING 待推进',
    shortLabel: '待推进',
    tone: 'neutral',
    borderClass: 'border-slate-400/50 dark:border-slate-500/50',
    bgClass: 'bg-[var(--surface-panel)]',
    dotClass: 'bg-slate-400',
  },
  RUNNING: {
    label: 'RUNNING 运行中',
    shortLabel: '运行中',
    tone: 'info',
    borderClass: 'border-sky-500 shadow-[0_0_0_2px_rgba(14,165,233,0.18)]',
    bgClass: 'bg-sky-500/[0.08]',
    dotClass: 'bg-sky-500 animate-pulse',
  },
  WAITING_DELAY: {
    label: 'WAITING_DELAY 延迟等待',
    shortLabel: '延迟等待',
    tone: 'warn',
    borderClass: 'border-amber-500 shadow-[0_0_0_2px_rgba(245,158,11,0.18)]',
    bgClass: 'bg-amber-500/[0.08]',
    dotClass: 'bg-amber-500 animate-pulse',
  },
  SUCCEEDED: {
    label: 'SUCCEEDED 成功',
    shortLabel: '成功',
    tone: 'ok',
    borderClass: 'border-emerald-500/80',
    bgClass: 'bg-emerald-500/[0.08]',
    dotClass: 'bg-emerald-500',
  },
  FAILED: {
    label: 'FAILED 失败',
    shortLabel: '失败',
    tone: 'danger',
    borderClass: 'border-rose-500 shadow-[0_0_0_2px_rgba(244,63,94,0.2)]',
    bgClass: 'bg-rose-500/[0.10]',
    dotClass: 'bg-rose-500',
  },
  CANCELLED: {
    label: 'CANCELLED 已取消',
    shortLabel: '已取消',
    tone: 'warn',
    borderClass: 'border-amber-500/70',
    bgClass: 'bg-amber-500/[0.07]',
    dotClass: 'bg-amber-500',
  },
  SKIPPED: {
    label: 'SKIPPED 已跳过',
    shortLabel: '已跳过',
    tone: 'neutral',
    borderClass: 'border-dashed border-slate-400/60 dark:border-slate-600',
    bgClass: 'bg-[var(--surface-elevated)]/70 opacity-75',
    dotClass: 'bg-slate-400',
  },
};

export const WORKFLOW_NODE_TYPE_META: Record<
  WorkflowNodeType,
  { label: string; badgeText: string; accentClass: string }
> = {
  TASK: {
    label: '任务节点 (TASK)',
    badgeText: 'TASK',
    accentClass: 'text-sky-600 dark:text-sky-400 bg-sky-500/12 border-sky-500/30',
  },
  CONDITION: {
    label: '条件分支 (CONDITION)',
    badgeText: 'CONDITION',
    accentClass: 'text-violet-600 dark:text-violet-300 bg-violet-500/12 border-violet-500/30',
  },
  DELAY: {
    label: '延迟挂起 (DELAY)',
    badgeText: 'DELAY',
    accentClass: 'text-amber-600 dark:text-amber-300 bg-amber-500/12 border-amber-500/30',
  },
};

export const WORKFLOW_JOIN_POLICY_OPTIONS: Array<{
  value: WorkflowJoinPolicy;
  label: string;
  hint: string;
}> = [
  {
    value: 'ALL_SUCCESS',
    label: 'ALL_SUCCESS（全部上游成功）',
    hint: '任一上游 SKIPPED 则传播跳过，适合顺序与全并行汇聚',
  },
  {
    value: 'ALL_ACTIVE_SUCCESS',
    label: 'ALL_ACTIVE_SUCCESS（活跃分支全成功 · 菱形推荐）',
    hint: '至少 1 条条件分支成功且无失败/取消上游时即放行，根治菱形汇合死锁',
  },
  {
    value: 'ALL_DONE',
    label: 'ALL_DONE（全上游结束即触发）',
    hint: '无论成功、失败或跳过，所有上游收口后立即执行收尾节点',
  },
];

export const WORKFLOW_FAILURE_POLICY_OPTIONS: Array<{
  value: WorkflowFailurePolicy;
  label: string;
}> = [
  { value: 'FAIL_FAST', label: 'FAIL_FAST（快速止损，级联取消其余在途分支）' },
  { value: 'WAIT_ACTIVE', label: 'WAIT_ACTIVE（等待已启动无依赖分支跑完再收口失败）' },
];
