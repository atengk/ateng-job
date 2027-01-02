/**
 * 控制台根应用组件：装配 TanStack Query、权限/租户上下文、嵌入路由双向同步与 Hash 路由。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useRef } from 'react';
import { HashRouter, Navigate, Route, Routes, useLocation, useNavigate } from 'react-router';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { ConsoleProvider, useConsole } from './context/ConsoleContext';
import { StandaloneTokenUnlockPage } from './components/auth/StandaloneTokenUnlockPage';
import { ConsoleShell } from './layout/ConsoleShell';
import { DefinitionsPage } from './pages/DefinitionsPage';
import { WorkflowsPage } from './pages/WorkflowsPage';
import { CalendarsPage } from './pages/CalendarsPage';
import { OverviewPage } from './pages/OverviewPage';
import { ExecutionsPage } from './pages/ExecutionsPage';
import { LogSearchPage } from './pages/LogSearchPage';
import { NodesPage } from './pages/NodesPage';
import { AccessTokensPage } from './pages/AccessTokensPage';
import { AlertCircle, RefreshCw } from 'lucide-react';
import { BrandMark } from './components/ui/BrandMark';
import { Button } from './components/ui/Button';

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      refetchOnWindowFocus: false,
      retry: 1,
    },
  },
});

function EmbedRouteSync() {
  const { embedMode, pendingNavigatePath, consumePendingNavigatePath, reportRouteChange } = useConsole();
  const navigate = useNavigate();
  const location = useLocation();
  const suppressEchoRef = useRef<string | null>(null);
  const lastReportedRef = useRef<string>('');

  // 1. 响应宿主下发的 INIT.initialPath 与 NAVIGATE
  useEffect(() => {
    if (!embedMode || !pendingNavigatePath) {
      return;
    }
    const current = `${location.pathname}${location.search}`;
    consumePendingNavigatePath();
    if (current !== pendingNavigatePath) {
      suppressEchoRef.current = pendingNavigatePath;
      navigate(pendingNavigatePath, { replace: true });
    }
  }, [consumePendingNavigatePath, embedMode, location.pathname, location.search, navigate, pendingNavigatePath]);

  // 2. 将控制台内部子路由变更回传宿主以同步地址栏 ?jobPath=
  useEffect(() => {
    if (!embedMode) {
      return;
    }
    const current = `${location.pathname}${location.search}`;
    if (location.pathname === '/') {
      return;
    }
    if (suppressEchoRef.current === current) {
      suppressEchoRef.current = null;
      lastReportedRef.current = current;
      return;
    }
    if (lastReportedRef.current === current) {
      return;
    }
    lastReportedRef.current = current;
    reportRouteChange(location.pathname, location.search);
  }, [embedMode, location.pathname, location.search, reportRouteChange]);

  return null;
}

function AccessTokensRouteGuard() {
  const { embedMode, bootstrap } = useConsole();
  if (embedMode || !bootstrap?.capabilities?.accessTokens) {
    return <Navigate to="/definitions" replace />;
  }
  return <AccessTokensPage />;
}

function ConsoleRoutes() {
  const {
    loading,
    error,
    refetchBootstrap,
    embedMode,
    handshakeState,
    retryEmbedHandshake,
    standaloneAuthRequired,
  } = useConsole();

  if (embedMode && handshakeState === 'timeout') {
    return (
      <div
        role="alert"
        className="flex h-dvh flex-col items-center justify-center gap-4 bg-[var(--surface-canvas)] p-6 text-center"
      >
        <p className="text-base font-semibold text-[var(--text-primary)]">
          等待宿主 INIT 握手超时（5s）
        </p>
        <p className="max-w-lg text-xs leading-relaxed text-[var(--text-secondary)]">
          控制台处于免登嵌入模式，在收到合法宿主的 INIT 握手消息前已挂起全部业务请求以防 401 风暴。
          请确认：① 宿主页面已引入 <code>/ateng-job/embed-sdk.js</code> 并调用 <code>mount()</code>；
          ② 后端 <code>ateng.job.console.frame-ancestors</code> 已精确包含宿主起源（严禁通配符 <code>*</code>）；
          ③ 宿主未使用产生不透明 <code>"null"</code> 起源的沙箱 <code>iframe</code>。
        </p>
        <Button type="button" variant="primary" onClick={retryEmbedHandshake}>
          重新握手
        </Button>
      </div>
    );
  }

  if (embedMode && handshakeState === 'awaiting_init') {
    return (
      <div
        role="status"
        className="flex h-dvh flex-col items-center justify-center gap-3.5 bg-[var(--surface-canvas)] p-6 text-center"
      >
        <BrandMark className="size-10 drop-shadow-xs" />
        <progress aria-label="正在等待宿主安全握手" className="console-spinner" />
        <p className="text-sm font-medium text-[var(--text-secondary)]">正在等待宿主安全握手...</p>
      </div>
    );
  }

  if (loading) {
    return (
      <div
        role="status"
        className="flex h-dvh flex-col items-center justify-center gap-3.5 bg-[var(--surface-canvas)] p-6 text-center"
      >
        <BrandMark className="size-10 drop-shadow-xs" />
        <progress aria-label="正在初始化控制台配置" className="console-spinner" />
        <p className="text-sm font-medium text-[var(--text-secondary)]">正在初始化控制台配置...</p>
      </div>
    );
  }

  if (!embedMode && standaloneAuthRequired) {
    return <StandaloneTokenUnlockPage />;
  }

  if (error) {
    return (
      <div className="flex h-dvh items-center justify-center bg-[var(--surface-canvas)] p-6">
        <div
          role="alert"
          className="console-card flex w-full max-w-md flex-col items-center gap-3.5 rounded-2xl p-7 text-center"
        >
          <span className="flex size-11 items-center justify-center rounded-2xl bg-rose-500/12 text-rose-600 dark:text-rose-400">
            <AlertCircle className="size-5" aria-hidden="true" />
          </span>
          <div className="space-y-1">
            <p className="text-base font-semibold text-[var(--text-primary)]">
              无法连接控制面 /bootstrap 接口
            </p>
            <p className="break-words text-xs leading-relaxed text-[var(--status-danger)]">
              {error.message}
            </p>
          </div>
          <Button type="button" variant="primary" onClick={refetchBootstrap}>
            <RefreshCw className="size-3.5" aria-hidden="true" />
            重新连接
          </Button>
        </div>
      </div>
    );
  }

  return (
    <ConsoleShell>
      <Routes>
        <Route path="/" element={<Navigate to="/overview" replace />} />
        <Route path="/overview" element={<OverviewPage />} />
        <Route path="/definitions" element={<DefinitionsPage />} />
        <Route path="/workflows" element={<WorkflowsPage />} />
        <Route path="/calendars" element={<CalendarsPage />} />
        <Route path="/executions" element={<ExecutionsPage />} />
        <Route path="/log-search" element={<LogSearchPage />} />
        <Route path="/nodes" element={<NodesPage />} />
        <Route path="/access-tokens" element={<AccessTokensRouteGuard />} />
        <Route path="*" element={<Navigate to="/overview" replace />} />
      </Routes>
    </ConsoleShell>
  );
}

export function App() {
  return (
    <QueryClientProvider client={queryClient}>
      <ConsoleProvider>
        <HashRouter>
          <EmbedRouteSync />
          <ConsoleRoutes />
        </HashRouter>
      </ConsoleProvider>
    </QueryClientProvider>
  );
}
