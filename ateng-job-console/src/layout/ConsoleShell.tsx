/**
 * 控制台主框架外壳（现代云原生精密风：双星漩涡品牌侧栏 + 毛玻璃顶栏 + 三态跟随系统主题切换器）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import type { ReactNode } from 'react';
import { NavLink, useLocation } from 'react-router';
import {
  Activity,
  CalendarClock,
  Layers3,
  LogOut,
  Monitor,
  Moon,
  Server,
  ShieldCheck,
  Sun,
} from 'lucide-react';
import { useConsole, type ThemePreference } from '../context/ConsoleContext';
import { cn } from '../components/ui/cn';
import { Badge } from '../components/ui/Badge';
import { BrandMark } from '../components/ui/BrandMark';
import { Button } from '../components/ui/Button';

const NAV_GROUPS = [
  {
    label: '调度与观测',
    items: [
      { to: '/overview', label: '运行大盘', icon: Activity },
      { to: '/definitions', label: '任务定义', icon: CalendarClock },
      { to: '/executions', label: '执行历史', icon: Layers3 },
    ],
  },
  {
    label: '基础设施',
    items: [{ to: '/nodes', label: '集群节点', icon: Server }],
  },
] as const;

const PAGE_META: Record<string, { title: string; subtitle: string }> = {
  '/overview': {
    title: '运行大盘',
    subtitle: '全局调度吞吐、终态健康率与实时热表水位',
  },
  '/definitions': {
    title: '任务定义',
    subtitle: 'DB-Wins 运行态编排、6 位 Cron 预演与强类型参数触发',
  },
  '/executions': {
    title: '执行历史',
    subtitle: '不可变实例全链路追踪、Attempt 轨迹与 SSE 实时日志流',
  },
  '/nodes': {
    title: '集群节点',
    subtitle: 'Active-Active 节点心跳、角色分布与并发槽位负载',
  },
};

export function ConsoleShell({ children }: { children: ReactNode }) {
  const {
    bootstrap,
    themePreference,
    systemTheme,
    setThemePreference,
    switchTenant,
    embedMode,
    standaloneTokenActive,
    logoutStandaloneToken,
  } = useConsole();
  const location = useLocation();
  const meta = PAGE_META[location.pathname] ?? PAGE_META['/definitions'];
  const tenantScope = bootstrap?.tenantScope;
  const roles = bootstrap?.roles;

  const themeOptions: Array<{
    value: ThemePreference;
    label: string;
    ariaLabel: string;
    icon: typeof Monitor;
  }> = [
    {
      value: 'system',
      label: '系统',
      ariaLabel: `跟随系统主题（当前${systemTheme === 'dark' ? '深色' : '浅色'}）`,
      icon: Monitor,
    },
    {
      value: 'light',
      label: '浅色',
      ariaLabel: '切换至浅色主题',
      icon: Sun,
    },
    {
      value: 'dark',
      label: '深色',
      ariaLabel: '切换至深色主题',
      icon: Moon,
    },
  ];

  return (
    <div className="flex h-dvh w-full overflow-hidden bg-[var(--surface-canvas)] text-[var(--text-primary)]">
      {/* 左侧品牌与精密导航栏 */}
      <aside className="flex w-60 shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--surface-sidebar)]">
        <div className="flex h-14 items-center gap-2.5 border-b border-[var(--border-subtle)] px-4">
          <BrandMark className="size-8 shrink-0 drop-shadow-xs" />
          <div className="min-w-0 flex-1">
            <div className="flex items-center gap-1.5">
              <p className="truncate text-[15px] font-bold tracking-tight text-[var(--text-primary)]">
                AtengJob
              </p>
              <span className="rounded bg-[var(--brand-soft)] px-1.5 py-0.5 text-[9px] font-semibold uppercase tracking-wider text-[var(--brand)]">
                Console
              </span>
            </div>
            <p className="truncate text-[10px] font-mono-tabular text-[var(--text-muted)]">
              v{bootstrap?.version ?? '0.1.0'}
            </p>
          </div>
        </div>

        <nav aria-label="控制台主导航" className="flex-1 space-y-5 overflow-y-auto px-3 py-4">
          {NAV_GROUPS.map((group) => (
            <div key={group.label} className="space-y-1">
              <p className="px-2.5 pb-1 text-[10px] font-semibold uppercase tracking-widest text-[var(--text-muted)]">
                {group.label}
              </p>
              {group.items.map((item) => {
                const Icon = item.icon;
                return (
                  <NavLink
                    key={item.to}
                    to={item.to}
                    className={({ isActive }) =>
                      cn(
                        'group relative flex items-center gap-2.5 rounded-lg px-2.5 py-2 text-[13px] font-medium transition-all focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
                        isActive
                          ? 'bg-[var(--brand-soft)] text-[var(--brand)] font-semibold'
                          : 'text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)]',
                      )
                    }
                  >
                    {({ isActive }) => (
                      <>
                        {isActive && (
                          <span
                            aria-hidden="true"
                            className="absolute left-0 top-1.5 bottom-1.5 w-[3px] rounded-r-full bg-[var(--brand)]"
                          />
                        )}
                        <Icon
                          className={cn(
                            'size-4 shrink-0 transition-colors',
                            isActive
                              ? 'text-[var(--brand)]'
                              : 'text-[var(--text-muted)] group-hover:text-[var(--text-primary)]',
                          )}
                          aria-hidden="true"
                        />
                        <span>{item.label}</span>
                      </>
                    )}
                  </NavLink>
                );
              })}
            </div>
          ))}
        </nav>

        {/* 底部节点运行角色卡片 */}
        <div className="border-t border-[var(--border-subtle)] p-3">
          <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5 space-y-2">
            <div className="flex items-center justify-between">
              <span className="text-[10px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                节点角色
              </span>
              <span className="inline-flex items-center gap-1 text-[10px] font-medium text-emerald-600 dark:text-emerald-400">
                <span className="size-1.5 rounded-full bg-emerald-500 animate-pulse" aria-hidden="true" />
                运行中
              </span>
            </div>
            <div className="flex flex-wrap gap-1">
              {roles?.scheduler && <Badge tone="info">SCHED</Badge>}
              {roles?.worker && <Badge tone="ok">WORKER</Badge>}
              {roles?.console && <Badge tone="neutral">CONSOLE</Badge>}
            </div>
          </div>
        </div>
      </aside>

      {/* 右侧主内容区 */}
      <div className="flex min-w-0 flex-1 flex-col">
        <header className="flex h-14 shrink-0 items-center justify-between gap-4 border-b border-[var(--border-subtle)] bg-[var(--surface-panel)]/90 px-6 backdrop-blur-md">
          <div className="flex min-w-0 items-center gap-3">
            <div className="min-w-0">
              <h1 className="truncate text-[15px] font-semibold tracking-tight text-[var(--text-primary)]">
                {meta.title}
              </h1>
              <p className="hidden truncate text-[11px] text-[var(--text-muted)] md:block">
                {meta.subtitle}
              </p>
            </div>

            {tenantScope?.multiTenantEnabled && (
              <div className="ml-2 flex items-center gap-1.5 border-l border-[var(--border-subtle)] pl-3">
                <label htmlFor="tenant-switcher" className="text-[11px] font-medium text-[var(--text-muted)]">
                  租户域
                </label>
                {tenantScope.globalSupported ? (
                  <select
                    id="tenant-switcher"
                    value={tenantScope.current ?? 'default'}
                    onChange={(e) => switchTenant(e.target.value)}
                    className="console-field-input h-8 min-w-32 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2 text-xs font-mono-tabular text-[var(--text-primary)]"
                  >
                    {(tenantScope.availableTenants && tenantScope.availableTenants.length > 0
                      ? tenantScope.availableTenants
                      : [tenantScope.current ?? 'default']
                    ).map((t) => (
                      <option key={t} value={t}>
                        {t}
                      </option>
                    ))}
                  </select>
                ) : (
                  <Badge tone="neutral" className="font-mono-tabular">
                    {tenantScope.current ?? 'default'}
                  </Badge>
                )}
              </div>
            )}
          </div>

          <div className="flex items-center gap-2.5">
            {/* 三态外观主题分段控制器（嵌入态默认服从宿主，独立态可随时自由切换） */}
            {!embedMode && (
              <div
                role="group"
                aria-label="外观主题模式"
                className="inline-flex items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-0.5"
              >
                {themeOptions.map((opt) => {
                  const Icon = opt.icon;
                  const active = themePreference === opt.value;
                  return (
                    <button
                      key={opt.value}
                      type="button"
                      onClick={() => setThemePreference(opt.value)}
                      aria-label={opt.ariaLabel}
                      aria-pressed={active}
                      title={opt.ariaLabel}
                      className={cn(
                        'inline-flex h-7 items-center gap-1 rounded-md px-2 text-xs font-medium transition-all cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
                        active
                          ? 'bg-[var(--surface-panel)] text-[var(--brand)] shadow-xs ring-1 ring-[var(--border-subtle)]'
                          : 'text-[var(--text-muted)] hover:text-[var(--text-primary)]',
                      )}
                    >
                      <Icon className="size-3.5" aria-hidden="true" />
                      <span className="hidden lg:inline">{opt.label}</span>
                    </button>
                  );
                })}
              </div>
            )}

            {/* 当前操作主体与权限徽标 */}
            <div className="flex items-center gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 py-1.5 text-xs">
              <ShieldCheck className="size-3.5 shrink-0 text-[var(--brand)]" aria-hidden="true" />
              <span className="max-w-32 truncate font-medium text-[var(--text-primary)]">
                {bootstrap?.principal?.displayName ?? bootstrap?.principal?.id ?? '匿名'}
              </span>
              <span className="hidden rounded bg-[var(--surface-elevated)] px-1.5 py-0.5 text-[10px] font-mono-tabular text-[var(--text-muted)] sm:inline">
                {bootstrap?.principal?.permissions?.length ?? 0} 权限
              </span>
            </div>

            {!embedMode && standaloneTokenActive && (
              <Button
                type="button"
                variant="secondary"
                size="sm"
                onClick={logoutStandaloneToken}
                aria-label="退出或切换访问令牌"
              >
                <LogOut className="size-3.5" aria-hidden="true" />
                <span className="hidden sm:inline">退出/切换令牌</span>
              </Button>
            )}
          </div>
        </header>

        <main className="flex min-h-0 flex-1 flex-col overflow-y-auto px-6 py-5">{children}</main>
      </div>
    </div>
  );
}
