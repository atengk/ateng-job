/**
 * 控制台根应用组件：装配 TanStack Query、权限/租户上下文与 Hash 路由。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { HashRouter, Navigate, Route, Routes } from 'react-router';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { ConsoleProvider, useConsole } from './context/ConsoleContext';
import { ConsoleShell } from './layout/ConsoleShell';
import { DefinitionsPage } from './pages/DefinitionsPage';
import { OverviewPage } from './pages/OverviewPage';
import { ExecutionsPage } from './pages/ExecutionsPage';
import { NodesPage } from './pages/NodesPage';
import { Button } from './components/ui/Button';

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      refetchOnWindowFocus: false,
      retry: 1,
    },
  },
});

function ConsoleRoutes() {
  const { loading, error, refetchBootstrap } = useConsole();

  if (loading) {
    return (
      <div className="flex h-dvh items-center justify-center bg-[var(--surface-canvas)] text-sm text-[var(--text-secondary)]">
        正在初始化控制台配置...
      </div>
    );
  }

  if (error) {
    return (
      <div className="flex h-dvh flex-col items-center justify-center gap-4 bg-[var(--surface-canvas)] p-6 text-center">
        <p className="text-base font-semibold text-[var(--text-primary)]">无法连接控制面 /bootstrap 接口</p>
        <p className="max-w-md text-xs text-[var(--status-danger)]">{error.message}</p>
        <Button type="button" variant="primary" onClick={refetchBootstrap}>
          重新连接
        </Button>
      </div>
    );
  }

  return (
    <ConsoleShell>
      <Routes>
        <Route path="/" element={<Navigate to="/definitions" replace />} />
        <Route path="/overview" element={<OverviewPage />} />
        <Route path="/definitions" element={<DefinitionsPage />} />
        <Route path="/executions" element={<ExecutionsPage />} />
        <Route path="/nodes" element={<NodesPage />} />
        <Route path="*" element={<Navigate to="/definitions" replace />} />
      </Routes>
    </ConsoleShell>
  );
}

export function App() {
  return (
    <QueryClientProvider client={queryClient}>
      <ConsoleProvider>
        <HashRouter>
          <ConsoleRoutes />
        </HashRouter>
      </ConsoleProvider>
    </QueryClientProvider>
  );
}
