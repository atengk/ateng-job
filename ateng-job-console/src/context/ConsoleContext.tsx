/**
 * 控制台全局上下文：封装 /bootstrap 权限快照、多租户切换、双模主题/主色/密度偏好、
 * 免登 iframe 桥接（首屏挂起防 401 风暴、内存闭包 Token 续期与路由同步通道）与 Toast 通知。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AdminApiError,
  adminApi,
  configureRequestHeaders,
  refreshAccessTokenSingleFlight,
  setAuthRefreshHandler,
  setMemoryAccessToken,
  setStandaloneUnauthorizedHandler,
  setTenantOverride,
  type AuthRefreshReason,
} from '../api/client';
import {
  applyStandaloneToken,
  clearStandaloneToken,
  normalizeBearerTokenInput,
  restoreStandaloneToken,
} from '../api/authSession';
import type { BootstrapResponse, JobPermissionCode } from '../api/types';
import { ToastViewport, type ToastAction, type ToastMessage } from '../components/ui/Toast';
import { syncServerTime } from '../utils/serverClock';
import {
  EMBED_HANDSHAKE_TIMEOUT_MS,
  applyDensityToDocument,
  applyPrimaryColorToDocument,
  readServerAllowedOrigins,
  resolveReadyTargetOrigins,
} from '../embed/consoleBridge';
import { isOriginAllowed, normalizeTrustedOrigin } from '../embed/origin';
import {
  DEFAULT_TENANT_HEADER_NAME,
  createEmbedMessage,
  parseEmbedMessage,
  sanitizeDensity,
  sanitizeExpiresAt,
  sanitizePrimaryColor,
  sanitizeRoutePath,
  sanitizeSidebarMode,
  sanitizeTenantHeaderName,
  sanitizeTenantId,
  sanitizeTheme,
  sanitizeToken,
  type EmbedAuthMode,
  type EmbedSidebarMode,
} from '../embed/protocol';

export type ThemePreference = 'dark' | 'light' | 'system';
export type EmbedHandshakeState = 'standalone' | 'awaiting_init' | 'ready' | 'timeout';

const THEME_STORAGE_KEY = 'ateng-job-theme';
const SIDEBAR_STORAGE_KEY = 'ateng-job-sidebar';

function readEmbedConfig(): { embedMode: boolean; embedAuthMode: EmbedAuthMode } {
  const params = new URLSearchParams(window.location.search);
  const embedMode = params.get('embed') === '1' || params.get('embed') === 'true';
  const embedAuthMode: EmbedAuthMode = params.get('auth') === 'cookie' ? 'cookie' : 'token';
  return { embedMode, embedAuthMode };
}

/**
 * 读取服务端注入的鉴权模式元数据（例如 server-static-token / server-access-token），
 * 用于独立态未持有令牌时直接展示访问令牌解锁页，避免首屏发出必败的 /bootstrap 401 探测。
 */
function readServerAuthMode(): string {
  const meta = document.querySelector('meta[name="ateng-job-auth-mode"]');
  return meta?.getAttribute('content')?.trim() ?? '';
}

function isStandaloneBearerAuthMode(authMode: string): boolean {
  return authMode === 'server-static-token' || authMode === 'server-access-token';
}

/**
 * 读取服务端注入的租户覆盖请求头元数据（<meta name="ateng-job-tenant-header">），
 * 使独立访问态及未显式指定 tenantHeaderName 的嵌入态自动对齐后端配置。
 */
function readServerTenantHeader(): string {
  const meta = document.querySelector('meta[name="ateng-job-tenant-header"]');
  return sanitizeTenantHeaderName(meta?.getAttribute('content')) ?? DEFAULT_TENANT_HEADER_NAME;
}

function readInitialSidebarMode(embedMode: boolean): EmbedSidebarMode {
  const params = new URLSearchParams(window.location.search);
  const urlSidebar = sanitizeSidebarMode(params.get('sidebar'));
  if (urlSidebar) {
    return urlSidebar;
  }
  if (!embedMode) {
    try {
      const saved = window.localStorage.getItem(SIDEBAR_STORAGE_KEY);
      if (saved === 'expanded' || saved === 'collapsed') {
        return saved;
      }
    } catch {
      // 忽略受限存储环境
    }
  }
  return 'expanded';
}

function readInitialThemePreference(embedMode: boolean): ThemePreference {
  try {
    const params = new URLSearchParams(window.location.search);
    const urlTheme = sanitizeTheme(params.get('theme'));
    if (urlTheme) {
      return urlTheme;
    }
    if (!embedMode) {
      const saved = window.localStorage.getItem(THEME_STORAGE_KEY);
      if (saved === 'dark' || saved === 'light') {
        return saved;
      }
    }
  } catch {
    // 忽略受限环境下的 localStorage 读取异常
  }
  return 'system';
}

