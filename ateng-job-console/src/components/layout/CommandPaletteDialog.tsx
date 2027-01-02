/**
 * Cmd/Ctrl + K 全局快速跳转面板：跨页秒搜任务定义、工作流、集群节点或直接粘贴执行 ID 直达详情。
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import { Dialog as BaseDialog } from '@base-ui/react/dialog';
import {
  Activity,
  CalendarClock,
  CalendarOff,
  CornerDownLeft,
  Layers3,
  Loader2,
  Search,
  Server,
  Workflow,
  X,
} from 'lucide-react';
import { adminApi } from '../../api/client';
import { JOB_PERMISSIONS } from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import { useDebouncedValue } from '../../hooks/useDebouncedValue';
import { cn } from '../ui/cn';

export interface CommandPaletteDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}

interface PaletteItem {
  id: string;
  group: string;
  title: string;
  subtitle?: string;
  icon: typeof Search;
  to: string;
}

const UUID_OR_ID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function CommandPaletteDialog({ open, onOpenChange }: CommandPaletteDialogProps) {
  const navigate = useNavigate();
  const { hasPermission, globalWorkerGroup } = useConsole();
  const canRead = hasPermission(JOB_PERMISSIONS.READ);

  const [query, setQuery] = useState('');
  const debouncedQuery = useDebouncedValue(query.trim(), 180);
  const [activeIndex, setActiveIndex] = useState(0);
  const inputRef = useRef<HTMLInputElement>(null);
  const optionRefs = useRef<Array<HTMLButtonElement | null>>([]);
  const listId = useId();

  useEffect(() => {
    if (open) {
      setQuery('');
      setActiveIndex(0);
    }
  }, [open]);

  const defsQuery = useQuery({
    queryKey: ['palette-definitions', debouncedQuery, globalWorkerGroup],
    queryFn: () =>
      adminApi.listDefinitions({
        keyword: debouncedQuery || undefined,
        workerGroup: globalWorkerGroup || undefined,
        page: 1,
        size: 8,
      }),
    enabled: open && canRead,
    staleTime: 10_000,
  });

  const workflowsQuery = useQuery({
    queryKey: ['palette-workflows', debouncedQuery],
    queryFn: () =>
      adminApi.listWorkflows({
        keyword: debouncedQuery || undefined,
        page: 1,
        size: 5,
      }),
    enabled: open && canRead,
    staleTime: 10_000,
  });

  const nodesQuery = useQuery({
    queryKey: ['palette-nodes', globalWorkerGroup],
    queryFn: () =>
      adminApi.listNodes({
        workerGroup: globalWorkerGroup || undefined,
        page: 1,
        size: 50,
      }),
    enabled: open && canRead,
    staleTime: 10_000,
  });

  const items = useMemo<PaletteItem[]>(() => {
    const result: PaletteItem[] = [];
    const q = query.trim();
    const qLower = q.toLowerCase();

    // 1. 识别粘贴的执行 ID，提供一键直达执行详情/日志
    if (q.length >= 8 && (UUID_OR_ID_PATTERN.test(q) || (!q.includes(' ') && q.length >= 16))) {
      result.push({
        id: `exec-direct-${q}`,
        group: '直达执行实例',
        title: `打开执行详情：${q}`,
        subtitle: '直接定位至执行历史抽屉查看上下文与日志',
        icon: Layers3,
        to: `/executions?executionId=${encodeURIComponent(q)}`,
      });
    }

    // 2. 任务定义匹配
    for (const def of defsQuery.data?.items ?? []) {
      if (!def.definitionKey) continue;
      result.push({
        id: `def-${def.definitionKey}`,
        group: '任务定义',
        title: def.displayName || def.definitionKey,
        subtitle: `${def.definitionKey} · 组 ${def.workerGroup ?? 'default'} · ${def.handlerName ?? ''}`,
        icon: CalendarClock,
        to: `/definitions?inspect=${encodeURIComponent(def.definitionKey)}`,
      });
    }

    // 3. 工作流匹配
    for (const wf of workflowsQuery.data?.items ?? []) {
      if (!wf.workflowKey) continue;
      result.push({
        id: `wf-${wf.workflowKey}`,
        group: '工作流编排',
        title: wf.displayName || wf.workflowKey,
        subtitle: `${wf.workflowKey} · ${wf.triggerType ?? 'MANUAL'}`,
        icon: Workflow,
        to: `/workflows?tab=runs&workflowKey=${encodeURIComponent(wf.workflowKey)}`,
      });
    }

    // 4. 集群节点匹配
    const matchedNodes = (nodesQuery.data?.items ?? [])
      .filter((n) => {
        if (!qLower) return n.status === 'ONLINE';
        return (
          (n.nodeId ?? '').toLowerCase().includes(qLower) ||
          (n.hostName ?? '').toLowerCase().includes(qLower) ||
          (n.workerGroup ?? '').toLowerCase().includes(qLower) ||
          (n.registeredHandlers ?? []).some((h) => h.toLowerCase().includes(qLower))
        );
      })
      .slice(0, 6);
    for (const node of matchedNodes) {
      if (!node.nodeId) continue;
      result.push({
        id: `node-${node.nodeId}`,
        group: '集群节点',
        title: node.nodeId,
        subtitle: `${node.status ?? 'UNKNOWN'} · 组 ${node.workerGroup ?? 'default'} · ${node.hostName ?? '—'}`,
        icon: Server,
        to: `/nodes?nodeId=${encodeURIComponent(node.nodeId)}`,
      });
    }

    // 5. 常用页面快捷导航（无输入或关键词匹配页面名时展示）
    const quickNavs: PaletteItem[] = [
      { id: 'nav-overview', group: '快速导航', title: '运行大盘', subtitle: '查看全局吞吐与待处理异常', icon: Activity, to: '/overview' },
      { id: 'nav-definitions', group: '快速导航', title: '任务定义', subtitle: '管理调度配置与手动触发', icon: CalendarClock, to: '/definitions' },
      { id: 'nav-executions', group: '快速导航', title: '执行历史', subtitle: '按任务、节点或时间窗检索执行日志', icon: Layers3, to: '/executions' },
      { id: 'nav-nodes', group: '快速导航', title: '集群节点', subtitle: '查看在线节点、槽位负载与离线清理', icon: Server, to: '/nodes' },
      { id: 'nav-workflows', group: '快速导航', title: '工作流编排', subtitle: 'DAG 可视化编排与断点续跑', icon: Workflow, to: '/workflows' },
      { id: 'nav-calendars', group: '快速导航', title: '排除日历', subtitle: '管理节假日与维护窗口', icon: CalendarOff, to: '/calendars' },
    ];
    for (const nav of quickNavs) {
      if (!qLower || nav.title.toLowerCase().includes(qLower) || (nav.subtitle ?? '').toLowerCase().includes(qLower)) {
        result.push(nav);
      }
    }

    return result;
  }, [defsQuery.data, nodesQuery.data, query, workflowsQuery.data]);

  useEffect(() => {
    setActiveIndex(0);
  }, [items.length, debouncedQuery]);

  // 键盘上下切换高亮项时自动滚入可视区域，避免长列表越界不可见
  useEffect(() => {
    if (!open) return;
    optionRefs.current[activeIndex]?.scrollIntoView?.({ block: 'nearest' });
  }, [open, activeIndex]);

  const isSearching =
    open &&
    canRead &&
    (query.trim() !== debouncedQuery ||
      defsQuery.isFetching ||
      workflowsQuery.isFetching ||
      nodesQuery.isFetching);
  const activeOptionId = items[activeIndex] ? `${listId}-opt-${activeIndex}` : undefined;

  const selectItem = (item: PaletteItem) => {
    onOpenChange(false);
    navigate(item.to);
  };

  return (
    <BaseDialog.Root open={open} onOpenChange={onOpenChange}>
      <BaseDialog.Portal>
        <BaseDialog.Backdrop className="console-dialog-backdrop fixed inset-0 z-[65] bg-slate-950/50" />
        <BaseDialog.Viewport className="pointer-events-none fixed inset-0 z-[70] flex items-start justify-center px-4 pt-[12vh]">
          <BaseDialog.Popup
            aria-label="全局快速跳转"
            initialFocus={inputRef}
            className="console-dialog-surface console-command-surface pointer-events-auto w-full max-w-xl overflow-hidden rounded-2xl border border-[var(--border-strong)] bg-[var(--surface-panel)] text-[var(--text-primary)] focus:outline-none"
          >
            <div className="flex items-center gap-2.5 border-b border-[var(--border-subtle)] px-4 py-3">
              {isSearching ? (
                <Loader2 className="size-4 shrink-0 animate-spin text-[var(--brand)]" aria-hidden="true" />
              ) : (
                <Search className="size-4 shrink-0 text-[var(--brand)]" aria-hidden="true" />
              )}
              <input
                ref={inputRef}
                type="text"
                role="combobox"
                aria-expanded={open}
                aria-controls={listId}
                aria-activedescendant={activeOptionId}
                aria-autocomplete="list"
                value={query}
                onChange={(e) => setQuery(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Escape') {
                    e.preventDefault();
                    onOpenChange(false);
                  } else if (e.key === 'ArrowDown') {
                    e.preventDefault();
                    setActiveIndex((prev) => (items.length > 0 ? (prev + 1) % items.length : 0));
                  } else if (e.key === 'ArrowUp') {
                    e.preventDefault();
                    setActiveIndex((prev) => (items.length > 0 ? (prev - 1 + items.length) % items.length : 0));
                  } else if (e.key === 'Enter' && items[activeIndex]) {
                    e.preventDefault();
                    selectItem(items[activeIndex]);
                  }
                }}
                placeholder="搜索任务定义、工作流、集群节点，或粘贴执行 ID 直达..."
                className="min-w-0 flex-1 bg-transparent text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none"
              />
              {query.length > 0 && (
                <button
                  type="button"
                  aria-label="清空搜索词"
                  onClick={() => {
                    setQuery('');
                    inputRef.current?.focus();
                  }}
                  className="rounded-md px-1.5 py-0.5 text-[11px] text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer"
                >
                  清空
                </button>
              )}
              <BaseDialog.Close
                aria-label="关闭快速跳转"
                className="rounded-md p-1 text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
              >
                <X className="size-4" aria-hidden="true" />
              </BaseDialog.Close>
            </div>

            <div className="max-h-[55vh] overflow-y-auto p-2">
              {items.length === 0 ? (
                <p className="py-10 text-center text-xs text-[var(--text-muted)]">
                  未找到匹配的任务、工作流或集群节点
                </p>
              ) : (
                <ul id={listId} role="listbox" aria-label="快速跳转候选列表" className="space-y-0.5">
                  {items.map((item, idx) => {
                    const Icon = item.icon;
                    const active = idx === activeIndex;
                    const showGroupHeader = idx === 0 || items[idx - 1].group !== item.group;
                    return (
                      <li key={item.id} role="presentation">
                        {showGroupHeader && (
                          <p className="px-2.5 pb-1 pt-2 text-[10px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                            {item.group}
                          </p>
                        )}
                        <button
                          ref={(el) => {
                            optionRefs.current[idx] = el;
                          }}
                          id={`${listId}-opt-${idx}`}
                          type="button"
                          role="option"
                          aria-selected={active}
                          onMouseEnter={() => setActiveIndex(idx)}
                          onClick={() => selectItem(item)}
                          className={cn(
                            'flex w-full items-center gap-3 rounded-lg px-2.5 py-2 text-left transition-colors cursor-pointer',
                            active
                              ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                              : 'text-[var(--text-primary)] hover:bg-[var(--surface-hover)]',
                          )}
                        >
                          <Icon className="size-4 shrink-0 opacity-85" aria-hidden="true" />
                          <div className="min-w-0 flex-1">
                            <p className="truncate text-xs font-semibold">{item.title}</p>
                            {item.subtitle && (
                              <p className="truncate font-mono-tabular text-[11px] text-[var(--text-muted)]">
                                {item.subtitle}
                              </p>
                            )}
                          </div>
                          {active && (
                            <CornerDownLeft className="size-3.5 shrink-0 opacity-70" aria-hidden="true" />
                          )}
                        </button>
                      </li>
                    );
                  })}
                </ul>
              )}
            </div>

            <div className="flex items-center justify-between border-t border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-4 py-2 text-[11px] text-[var(--text-muted)]">
              <span>↑↓ 切换 · Enter 直达 · Esc 关闭</span>
              {globalWorkerGroup && (
                <span className="font-mono-tabular">当前工作组视角：{globalWorkerGroup}</span>
              )}
            </div>
          </BaseDialog.Popup>
        </BaseDialog.Viewport>
      </BaseDialog.Portal>
    </BaseDialog.Root>
  );
}
