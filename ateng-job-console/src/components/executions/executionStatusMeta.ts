/**
 * JobExecution 6 态展示元数据（独立常量模块，消除 ExecutionDetailDrawer 与子面板循环依赖）。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import type { JobExecutionStatus } from '../../api/types';
import type { BadgeTone } from '../ui/Badge';

export const EXECUTION_STATUS_META: Record<JobExecutionStatus, { label: string; tone: BadgeTone }> = {
  PENDING: { label: 'PENDING 待执行', tone: 'info' },
  RUNNING: { label: 'RUNNING 运行中', tone: 'info' },
  SUCCEEDED: { label: 'SUCCEEDED 成功', tone: 'ok' },
  FAILED: { label: 'FAILED 失败', tone: 'danger' },
  CANCELLED: { label: 'CANCELLED 已取消', tone: 'warn' },
  DISCARDED: { label: 'DISCARDED 已丢弃', tone: 'neutral' },
};
