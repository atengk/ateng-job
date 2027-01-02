/**
 * 控制台主框架外壳（现代云原生精密风：双星漩涡品牌侧栏 + 毛玻璃顶栏 + 三态跟随系统主题切换器）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { NavLink, useLocation } from 'react-router';
import { Dialog as BaseDialog } from '@base-ui/react/dialog';
import {
  Activity,
  AlertTriangle,
  CalendarClock,
  CalendarOff,
  Eye,
  FileSearch,
  KeyRound,
  Layers3,
  LogOut,
  Menu,
  Monitor,
  Moon,
  PanelLeftClose,
  PanelLeftOpen,
  Search,
  Server,
  ShieldCheck,
  Sun,
  Workflow,
  X,
} from 'lucide-react';
import { isReadOnlyPermissions } from '../api/types';
import { useConsole, type ThemePreference } from '../context/ConsoleContext';
import { cn } from '../components/ui/cn';
import { Badge } from '../components/ui/Badge';
import { BrandMark } from '../components/ui/BrandMark';
import { Button } from '../components/ui/Button';
import { Dialog } from '../components/ui/Dialog';
import { CommandPaletteDialog } from '../components/layout/CommandPaletteDialog';
import { getPermissionMeta, sortPermissionsForDisplay } from '../components/tokens/permissionMeta';

const PAGE_META: Record<string, { title: string; subtitle: string }> = {
  '/overview': {
    title: '运行大盘',
    subtitle: '全局调度吞吐、终态健康率与实时热表水位',
  },
  '/definitions': {
    title: '任务定义',
    subtitle: 'DB-Wins 运行态编排、6 位 Cron 预演、HttpJob 与版本回滚治理',
  },
  '/workflows': {
    title: '工作流编排',
    subtitle: '可视化 DAG 条件分支编排、拓扑自动排版、运行态着色与断点续跑',
  },
  '/calendars': {
    title: '排除日历',
    subtitle: '法定节假日、封网区间与每日维护时段治理（支持批量 JSON 导入导出）',
  },
  '/executions': {
    title: '执行历史',
    subtitle: '不可变实例全链路追踪、Attempt 轨迹与 SSE 实时日志流',
  },
  '/log-search': {
    title: '日志检索',
    subtitle: '跨执行实例全文日志检索、关键词高亮与一键回溯执行上下文',
  },
  '/nodes': {
    title: '集群节点',
    subtitle: 'Active-Active 节点心跳、角色分布与并发槽位负载',
  },
  '/access-tokens': {
    title: '访问令牌',
    subtitle: '独立服务端无用户凭据签发、权限裁剪、工作组数据域与一键永久吊销',
  },
};

export function ConsoleShell({ children }: { children: ReactNode }) {
  const {
    bootstrap,
    themePreference,
    systemTheme,
    setThemePreference,
    sidebarMode,
    setSidebarMode,
    switchTenant,
    globalWorkerGroup,
    setGlobalWorkerGroup,
    availableWorkerGroups,
    enableWorkerGroupDiscovery,
    embedMode,
    standaloneTokenActive,
    logoutStandaloneToken,
  } = useConsole();
  const isSidebarHidden = sidebarMode === 'hidden';
  const isSidebarCollapsed = sidebarMode === 'collapsed';
  const location = useLocation();
  const meta = PAGE_META[location.pathname] ?? PAGE_META['/overview'];
  const tenantScope = bootstrap?.tenantScope;
  const roles = bootstrap?.roles;
  const logSearchEnabled = Boolean(bootstrap?.capabilities?.logSearch);
  const accessTokensEnabled = !embedMode && Boolean(bootstrap?.capabilities?.accessTokens);

  const [paletteOpen, setPaletteOpen] = useState(false);
  const [permissionsOpen, setPermissionsOpen] = useState(false);
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false);
  const isApplePlatform = useMemo(
    () =>
      typeof navigator !== 'undefined' &&
      /Mac|iPhone|iPad|iPod/i.test(navigator.platform || navigator.userAgent || ''),
    [],
  );
  const shortcutLabel = isApplePlatform ? '⌘K' : 'Ctrl K';

  // 仅当完整控制台壳体挂载后才按需拉取全局工作组清单
  useEffect(() => {
    enableWorkerGroupDiscovery();
  }, [enableWorkerGroupDiscovery]);

  // 路由切换时自动关闭移动端侧栏抽屉
  useEffect(() => {
    setMobileMenuOpen(false);
  }, [location.pathname, location.search]);

  // 全局 Cmd/Ctrl + K 呼出快速跳转面板
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k') {
        event.preventDefault();
        setPaletteOpen((prev) => !prev);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, []);

  const currentTenant = tenantScope?.current ?? 'default';
  const isNonDefaultTenant = Boolean(tenantScope?.multiTenantEnabled && currentTenant !== 'default');

  const principalPermissions = bootstrap?.principal?.permissions ?? [];
  const principalAllowedGroups = bootstrap?.principal?.allowedWorkerGroups ?? [];
  const isReadOnlyPrincipal = useMemo(
    () => Boolean(bootstrap?.principal) && isReadOnlyPermissions(principalPermissions),
    [bootstrap?.principal, principalPermissions],
  );

  const navGroups = useMemo(
    () => [
      {
        label: '调度与观测',
        items: [
          { to: '/overview', label: '运行大盘', icon: Activity },
          { to: '/definitions', label: '任务定义', icon: CalendarClock },
          { to: '/workflows', label: '工作流编排', icon: Workflow },
          { to: '/calendars', label: '排除日历', icon: CalendarOff },
          { to: '/executions', label: '执行历史', icon: Layers3 },
          ...(logSearchEnabled ? [{ to: '/log-search', label: '日志检索', icon: FileSearch }] : []),
        ],
      },
      {
        label: '基础设施',
        items: [
          { to: '/nodes', label: '集群节点', icon: Server },
          ...(accessTokensEnabled ? [{ to: '/access-tokens', label: '访问令牌', icon: KeyRound }] : []),
        ],
      },
    ],
    [accessTokensEnabled, logSearchEnabled],
  );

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

  const sidebarWidthClass = isSidebarHidden
    ? 'w-0 border-r-0 opacity-0 pointer-events-none'
    : isSidebarCollapsed
      ? 'w-16 opacity-100'
      : 'w-60 opacity-100';
  const showTextClass =
    isSidebarCollapsed || isSidebarHidden
      ? 'opacity-0 -translate-x-1 pointer-events-none'
      : 'opacity-100 translate-x-0';

  return (
    <div className="flex h-dvh w-full overflow-hidden bg-[var(--surface-canvas)] text-[var(--text-primary)]">
      {/* 左侧品牌与精密导航栏：锁死图标中轴线（x=32px），全文字仅做 opacity/位移过渡避免卸载硬切与跳变 */}
      <aside
        data-sidebar-mode={sidebarMode}
        aria-hidden={isSidebarHidden || undefined}
        {...(isSidebarHidden ? { inert: true } : {})}
        className={cn(
          'hidden md:flex shrink-0 flex-col overflow-hidden border-r border-[var(--border-subtle)] bg-[var(--surface-sidebar)] transition-[width,opacity,border-color] duration-[260ms] ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none',
          sidebarWidthClass,
        )}
      >
        <div
          data-console-topbar="brand"
          className="flex h-[var(--console-header-height)] shrink-0 items-center gap-2.5 overflow-hidden border-b border-[var(--border-subtle)] px-4"
        >
          <BrandMark className="size-8 shrink-0 drop-shadow-xs" />
          <div
            className={cn(
              'min-w-0 flex-1 whitespace-nowrap transition-[opacity,transform] duration-200 ease-out motion-reduce:transition-none',
              showTextClass,
            )}
          >
            <div className="flex items-center gap-1.5">
              <p className="truncate text-[15px] leading-tight font-bold tracking-tight text-[var(--text-primary)]">
                AtengJob
              </p>
              <span className="rounded bg-[var(--brand-soft)] px-1.5 py-0.5 text-[9px] leading-none font-semibold uppercase tracking-wider text-[var(--brand)]">
                Console
              </span>
            </div>
            <p className="mt-0.5 truncate text-[10px] leading-tight font-mono-tabular text-[var(--text-muted)]">
              v{bootstrap?.version ?? (import.meta.env.VITE_APP_VERSION || '0.1.0')}
            </p>
          </div>
        </div>

        <nav
          aria-label="控制台主导航"
          className="flex-1 space-y-4 overflow-x-hidden overflow-y-auto px-2.5 py-4"
        >
          {navGroups.map((group) => (
            <div key={group.label} className="space-y-1">
              <div
                className={cn(
                  'overflow-hidden transition-[max-height,opacity,margin] duration-200 ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none',
                  isSidebarCollapsed || isSidebarHidden
                    ? 'mb-0 max-h-0 opacity-0'
                    : 'mb-1 max-h-6 opacity-100',
                )}
              >
                <p className="whitespace-nowrap px-3.5 pb-0.5 text-[10px] font-semibold uppercase tracking-widest text-[var(--text-muted)]">
                  {group.label}
                </p>
              </div>
              {group.items.map((item) => {
                const Icon = item.icon;
                return (
                  <NavLink
                    key={item.to}
                    to={item.to}
                    title={item.label}
                    aria-label={item.label}
                    className={({ isActive }) =>
                      cn(
                        'group relative flex items-center gap-3 overflow-hidden rounded-lg px-3.5 py-2 text-[13px] font-medium transition-colors duration-150 focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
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
                        <span
                          className={cn(
                            'whitespace-nowrap transition-[opacity,transform] duration-200 ease-out motion-reduce:transition-none',
                            showTextClass,
                          )}
                        >
                          {item.label}
                        </span>
                      </>
                    )}
                  </NavLink>
                );
              })}
            </div>
          ))}
        </nav>

        {/* 底部节点运行角色（grid-template-rows 平滑收起）与折叠/展开控制 */}
        <div className="shrink-0 overflow-hidden border-t border-[var(--border-subtle)] p-2.5">
          <div
            className={cn(
              'grid transition-[grid-template-rows,opacity,margin] duration-[240ms] ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none',
              isSidebarCollapsed || isSidebarHidden
                ? 'mb-0 grid-rows-[0fr] opacity-0'
                : 'mb-2 grid-rows-[1fr] opacity-100',
            )}
          >
            <div className="min-h-0 overflow-hidden">
              <div className="space-y-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5 whitespace-nowrap">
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
          </div>
          <button
            type="button"
            onClick={() => setSidebarMode(isSidebarCollapsed ? 'expanded' : 'collapsed')}
            aria-label={isSidebarCollapsed ? '展开左侧菜单' : '折叠左侧菜单'}
            title={isSidebarCollapsed ? '展开左侧菜单' : '折叠左侧菜单'}
            className="flex h-8 w-full cursor-pointer items-center gap-3 overflow-hidden rounded-lg border border-transparent px-3.5 text-xs font-medium text-[var(--text-muted)] transition-colors hover:border-[var(--border-subtle)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
          >
            {isSidebarCollapsed ? (
              <PanelLeftOpen className="size-4 shrink-0" aria-hidden="true" />
            ) : (
              <PanelLeftClose className="size-4 shrink-0" aria-hidden="true" />
            )}
            <span
              className={cn(
                'whitespace-nowrap transition-[opacity,transform] duration-200 ease-out motion-reduce:transition-none',
                showTextClass,
              )}
            >
              折叠菜单
            </span>
          </button>
        </div>
      </aside>

      {/* 右侧主内容区 */}
      <div className="flex min-w-0 flex-1 flex-col">
        <header
          data-console-topbar="main"
          className="flex h-[var(--console-header-height)] shrink-0 items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--surface-panel)]/90 px-4 backdrop-blur-md sm:gap-4 sm:px-6"
        >
          <div className="flex min-w-0 items-center gap-2 sm:gap-3">
            {!isSidebarHidden && (
              <button
                type="button"
                aria-label="打开导航菜单"
                onClick={() => setMobileMenuOpen(true)}
                className="inline-flex size-8 shrink-0 items-center justify-center rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] md:hidden cursor-pointer"
              >
                <Menu className="size-4" aria-hidden="true" />
              </button>
            )}
            <div className="min-w-0">
              <h1 className="truncate whitespace-nowrap text-[15px] leading-tight font-semibold tracking-tight text-[var(--text-primary)]">
                {meta.title}
              </h1>
              <p className="mt-0.5 hidden truncate text-[11px] leading-tight text-[var(--text-muted)] xl:block">
                {meta.subtitle}
              </p>
            </div>

            {availableWorkerGroups.length > 0 && (
              <div className="ml-1 hidden shrink-0 items-center gap-1.5 border-l border-[var(--border-subtle)] pl-2.5 sm:flex sm:ml-2 sm:pl-3">
                <label
                  htmlFor="global-worker-group-switcher"
                  className="hidden shrink-0 whitespace-nowrap text-[11px] font-medium text-[var(--text-muted)] lg:inline"
                >
                  工作组
                </label>
                <select
                  id="global-worker-group-switcher"
                  aria-label="全局工作组视角"
                  value={globalWorkerGroup}
                  onChange={(e) => setGlobalWorkerGroup(e.target.value)}
                  className={cn(
                    'console-field-input h-8 min-w-28 rounded-lg border px-2 text-xs font-mono-tabular',
                    globalWorkerGroup
                      ? 'border-[var(--brand)] bg-[var(--brand-soft)] font-semibold text-[var(--brand)]'
                      : 'border-[var(--border-subtle)] bg-[var(--surface-canvas)] text-[var(--text-primary)]',
                  )}
                >
                  <option value="">
                    {principalAllowedGroups.length > 0 ? '全部已授权工作组' : '全部工作组'}
                  </option>
                  {availableWorkerGroups.map((group) => (
                    <option key={group} value={group}>
                      {group}
                    </option>
                  ))}
                </select>
              </div>
            )}

            {tenantScope?.multiTenantEnabled && (
              <div className="ml-1 flex shrink-0 items-center gap-1.5 border-l border-[var(--border-subtle)] pl-2.5 sm:ml-2 sm:pl-3">
                <label
                  htmlFor="tenant-switcher"
                  className="hidden shrink-0 whitespace-nowrap text-[11px] font-medium text-[var(--text-muted)] sm:inline"
                >
                  租户域
                </label>
                {tenantScope.globalSupported ? (
                  <select
                    id="tenant-switcher"
                    value={tenantScope.current ?? 'default'}
                    onChange={(e) => switchTenant(e.target.value)}
                    className="console-field-input h-8 min-w-24 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2 text-xs font-mono-tabular text-[var(--text-primary)] sm:min-w-32"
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
                  <Badge tone="neutral" className="shrink-0 whitespace-nowrap font-mono-tabular">
                    {tenantScope.current ?? 'default'}
                  </Badge>
                )}
              </div>
            )}
          </div>

          <div className="flex shrink-0 items-center gap-2">
            {/* 全局快速跳转触发按钮（Cmd/Ctrl + K） */}
            <button
              type="button"
              onClick={() => setPaletteOpen(true)}
              aria-label={`全局快速搜索与跳转（${shortcutLabel}）`}
              title={`搜索任务、工作流、节点或粘贴执行 ID（${shortcutLabel}）`}
              className="inline-flex h-8 shrink-0 items-center gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-muted)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
            >
              <Search className="size-3.5 shrink-0" aria-hidden="true" />
              <span className="hidden xl:inline">快速跳转...</span>
              <kbd className="hidden rounded border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-1 py-0.5 font-mono-tabular text-[10px] text-[var(--text-muted)] sm:inline">
                {shortcutLabel}
              </kbd>
            </button>

            {/* 三态外观主题分段控制器（嵌入态默认服从宿主，独立态可随时自由切换） */}
            {!embedMode && (
              <div
                role="group"
                aria-label="外观主题模式"
                className="inline-flex shrink-0 items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-0.5"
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

            {/* 当前操作主体、只读状态与工作组数据域徽标 */}
            <div className="flex shrink-0 items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 py-1.5 text-xs">
              <ShieldCheck className="size-3.5 shrink-0 text-[var(--brand)]" aria-hidden="true" />
              <span className="max-w-28 truncate whitespace-nowrap font-medium text-[var(--text-primary)] sm:max-w-36">
                {bootstrap?.principal?.displayName ?? bootstrap?.principal?.id ?? '匿名'}
              </span>
              {isReadOnlyPrincipal && (
                <span
                  title="当前操作主体仅具备只读查看能力，无定义修改、触发或取消权限"
                  className="inline-flex shrink-0 items-center gap-1 whitespace-nowrap rounded bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-semibold text-amber-700 dark:text-amber-300"
                >
                  <Eye className="size-2.5" aria-hidden="true" />
                  只读
                </span>
              )}
              {principalAllowedGroups.length > 0 && (
                <span
                  title={`受限工作组数据域：${principalAllowedGroups.join(', ')}`}
                  className="hidden shrink-0 whitespace-nowrap rounded bg-[var(--brand-soft)] px-1.5 py-0.5 text-[10px] font-mono-tabular font-medium text-[var(--brand)] sm:inline"
                >
                  组: {principalAllowedGroups[0]}
                  {principalAllowedGroups.length > 1 ? ` +${principalAllowedGroups.length - 1}` : ''}
                </span>
              )}
              <button
                type="button"
                onClick={() => setPermissionsOpen(true)}
                title="点击查看当前会话实际拥有的中文权限明细"
                className="hidden shrink-0 whitespace-nowrap rounded bg-[var(--surface-elevated)] px-1.5 py-0.5 text-[10px] font-mono-tabular text-[var(--text-muted)] transition-colors hover:bg-[var(--brand-soft)] hover:text-[var(--brand)] cursor-pointer md:inline"
              >
                {principalPermissions.length} 权限
              </button>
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

        {isNonDefaultTenant && (
          <div
            role="status"
            className="flex shrink-0 items-center justify-between gap-2 border-b border-amber-500/35 bg-amber-500/12 px-4 py-1.5 text-xs text-amber-800 dark:text-amber-200 sm:px-6"
          >
            <span className="inline-flex items-center gap-1.5 font-medium">
              <AlertTriangle className="size-3.5 shrink-0 text-amber-600 dark:text-amber-400" aria-hidden="true" />
              当前处于非默认租户域：
              <code className="rounded bg-amber-500/15 px-1.5 py-0.5 font-mono-tabular font-semibold">
                {currentTenant}
              </code>
              ，所有调度配置与运维操作仅作用于该隔离域。
            </span>
            {tenantScope?.globalSupported && (
              <button
                type="button"
                onClick={() => switchTenant('default')}
                className="shrink-0 font-semibold underline underline-offset-2 hover:opacity-80 cursor-pointer"
              >
                切回 default
              </button>
            )}
          </div>
        )}

        <main
          data-console-main
          className="flex min-h-0 min-w-0 flex-1 flex-col overflow-x-hidden overflow-y-auto px-4 py-4 sm:px-6 sm:py-5"
        >
          <div
            key={location.pathname}
            className="console-page-enter flex min-h-0 min-w-0 flex-1 flex-col"
          >
            {children}
          </div>
        </main>
      </div>

      {/* 窄屏移动端侧滑导航抽屉（基于 Base UI Dialog 双向左边缘滑入滑出 + 焦点管理 + Esc 轻触关闭） */}
      {!isSidebarHidden && (
        <BaseDialog.Root open={mobileMenuOpen} onOpenChange={setMobileMenuOpen}>
          <BaseDialog.Portal>
            <BaseDialog.Backdrop className="console-dialog-backdrop fixed inset-0 z-40 bg-slate-950/50 md:hidden" />
            <BaseDialog.Popup
              aria-label="控制台主导航"
              className="console-dialog-surface console-drawer-left-surface fixed inset-y-0 left-0 z-50 flex w-64 max-w-[82vw] flex-col border-r border-[var(--border-subtle)] bg-[var(--surface-sidebar)] focus:outline-none md:hidden"
            >
              <div className="flex h-[var(--console-header-height)] items-center justify-between border-b border-[var(--border-subtle)] px-4">
                <div className="flex items-center gap-2">
                  <BrandMark className="size-7 shrink-0" />
                  <BaseDialog.Title className="text-sm font-bold text-[var(--text-primary)]">
                    AtengJob
                  </BaseDialog.Title>
                </div>
                <BaseDialog.Close
                  aria-label="关闭导航菜单"
                  className="rounded-lg p-1.5 text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
                >
                  <X className="size-4" aria-hidden="true" />
                </BaseDialog.Close>
              </div>
              <nav aria-label="移动端主导航" className="flex-1 space-y-4 overflow-y-auto px-2.5 py-4">
                {navGroups.map((group) => (
                  <div key={group.label} className="space-y-1">
                    <p className="px-3 pb-0.5 text-[10px] font-semibold uppercase tracking-widest text-[var(--text-muted)]">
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
                              'flex items-center gap-3 rounded-lg px-3 py-2 text-[13px] font-medium transition-colors',
                              isActive
                                ? 'bg-[var(--brand-soft)] font-semibold text-[var(--brand)]'
                                : 'text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)]',
                            )
                          }
                        >
                          <Icon className="size-4 shrink-0" aria-hidden="true" />
                          <span>{item.label}</span>
                        </NavLink>
                      );
                    })}
                  </div>
                ))}
              </nav>

              {/* 窄屏补齐顶栏省略的全局工作组切换与权限明细入口 */}
              <div className="shrink-0 space-y-2.5 border-t border-[var(--border-subtle)] p-3">
                {availableWorkerGroups.length > 0 && (
                  <div className="space-y-1">
                    <label
                      htmlFor="mobile-worker-group-switcher"
                      className="block text-[10px] font-semibold uppercase tracking-wider text-[var(--text-muted)]"
                    >
                      全局工作组视角
                    </label>
                    <select
                      id="mobile-worker-group-switcher"
                      value={globalWorkerGroup}
                      onChange={(e) => setGlobalWorkerGroup(e.target.value)}
                      className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2 text-xs font-mono-tabular text-[var(--text-primary)]"
                    >
                      <option value="">
                        {principalAllowedGroups.length > 0 ? '全部已授权工作组' : '全部工作组'}
                      </option>
                      {availableWorkerGroups.map((group) => (
                        <option key={group} value={group}>
                          {group}
                        </option>
                      ))}
                    </select>
                  </div>
                )}
                <button
                  type="button"
                  onClick={() => {
                    setMobileMenuOpen(false);
                    setPermissionsOpen(true);
                  }}
                  className="flex w-full items-center justify-between rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-2.5 py-2 text-xs text-[var(--text-secondary)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer"
                >
                  <span className="inline-flex items-center gap-1.5 font-medium">
                    <ShieldCheck className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
                    会话权限与数据域
                  </span>
                  <span className="font-mono-tabular text-[11px] text-[var(--text-muted)]">
                    {principalPermissions.length} 项
                  </span>
                </button>
              </div>
            </BaseDialog.Popup>
          </BaseDialog.Portal>
        </BaseDialog.Root>
      )}

      {/* 当前会话权限与工作组数据域透明化弹窗 */}
      <Dialog
        open={permissionsOpen}
        onOpenChange={setPermissionsOpen}
        title="当前会话权限与数据域明细"
        description={`操作主体：${bootstrap?.principal?.displayName ?? bootstrap?.principal?.id ?? '匿名'} · 鉴权模式 ${bootstrap?.authMode ?? 'unknown'}`}
        maxWidthClass="max-w-lg"
      >
        <div className="space-y-4 text-xs">
          <div className="space-y-2">
            <p className="font-semibold text-[var(--text-primary)]">
              已授予控制面权限（{principalPermissions.length} 项）
            </p>
            {principalPermissions.length === 0 ? (
              <p className="rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3 text-[var(--text-muted)]">
                当前会话未持有任何控制面权限。
              </p>
            ) : (
              <ul className="space-y-1.5">
                {sortPermissionsForDisplay(principalPermissions).map((code) => {
                  const info = getPermissionMeta(code);
                  return (
                    <li
                      key={code}
                      className="flex items-start justify-between gap-3 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 py-2"
                    >
                      <div className="min-w-0">
                        <p className="font-semibold text-[var(--text-primary)]">{info?.label ?? code}</p>
                        {info?.desc && (
                          <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">{info.desc}</p>
                        )}
                      </div>
                      <code className="shrink-0 rounded bg-[var(--surface-elevated)] px-1.5 py-0.5 font-mono-tabular text-[10px] text-[var(--text-secondary)]">
                        {code}
                      </code>
                    </li>
                  );
                })}
              </ul>
            )}
          </div>

          <div className="space-y-1.5">
            <p className="font-semibold text-[var(--text-primary)]">工作组数据域（WorkerGroup Scope）</p>
            {principalAllowedGroups.length === 0 ? (
              <p className="rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 py-2 text-[var(--text-secondary)]">
                不限工作组（可访问当前租户下的全部工作组）
              </p>
            ) : (
              <div className="flex flex-wrap gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-2.5">
                {principalAllowedGroups.map((g) => (
                  <Badge key={g} tone="info" className="font-mono-tabular">
                    {g}
                  </Badge>
                ))}
              </div>
            )}
          </div>
        </div>
      </Dialog>

      <CommandPaletteDialog open={paletteOpen} onOpenChange={setPaletteOpen} />
    </div>
  );
}
