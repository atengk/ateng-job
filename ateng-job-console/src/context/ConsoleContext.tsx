/**
 * 控制台全局上下文：封装 /bootstrap 权限快照、多租户切换、双模主题偏好与 Toast 通知。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { adminApi, setTenantOverride } from '../api/client';
import type { BootstrapResponse, JobPermissionCode } from '../api/types';
import { ToastViewport, type ToastMessage } from '../components/ui/Toast';

export type ThemePreference = 'dark' | 'light' | 'system';

const THEME_STORAGE_KEY = 'ateng-job-theme';

function readInitialThemePreference(): ThemePreference {
  try {
    const params = new URLSearchParams(window.location.search);
    const urlTheme = params.get('theme');
    if (urlTheme === 'dark' || urlTheme === 'light') {
      return urlTheme;
    }
    const saved = window.localStorage.getItem(THEME_STORAGE_KEY);
    if (saved === 'dark' || saved === 'light' || saved === 'system') {
      return saved;
    }
  } catch {
    // 忽略受限环境下的 localStorage 读取异常
  }
  return 'dark';
}

function resolveEffectiveTheme(pref: ThemePreference): 'dark' | 'light' {
  if (pref === 'dark' || pref === 'light') {
    return pref;
  }
  return window.matchMedia?.('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

function applyThemeToDocument(pref: ThemePreference): void {
  const effective = resolveEffectiveTheme(pref);
  const meta = document.querySelector('meta[name="color-scheme"]');
  if (meta) {
    meta.setAttribute('content', pref === 'system' ? 'light dark' : pref);
  }
  document.documentElement.classList.toggle('dark', effective === 'dark');
  document.documentElement.style.colorScheme = effective;
}

export interface ConsoleContextValue {
  bootstrap: BootstrapResponse | undefined;
  loading: boolean;
  error: Error | null;
  refetchBootstrap: () => void;
  hasPermission: (permission: JobPermissionCode) => boolean;
  switchTenant: (tenantId: string) => void;
  themePreference: ThemePreference;
  effectiveTheme: 'dark' | 'light';
  setThemePreference: (pref: ThemePreference) => void;
  notify: (tone: ToastMessage['tone'], text: string) => void;
}

const ConsoleContext = createContext<ConsoleContextValue | null>(null);

export function ConsoleProvider({ children }: { children: ReactNode }) {
  const queryClient = useQueryClient();
  const [themePreference, setThemePrefState] = useState<ThemePreference>(readInitialThemePreference);
  const [effectiveTheme, setEffectiveTheme] = useState<'dark' | 'light'>(() =>
    resolveEffectiveTheme(readInitialThemePreference()),
  );
  const [toasts, setToasts] = useState<ToastMessage[]>([]);
  const toastSeq = useRef(0);

  const embedMode = useMemo(() => {
    const params = new URLSearchParams(window.location.search);
    return params.get('embed') === '1' || params.get('embed') === 'true';
  }, []);

  const bootstrapQuery = useQuery({
    queryKey: ['bootstrap'],
    queryFn: () => adminApi.fetchBootstrap(embedMode),
    staleTime: 60_000,
    retry: 1,
  });

  useEffect(() => {
    applyThemeToDocument(themePreference);
    setEffectiveTheme(resolveEffectiveTheme(themePreference));
    if (themePreference !== 'system' || !window.matchMedia) {
      return;
    }
    const mq = window.matchMedia('(prefers-color-scheme: dark)');
    const onChange = () => {
      applyThemeToDocument('system');
      setEffectiveTheme(mq.matches ? 'dark' : 'light');
    };
    mq.addEventListener('change', onChange);
    return () => mq.removeEventListener('change', onChange);
  }, [themePreference]);

  const setThemePreference = useCallback((pref: ThemePreference) => {
    setThemePrefState(pref);
    try {
      // 仅持久化非敏感主题偏好；严禁写入任何 Token 或身份信息
      if (pref === 'system') {
        window.localStorage.removeItem(THEME_STORAGE_KEY);
      } else {
        window.localStorage.setItem(THEME_STORAGE_KEY, pref);
      }
    } catch {
      // 忽略存储异常
    }
  }, []);

  const notify = useCallback((tone: ToastMessage['tone'], text: string) => {
    const id = ++toastSeq.current;
    setToasts((prev) => [...prev.slice(-3), { id, tone, text }]);
    window.setTimeout(() => {
      setToasts((prev) => prev.filter((item) => item.id !== id));
    }, 4500);
  }, []);

  const dismissToast = useCallback((id: number) => {
    setToasts((prev) => prev.filter((item) => item.id !== id));
  }, []);

  const permissionsSet = useMemo(
    () => new Set(bootstrapQuery.data?.principal?.permissions ?? []),
    [bootstrapQuery.data],
  );

  const hasPermission = useCallback(
    (permission: JobPermissionCode) => permissionsSet.has(permission),
    [permissionsSet],
  );

  const switchTenant = useCallback(
    (tenantId: string) => {
      setTenantOverride(tenantId);
      void queryClient.invalidateQueries();
      notify('info', `已切换租户域至 ${tenantId}`);
    },
    [queryClient, notify],
  );

  const value: ConsoleContextValue = {
    bootstrap: bootstrapQuery.data,
    loading: bootstrapQuery.isLoading,
    error: bootstrapQuery.error instanceof Error ? bootstrapQuery.error : null,
    refetchBootstrap: () => {
      void bootstrapQuery.refetch();
    },
    hasPermission,
    switchTenant,
    themePreference,
    effectiveTheme,
    setThemePreference,
    notify,
  };

  return (
    <ConsoleContext.Provider value={value}>
      {children}
      <ToastViewport items={toasts} onDismiss={dismissToast} />
    </ConsoleContext.Provider>
  );
}

export function useConsole(): ConsoleContextValue {
  const ctx = useContext(ConsoleContext);
  if (!ctx) {
    throw new Error('useConsole 必须在 ConsoleProvider 内部调用');
  }
  return ctx;
}
