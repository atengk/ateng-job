/**
 * 控制台主框架外壳（视口 100% 铺满、内部自滚动，适配独立访问与后续 iframe 嵌入）。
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
  Moon,
  Server,
  ShieldCheck,
  Sun,
} from 'lucide-react';
import { useConsole } from '../context/ConsoleContext';
import { cn } from '../components/ui/cn';
import { Badge } from '../components/ui/Badge';

const NAV_ITEMS = [
  { to: '/overview', label: '运行大盘', icon: Activity },
  { to: '/definitions', label: '任务定义', icon: CalendarClock },
  { to: '/executions', label: '执行历史', icon: Layers3 },
  { to: '/nodes', label: '集群节点', icon: Server },
] as const;

const PAGE_TITLES: Record<string, string> = {
  '/overview': '运行大盘',
  '/definitions': '任务定义',
  '/executions': '执行历史',
  '/nodes': '集群节点',
};

export function ConsoleShell({ children }: { children: ReactNode }) {
  const { bootstrap, effectiveTheme, setThemePreference, switchTenant } = useConsole();
  const location = useLocation();
  const title = PAGE_TITLES[location.pathname] ?? '任务定义';
  const tenantScope = bootstrap?.tenantScope;
  const roles = bootstrap?.roles;

  const toggleTheme = () => {
    setThemePreference(effectiveTheme === 'dark' ? 'light' : 'dark');
  };

  return (
    <div className="flex h-dvh w-full overflow-hidden bg-[var(--surface-canvas)] text-[var(--text-primary)]">
      <aside className="flex w-56 shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--surface-panel)]">
        <div className="flex h-14 items-center gap-2.5 border-b border-[var(--border-subtle)] px-4">
          <div className="flex size-8 items-center justify-center rounded-lg bg-[var(--surface-elevated)] border border-[var(--border-strong)]">
            <CalendarClock className="size-4 text-[var(--brand)]" aria-hidden="true" />
          </div>
          <div className="min-w-0">
            <p className="truncate text-sm font-semibold tracking-tight text-[var(--text-primary)]">
              ateng-job
            </p>
            <p className="truncate text-[10px] font-mono-tabular text-[var(--text-muted)]">
              v{bootstrap?.version ?? '0.1.0'}
            </p>
          </div>
        </div>

        <nav aria-label="控制台主导航" className="flex-1 space-y-1 p-3 overflow-y-auto">
          {NAV_ITEMS.map((item) => {
            const Icon = item.icon;
            return (
              <NavLink
                key={item.to}
                to={item.to}
                className={({ isActive }) =>
                  cn(
                    'flex items-center gap-2.5 rounded-lg px-3 py-2 text-sm font-medium transition-colors focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
                    isActive
                      ? 'bg-[var(--surface-elevated)] text-[var(--brand)] border border-[var(--border-strong)]'
                      : 'text-[var(--text-secondary)] border border-transparent hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)]',
                  )
                }
              >
                <Icon className="size-4 shrink-0" aria-hidden="true" />
                <span>{item.label}</span>
              </NavLink>
            );
          })}
        </nav>

        <div className="border-t border-[var(--border-subtle)] p-3 space-y-2">
          <p className="text-[10px] uppercase tracking-wider text-[var(--text-muted)]">节点角色</p>
          <div className="flex flex-wrap gap-1">
            {roles?.scheduler && <Badge tone="info">SCHED</Badge>}
            {roles?.worker && <Badge tone="ok">WORKER</Badge>}
            {roles?.console && <Badge tone="neutral">CONSOLE</Badge>}
          </div>
        </div>
      </aside>

      <div className="flex min-w-0 flex-1 flex-col">
        <header className="flex h-14 shrink-0 items-center justify-between gap-4 border-b border-[var(--border-subtle)] bg-[var(--surface-panel)] px-5">
          <div className="flex items-center gap-3 min-w-0">
            <h1 className="truncate text-base font-semibold text-[var(--text-primary)]">{title}</h1>
            {tenantScope?.multiTenantEnabled && (
              <div className="flex items-center gap-1.5">
                <label htmlFor="tenant-switcher" className="text-xs text-[var(--text-muted)]">
                  租户域
                </label>
                {tenantScope.globalSupported ? (
                  <select
                    id="tenant-switcher"
                    value={tenantScope.current ?? 'default'}
                    onChange={(e) => switchTenant(e.target.value)}
                    className="h-8 rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2 text-xs text-[var(--text-primary)] focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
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
                  <Badge tone="neutral">{tenantScope.current ?? 'default'}</Badge>
                )}
              </div>
            )}
          </div>

          <div className="flex items-center gap-3">
            <button
              type="button"
              onClick={toggleTheme}
              aria-label={effectiveTheme === 'dark' ? '切换至浅色主题' : '切换至深色主题'}
              className="inline-flex h-8 w-8 items-center justify-center rounded-lg border border-[var(--border-subtle)] text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
            >
              {effectiveTheme === 'dark' ? (
                <Sun className="size-4" aria-hidden="true" />
              ) : (
                <Moon className="size-4" aria-hidden="true" />
              )}
            </button>

            <div className="flex items-center gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 py-1 text-xs">
              <ShieldCheck className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
              <span className="max-w-32 truncate font-medium text-[var(--text-primary)]">
                {bootstrap?.principal?.displayName ?? bootstrap?.principal?.id ?? '匿名'}
              </span>
              <span className="hidden sm:inline text-[10px] text-[var(--text-muted)]">
                ({bootstrap?.principal?.permissions?.length ?? 0} 权限)
              </span>
            </div>
          </div>
        </header>

        <main className="min-h-0 flex-1 overflow-y-auto p-5">{children}</main>
      </div>
    </div>
  );
}