function readSystemTheme(): 'dark' | 'light' {
  return window.matchMedia?.('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

function resolveEffectiveTheme(pref: ThemePreference): 'dark' | 'light' {
  if (pref === 'dark' || pref === 'light') {
    return pref;
  }
  return readSystemTheme();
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

function extractCurrentRoutePath(): string {
  const rawHash = window.location.hash.replace(/^#/, '');
  return sanitizeRoutePath(rawHash) ?? '/overview';
}

export interface NotifyOptions {
  action?: ToastAction;
  durationMs?: number;
}

export interface ConsoleContextValue {
  bootstrap: BootstrapResponse | undefined;
  loading: boolean;
  error: Error | null;
  refetchBootstrap: () => void;
  hasPermission: (permission: JobPermissionCode) => boolean;
  switchTenant: (tenantId: string) => void;
  tenantChangeSeq: number;
  globalWorkerGroup: string;
  setGlobalWorkerGroup: (workerGroup: string) => void;
  availableWorkerGroups: string[];
  enableWorkerGroupDiscovery: () => void;
  themePreference: ThemePreference;
  effectiveTheme: 'dark' | 'light';
  systemTheme: 'dark' | 'light';
  setThemePreference: (pref: ThemePreference) => void;
  sidebarMode: EmbedSidebarMode;
  setSidebarMode: (mode: EmbedSidebarMode) => void;
  notify: (tone: ToastMessage['tone'], text: string, options?: NotifyOptions) => void;
  embedMode: boolean;
  embedAuthMode: EmbedAuthMode;
  handshakeState: EmbedHandshakeState;
  retryEmbedHandshake: () => void;
  pendingNavigatePath: string | null;
  consumePendingNavigatePath: () => void;
  reportRouteChange: (path: string, search: string) => void;
  standaloneTokenActive: boolean;
  standaloneAuthRequired: boolean;
  standaloneAuthNotice: string | null;
  unlockStandaloneToken: (rawToken: string, rememberInTab: boolean) => Promise<void>;
  logoutStandaloneToken: () => void;
}

const ConsoleContext = createContext<ConsoleContextValue | null>(null);

export function ConsoleProvider({ children }: { children: ReactNode }) {
  const queryClient = useQueryClient();
  const { embedMode, embedAuthMode } = useMemo(readEmbedConfig, []);
  const serverAuthMode = useMemo(readServerAuthMode, []);
  const serverTenantHeader = useMemo(() => {
    const resolved = readServerTenantHeader();
    // 同步初始化默认请求头配置，确保独立态与 cookie 嵌入态首屏即对齐服务端租户头名
    configureRequestHeaders({ fallbackTenantHeaderName: resolved });
    return resolved;
  }, []);
  const allowedOrigins = useMemo(() => (embedMode ? readServerAllowedOrigins() : []), [embedMode]);

  const [themePreference, setThemePrefState] = useState<ThemePreference>(() =>
    readInitialThemePreference(embedMode),
  );
  const [systemTheme, setSystemTheme] = useState<'dark' | 'light'>(readSystemTheme);
  const [effectiveTheme, setEffectiveTheme] = useState<'dark' | 'light'>(() =>
    resolveEffectiveTheme(readInitialThemePreference(embedMode)),
  );
  const [sidebarMode, setSidebarModeState] = useState<EmbedSidebarMode>(() =>
    readInitialSidebarMode(embedMode),
  );
  const [globalWorkerGroup, setGlobalWorkerGroupState] = useState<string>('');
  const [tenantChangeSeq, setTenantChangeSeq] = useState(0);
  const [handshakeState, setHandshakeState] = useState<EmbedHandshakeState>(() => {
    if (!embedMode) return 'standalone';
    // 同源 ?embed=1&auth=cookie 允许直接通过 Cookie 放行 /bootstrap
    return embedAuthMode === 'cookie' ? 'ready' : 'awaiting_init';
  });
  const [handshakeAttempt, setHandshakeAttempt] = useState(0);
  const [hostOriginReadySeq, setHostOriginReadySeq] = useState(0);
  const [pendingNavigatePath, setPendingNavigatePath] = useState<string | null>(null);
  const [toasts, setToasts] = useState<ToastMessage[]>([]);
  // 独立态初始化阶段同步尝试从当前标签页 sessionStorage 恢复令牌（嵌入态严格短路，零存储触碰）
  const [standaloneTokenActive, setStandaloneTokenActive] = useState<boolean>(
    () => restoreStandaloneToken(embedMode).active,
  );
  const [standaloneSessionExpired, setStandaloneSessionExpired] = useState(false);
  const [standaloneAuthNotice, setStandaloneAuthNotice] = useState<string | null>(null);
  const standaloneTokenActiveRef = useRef(standaloneTokenActive);
  standaloneTokenActiveRef.current = standaloneTokenActive;

  const toastSeq = useRef(0);
  const toastTimersRef = useRef<Map<number, { timerId: number | null; remainingMs: number; startedAt: number }>>(
    new Map(),
  );
  const refreshSeq = useRef(0);
  const activeHostOriginRef = useRef<string | null>(null);
  const lastSentCapabilitiesKeyRef = useRef<string | null>(null);
  const hasInitializedRef = useRef(false);
  const expiryTimerRef = useRef<number | null>(null);
  const handshakeTimerRef = useRef<number | null>(null);
  const pendingRefreshResolversRef = useRef<Map<string, (token: string | null) => void>>(new Map());

  // 1. 初始化 URL 参数驱动的视觉主色与布局密度（避免首帧闪烁）
  useEffect(() => {
    const params = new URLSearchParams(window.location.search);
    applyPrimaryColorToDocument(params.get('primaryColor'));
    applyDensityToDocument(params.get('density'));
  }, []);

  const clearExpiryTimer = useCallback(() => {
    if (expiryTimerRef.current !== null) {
      window.clearTimeout(expiryTimerRef.current);
      expiryTimerRef.current = null;
    }
  }, []);

  const clearHandshakeTimer = useCallback(() => {
    if (handshakeTimerRef.current !== null) {
      window.clearTimeout(handshakeTimerRef.current);
      handshakeTimerRef.current = null;
    }
  }, []);

  const resolveAllPendingRefreshes = useCallback((token: string | null) => {
    for (const resolve of pendingRefreshResolversRef.current.values()) {
      resolve(token);
    }
    pendingRefreshResolversRef.current.clear();
  }, []);

  const scheduleExpiryRefresh = useCallback(
    (expiresAt: number | undefined | null) => {
      clearExpiryTimer();
      if (!embedMode || embedAuthMode !== 'token' || !expiresAt) {
        return;
      }
      const remaining = expiresAt - Date.now();
      const leadMs = Math.min(30_000, Math.max(1_000, Math.floor(Math.max(remaining, 0) * 0.2)));
      const delay = Math.max(200, remaining - leadMs);
      expiryTimerRef.current = window.setTimeout(() => {
        void refreshAccessTokenSingleFlight('expiring');
      }, delay);
    },
    [clearExpiryTimer, embedAuthMode, embedMode],
  );

  // 2. 注册宿主静默续期处理器（仅嵌入 Token 模式且已完成宿主起源锁定后生效）
  useEffect(() => {
    if (!embedMode || embedAuthMode !== 'token') {
      setAuthRefreshHandler(null);
      return;
    }
    const handler = (reason: AuthRefreshReason): Promise<string | null> => {
      const targetOrigin = activeHostOriginRef.current;
      if (!targetOrigin || window.parent === window) {
        return Promise.resolve(null);
      }
      const requestId = `req-${++refreshSeq.current}`;
      return new Promise<string | null>((resolve) => {
        const timer = window.setTimeout(() => {
          pendingRefreshResolversRef.current.delete(requestId);
          resolve(null);
        }, EMBED_HANDSHAKE_TIMEOUT_MS);
        pendingRefreshResolversRef.current.set(requestId, (token) => {
          window.clearTimeout(timer);
          resolve(token);
        });
        window.parent.postMessage(
          createEmbedMessage('AUTH_REFRESH_REQUEST', { reason, requestId }),
          targetOrigin,
        );
      });
    };
    setAuthRefreshHandler(handler);
    return () => {
      setAuthRefreshHandler(null);
      clearExpiryTimer();
      resolveAllPendingRefreshes(null);
    };
  }, [clearExpiryTimer, embedAuthMode, embedMode, resolveAllPendingRefreshes]);

  const clearToastTimer = useCallback((id: number) => {
    const entry = toastTimersRef.current.get(id);
    if (entry?.timerId !== null && entry?.timerId !== undefined) {
      window.clearTimeout(entry.timerId);
    }
    toastTimersRef.current.delete(id);
  }, []);

  const scheduleToastDismiss = useCallback(
    (id: number, delayMs: number) => {
      const prev = toastTimersRef.current.get(id);
      if (prev?.timerId !== null && prev?.timerId !== undefined) {
        window.clearTimeout(prev.timerId);
      }
      const timerId = window.setTimeout(() => {
        toastTimersRef.current.delete(id);
        setToasts((items) => items.filter((item) => item.id !== id));
      }, delayMs);
      toastTimersRef.current.set(id, {
        timerId,
        remainingMs: delayMs,
        startedAt: Date.now(),
      });
    },
    [],
  );

  const notify = useCallback(
    (tone: ToastMessage['tone'], text: string, options?: NotifyOptions) => {
      const id = ++toastSeq.current;
      const durationMs =
        options?.durationMs ?? (tone === 'error' ? 7_000 : options?.action ? 6_000 : 4_500);
      setToasts((prev) => {
        const next = [...prev.slice(-3), { id, tone, text, action: options?.action }];
        return next;
      });
      scheduleToastDismiss(id, durationMs);
    },
    [scheduleToastDismiss],
  );

  const handleToastPauseChange = useCallback(
    (id: number, paused: boolean) => {
      const entry = toastTimersRef.current.get(id);
      if (!entry) return;
      if (paused) {
        if (entry.timerId !== null) {
          window.clearTimeout(entry.timerId);
          const elapsed = Date.now() - entry.startedAt;
          entry.timerId = null;
          entry.remainingMs = Math.max(1_200, entry.remainingMs - elapsed);
        }
      } else if (entry.timerId === null) {
        scheduleToastDismiss(id, entry.remainingMs);
      }
    },
    [scheduleToastDismiss],
  );

  useEffect(() => {
    return () => {
      for (const entry of toastTimersRef.current.values()) {
        if (entry.timerId !== null) {
          window.clearTimeout(entry.timerId);
        }
      }
      toastTimersRef.current.clear();
    };
  }, []);

  const setSidebarMode = useCallback(
    (mode: EmbedSidebarMode) => {
      setSidebarModeState(mode);
      if (!embedMode && (mode === 'expanded' || mode === 'collapsed')) {
        try {
          window.localStorage.setItem(SIDEBAR_STORAGE_KEY, mode);
        } catch {
          // 忽略受限存储环境
        }
      }
    },
    [embedMode],
  );

  const setGlobalWorkerGroup = useCallback((workerGroup: string) => {
    setGlobalWorkerGroupState(workerGroup.trim());
  }, []);

  const applyEmbedAppearance = useCallback(
    (payload: { theme?: unknown; primaryColor?: unknown; density?: unknown; sidebar?: unknown }) => {
      const nextTheme = sanitizeTheme(payload.theme);
      if (nextTheme) {
        setThemePrefState(nextTheme);
        applyThemeToDocument(nextTheme);
        setEffectiveTheme(nextTheme);
      }
      const nextPrimary = sanitizePrimaryColor(payload.primaryColor);
      if (nextPrimary) {
        applyPrimaryColorToDocument(nextPrimary);
      }
      const nextDensity = sanitizeDensity(payload.density);
      if (nextDensity) {
        applyDensityToDocument(nextDensity);
      }
      const nextSidebar = sanitizeSidebarMode(payload.sidebar);
      if (nextSidebar) {
        setSidebarMode(nextSidebar);
      }
    },
    [],
  );

  // 3. 嵌入态跨窗口消息监听与 READY 握手（严守 window.parent + 精确起源白名单）
  useEffect(() => {
    if (!embedMode) {
      return;
    }
    const onMessage = (event: MessageEvent) => {
      if (event.source !== window.parent || !isOriginAllowed(event, allowedOrigins)) {
        return;
      }
      const msg = parseEmbedMessage(event.data);
      if (!msg) {
        return;
      }
      const verifiedOrigin = normalizeTrustedOrigin(event.origin);
      if (!verifiedOrigin) {
        return;
      }

      if (msg.type === 'INIT') {
        activeHostOriginRef.current = verifiedOrigin;
        // 每次新 INIT 握手均清空能力位去重缓存，确保宿主重连复用 iframe 时能重新收到最新 CAPABILITIES
        lastSentCapabilitiesKeyRef.current = null;
        setHostOriginReadySeq((v) => v + 1);
        clearHandshakeTimer();
        // 先应用宿主自定义认证头与租户覆盖头（非法字段自动防御性回落默认值，tenantHeaderName 缺省回落服务端 meta）
        configureRequestHeaders({
          authHeaderName: msg.payload.authHeaderName,
          authHeaderPrefix: msg.payload.authHeaderPrefix,
          tenantHeaderName: msg.payload.tenantHeaderName,
          fallbackTenantHeaderName: serverTenantHeader,
        });
        // 同源 auth=cookie 模式严格依赖浏览器同源 Cookie，不混用 Bearer 令牌
        const token = embedAuthMode === 'token' ? sanitizeToken(msg.payload.accessToken) : undefined;
        const expiresAt = sanitizeExpiresAt(msg.payload.expiresAt);
        if (token) {
          setMemoryAccessToken(token, expiresAt ?? null);
          scheduleExpiryRefresh(expiresAt);
        }
        const tenantId = sanitizeTenantId(msg.payload.tenantId);
        if (tenantId) {
          setTenantOverride(tenantId);
        }
        applyEmbedAppearance(msg.payload);
        const initialPath = sanitizeRoutePath(msg.payload.initialPath);
        if (initialPath) {
          setPendingNavigatePath(initialPath);
        }
        const wasAlreadyInitialized = hasInitializedRef.current;
        hasInitializedRef.current = true;
        setHandshakeState('ready');
        // Cookie 模式下可能已提前拉取 bootstrap，或宿主重复下发 INIT 时强制刷新权限与租户上下文
        if (embedAuthMode === 'cookie' || wasAlreadyInitialized) {
          void queryClient.invalidateQueries();
        }
        return;
      }

      // 非 INIT 消息必须已完成合法握手且严格匹配锁定的唯一宿主起源
      if (!activeHostOriginRef.current || verifiedOrigin !== activeHostOriginRef.current) {
        return;
      }

      if (msg.type === 'AUTH_TOKEN') {
        if (embedAuthMode !== 'token') {
          return;
        }
        const token = sanitizeToken(msg.payload.accessToken);
        if (!token) {
          return;
        }
        const expiresAt = sanitizeExpiresAt(msg.payload.expiresAt);
        setMemoryAccessToken(token, expiresAt ?? null);
        scheduleExpiryRefresh(expiresAt);
        // 切账号时允许随 AUTH_TOKEN 原子更新租户域，防止新令牌配旧 X-Tenant-Id 产生瞬态 403
        const nextTenantId = sanitizeTenantId(msg.payload.tenantId);
        if (nextTenantId) {
          setTenantOverride(nextTenantId);
        }
        const reqId = typeof msg.payload.requestId === 'string' ? msg.payload.requestId : undefined;
        let hadPending = false;
        if (reqId) {
          const resolver = pendingRefreshResolversRef.current.get(reqId);
          if (resolver) {
            hadPending = true;
            pendingRefreshResolversRef.current.delete(reqId);
            resolver(token);
          }
        } else if (pendingRefreshResolversRef.current.size > 0) {
          // 仅在宿主主动推送且未携带 requestId 时唤醒当前挂起续期
          hadPending = true;
          resolveAllPendingRefreshes(token);
        }
        // 挂起续期仅刷新 bootstrap 权限快照，避免打断正在重放的业务请求；宿主主动换号推送则全量刷新
        if (hadPending) {
          void queryClient.invalidateQueries({ queryKey: ['bootstrap'] });
        } else {
          void queryClient.invalidateQueries();
        }
        return;
      }

      if (msg.type === 'THEME_CHANGE') {
        applyEmbedAppearance(msg.payload);
        return;
      }

      if (msg.type === 'TENANT_CHANGE') {
        const tenantId = sanitizeTenantId(msg.payload.tenantId);
        if (!tenantId) {
          return;
        }
        setTenantOverride(tenantId);
        void queryClient.invalidateQueries();
        notify('info', `已切换租户域至 ${tenantId}`);
        return;
      }

      if (msg.type === 'NAVIGATE') {
        const safePath = sanitizeRoutePath(msg.payload.path);
        if (safePath) {
          setPendingNavigatePath(safePath);
        }
      }
    };

    window.addEventListener('message', onMessage);

    // 发送 READY（严格定向到经服务端白名单核准的起源，绝不传 '*'）
    if (window.parent !== window) {
      const readyPayload = createEmbedMessage('READY', {
        version: import.meta.env.VITE_APP_VERSION || '0.1.0',
        currentPath: extractCurrentRoutePath(),
        authMode: embedAuthMode,
      });
      const targets = resolveReadyTargetOrigins(allowedOrigins);
      for (const origin of targets) {
        window.parent.postMessage(readyPayload, origin);
      }
    }

    if (embedAuthMode === 'token' && activeHostOriginRef.current === null) {
      setHandshakeState('awaiting_init');
      clearHandshakeTimer();
      handshakeTimerRef.current = window.setTimeout(() => {
        if (activeHostOriginRef.current === null) {
          setHandshakeState('timeout');
        }
      }, EMBED_HANDSHAKE_TIMEOUT_MS);
    }

    return () => {
      window.removeEventListener('message', onMessage);
      clearHandshakeTimer();
    };
  }, [
    allowedOrigins,
    applyEmbedAppearance,
    clearHandshakeTimer,
    embedAuthMode,
    embedMode,
    handshakeAttempt,
    notify,
    queryClient,
    resolveAllPendingRefreshes,
    scheduleExpiryRefresh,
    serverTenantHeader,
  ]);

  const retryEmbedHandshake = useCallback(() => {
    activeHostOriginRef.current = null;
    lastSentCapabilitiesKeyRef.current = null;
    hasInitializedRef.current = false;
    setHandshakeState('awaiting_init');
    setHandshakeAttempt((v) => v + 1);
  }, []);

  // 2b. 注册独立态 401 会话失效处理器：业务接口遇令牌吊销或过期立即清理凭证并回落解锁页
  useEffect(() => {
    if (embedMode) {
      setStandaloneUnauthorizedHandler(null);
      return;
    }
    const handleUnauthorized = () => {
      if (!standaloneTokenActiveRef.current) {
        return;
      }
      clearStandaloneToken(false);
      setTenantOverride(null);
      standaloneTokenActiveRef.current = false;
      setStandaloneTokenActive(false);
      setStandaloneSessionExpired(true);
      setStandaloneAuthNotice('当前会话令牌已失效或已被吊销，请重新输入访问令牌。');
      queryClient.clear();
    };
    setStandaloneUnauthorizedHandler(handleUnauthorized);
    return () => {
      setStandaloneUnauthorizedHandler(null);
    };
  }, [embedMode, queryClient]);

  const requiresPreBootstrapToken =
    !embedMode && isStandaloneBearerAuthMode(serverAuthMode) && !standaloneTokenActive;

  const bootstrapEnabled =
    (!embedMode && !requiresPreBootstrapToken && !standaloneSessionExpired) ||
    embedAuthMode === 'cookie' ||
    handshakeState === 'ready';

  const bootstrapQuery = useQuery({
    queryKey: ['bootstrap'],
    queryFn: () => adminApi.fetchBootstrap(embedMode),
    enabled: bootstrapEnabled,
    staleTime: 60_000,
    retry: (failureCount, error) => {
      // 独立态未认证（401）直接进入令牌解锁页，避免无意义重试风暴
      if (!embedMode && error instanceof AdminApiError && error.status === 401) {
        return false;
      }
      return failureCount < 1;
    },
  });

  // 嵌入态完成宿主起源锁定且 /bootstrap 返回能力位后，定向向宿主透出 CAPABILITIES（兼容 cookie 模式先拉取后 INIT 时序，同值去重）
  useEffect(() => {
    const targetOrigin = activeHostOriginRef.current;
    const rawCapabilities = bootstrapQuery.data?.capabilities;
    if (!embedMode || !targetOrigin || !rawCapabilities || window.parent === window) {
      return;
    }
    const payload = {
      logSearch: Boolean(rawCapabilities.logSearch),
      celExpression: Boolean(rawCapabilities.celExpression),
    };
    const dedupKey = `${targetOrigin}:${payload.logSearch}:${payload.celExpression}`;
    if (lastSentCapabilitiesKeyRef.current === dedupKey) {
      return;
    }
    lastSentCapabilitiesKeyRef.current = dedupKey;
    window.parent.postMessage(createEmbedMessage('CAPABILITIES', payload), targetOrigin);
  }, [embedMode, hostOriginReadySeq, bootstrapQuery.data]);

  const standaloneAuthRequired =
    !embedMode &&
    (requiresPreBootstrapToken ||
      standaloneSessionExpired ||
      (bootstrapQuery.isError &&
        bootstrapQuery.error instanceof AdminApiError &&
        bootstrapQuery.error.status === 401));

  // 若独立态携带的旧令牌已失效（401），立即清理内存与 sessionStorage 并提示重新解锁
  useEffect(() => {
    if (standaloneAuthRequired && standaloneTokenActive) {
      clearStandaloneToken(false);
      setStandaloneTokenActive(false);
      setStandaloneAuthNotice('当前会话令牌已失效或已被吊销，请重新输入访问令牌。');
    }
  }, [standaloneAuthRequired, standaloneTokenActive]);

  const unlockStandaloneToken = useCallback(
    async (rawToken: string, rememberInTab: boolean) => {
      if (embedMode) {
        return;
      }
      const normalized = normalizeBearerTokenInput(rawToken);
      if (normalized.length === 0) {
        throw new Error('请输入有效的访问令牌');
      }
      // 1. 先仅写入内存闭包发起 /bootstrap 真实校验，验证通过后再按勾选状态决定是否落 sessionStorage
      setMemoryAccessToken(normalized);
      try {
        const data = await adminApi.fetchBootstrap(false);
        applyStandaloneToken(normalized, rememberInTab, false);
        setStandaloneTokenActive(true);
        setStandaloneSessionExpired(false);
        setStandaloneAuthNotice(null);
        queryClient.setQueryData(['bootstrap'], data);
        void queryClient.invalidateQueries({
          predicate: (query) => query.queryKey[0] !== 'bootstrap',
        });
      } catch (err) {
        clearStandaloneToken(false);
        setStandaloneTokenActive(false);
        if (err instanceof AdminApiError && err.status === 401) {
          throw new Error('访问令牌无效或已过期，请核对后重试');
        }
        throw err instanceof Error ? err : new Error('无法连接控制面 /bootstrap 接口');
      }
    },
    [embedMode, queryClient],
  );

  const logoutStandaloneToken = useCallback(() => {
    if (embedMode) {
      return;
    }
    clearStandaloneToken(false);
    setTenantOverride(null);
    setStandaloneTokenActive(false);
    setStandaloneSessionExpired(false);
    setStandaloneAuthNotice(null);
    queryClient.clear();
    if (!isStandaloneBearerAuthMode(serverAuthMode)) {
      void bootstrapQuery.refetch();
    }
    notify('info', '已清除当前访问令牌');
  }, [bootstrapQuery, embedMode, notify, queryClient, serverAuthMode]);

  useEffect(() => {
    applyThemeToDocument(themePreference);
    setEffectiveTheme(resolveEffectiveTheme(themePreference));
    if (!window.matchMedia) {
      return;
    }
    const mq = window.matchMedia('(prefers-color-scheme: dark)');
    const onChange = () => {
      const nextSys = mq.matches ? 'dark' : 'light';
      setSystemTheme(nextSys);
      if (themePreference === 'system') {
        applyThemeToDocument('system');
        setEffectiveTheme(nextSys);
      }
    };
    mq.addEventListener('change', onChange);
    return () => mq.removeEventListener('change', onChange);
  }, [themePreference]);

  // 独立访问态下监听其他标签页的主题覆盖变更，保持实时同步
  useEffect(() => {
    if (embedMode) {
      return;
    }
    const onStorage = (event: StorageEvent) => {
      if (event.key !== THEME_STORAGE_KEY) {
        return;
      }
      const next: ThemePreference =
        event.newValue === 'light' || event.newValue === 'dark' ? event.newValue : 'system';
      setThemePrefState(next);
    };
    window.addEventListener('storage', onStorage);
    return () => window.removeEventListener('storage', onStorage);
  }, [embedMode]);

  const setThemePreference = useCallback(
    (pref: ThemePreference) => {
      setThemePrefState(pref);
      if (embedMode) {
        return;
      }
      try {
        // 仅在独立访问态持久化非敏感主题偏好；严禁写入任何 Token 或身份信息
        if (pref === 'system') {
          window.localStorage.removeItem(THEME_STORAGE_KEY);
        } else {
          window.localStorage.setItem(THEME_STORAGE_KEY, pref);
        }
      } catch {
        // 忽略存储异常
      }
    },
    [embedMode],
  );

  const dismissToast = useCallback(
    (id: number) => {
      clearToastTimer(id);
      setToasts((prev) => prev.filter((item) => item.id !== id));
    },
    [clearToastTimer],
  );

  const permissionsSet = useMemo(
    () => new Set(bootstrapQuery.data?.principal?.permissions ?? []),
    [bootstrapQuery.data],
  );

  const hasPermission = useCallback(
    (permission: JobPermissionCode) => permissionsSet.has(permission),
    [permissionsSet],
  );

  // 同步后端权威时钟偏移（消除浏览器时钟漂移对相对时间的影响）
  useEffect(() => {
    if (bootstrapQuery.data?.serverTimeMs) {
      syncServerTime(bootstrapQuery.data.serverTimeMs);
    }
  }, [bootstrapQuery.data?.serverTimeMs]);

  // 聚合当前主体可见的全部 WorkerGroup 候选清单（按需在 ConsoleShell 渲染或显式触发时才拉取，避免裸 ConsoleProvider 挂载额外请求）
  const [workerGroupsDiscoveryActive, setWorkerGroupsDiscoveryActive] = useState(false);
  const canRead = permissionsSet.has('ateng-job:read');
  const workerGroupsDiscoveryQuery = useQuery({
    queryKey: ['console-worker-groups', bootstrapQuery.data?.tenantScope?.current ?? 'default'],
    queryFn: async () => {
      const [nodesRes, handlersRes] = await Promise.allSettled([
        adminApi.listNodes({ page: 1, size: 100 }),
        adminApi.listHandlers(),
      ]);
      const groups = new Set<string>();
      if (nodesRes.status === 'fulfilled') {
        for (const item of nodesRes.value.items ?? []) {
          if (item.workerGroup) groups.add(item.workerGroup);
        }
      }
      if (handlersRes.status === 'fulfilled') {
        for (const item of handlersRes.value ?? []) {
          if (item.workerGroup) groups.add(item.workerGroup);
        }
      }
      return Array.from(groups).sort();
    },
    enabled:
      workerGroupsDiscoveryActive &&
      Boolean(bootstrapQuery.data) &&
      canRead &&
      (bootstrapQuery.data?.principal?.allowedWorkerGroups?.length ?? 0) === 0,
    staleTime: 30_000,
    retry: false,
  });

  const enableWorkerGroupDiscovery = useCallback(() => {
    setWorkerGroupsDiscoveryActive(true);
  }, []);

  const availableWorkerGroups = useMemo(() => {
    const allowed = bootstrapQuery.data?.principal?.allowedWorkerGroups ?? [];
    if (allowed.length > 0) {
      return [...allowed].sort();
    }
    const merged = new Set<string>(workerGroupsDiscoveryQuery.data ?? []);
    if (globalWorkerGroup) {
      merged.add(globalWorkerGroup);
    }
    return Array.from(merged).sort();
  }, [bootstrapQuery.data?.principal?.allowedWorkerGroups, globalWorkerGroup, workerGroupsDiscoveryQuery.data]);

  // 若切换令牌导致原全局工作组超出主体数据域，自动回落为“全部工作组”
  useEffect(() => {
    const allowed = bootstrapQuery.data?.principal?.allowedWorkerGroups ?? [];
    if (allowed.length > 0 && globalWorkerGroup && !allowed.includes(globalWorkerGroup)) {
      setGlobalWorkerGroupState('');
    }
  }, [bootstrapQuery.data?.principal?.allowedWorkerGroups, globalWorkerGroup]);

  const switchTenant = useCallback(
    (tenantId: string) => {
      setTenantOverride(tenantId);
      setTenantChangeSeq((seq) => seq + 1);
      void queryClient.invalidateQueries();
      notify('info', `已切换租户域至 ${tenantId}`);
    },
    [queryClient, notify],
  );

  const consumePendingNavigatePath = useCallback(() => {
    setPendingNavigatePath(null);
  }, []);

  const reportRouteChange = useCallback(
    (path: string, search: string) => {
      const targetOrigin = activeHostOriginRef.current;
      if (!embedMode || !targetOrigin || window.parent === window) {
        return;
      }
      const safePath = sanitizeRoutePath(`${path}${search}`);
      if (!safePath) {
        return;
      }
      const qIdx = safePath.indexOf('?');
      window.parent.postMessage(
        createEmbedMessage('ROUTE_CHANGE', {
          path: qIdx >= 0 ? safePath.slice(0, qIdx) : safePath,
          search: qIdx >= 0 ? safePath.slice(qIdx) : '',
        }),
        targetOrigin,
      );
    },
    [embedMode],
  );

  const value: ConsoleContextValue = {
    bootstrap: bootstrapQuery.data,
    loading: bootstrapEnabled ? bootstrapQuery.isLoading : handshakeState === 'awaiting_init',
    error: bootstrapQuery.error instanceof Error ? bootstrapQuery.error : null,
    refetchBootstrap: () => {
      void bootstrapQuery.refetch();
    },
    hasPermission,
    switchTenant,
    tenantChangeSeq,
    globalWorkerGroup,
    setGlobalWorkerGroup,
    availableWorkerGroups,
    enableWorkerGroupDiscovery,
    themePreference,
    effectiveTheme,
    systemTheme,
    setThemePreference,
    sidebarMode,
    setSidebarMode,
    notify,
    embedMode,
    embedAuthMode,
    handshakeState,
    retryEmbedHandshake,
    pendingNavigatePath,
    consumePendingNavigatePath,
    reportRouteChange,
    standaloneTokenActive,
    standaloneAuthRequired,
    standaloneAuthNotice,
    unlockStandaloneToken,
    logoutStandaloneToken,
  };

  return (
    <ConsoleContext.Provider value={value}>
      {children}
      <ToastViewport items={toasts} onDismiss={dismissToast} onPauseChange={handleToastPauseChange} />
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
