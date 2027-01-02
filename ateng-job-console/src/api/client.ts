/**
 * 控制面 API 请求封装：基于浏览器原生 fetch()、内存态 Token 闭包与 RFC 9457 错误归一化。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import {
  DEFAULT_AUTH_HEADER_NAME,
  DEFAULT_AUTH_HEADER_PREFIX,
  DEFAULT_TENANT_HEADER_NAME,
  sanitizeAuthHeaderName,
  sanitizeAuthHeaderPrefix,
  sanitizeTenantHeaderName,
} from '../embed/protocol';
import { syncServerTime } from '../utils/serverClock';
import type {
  AccessTokenItemResponse,
  AccessTokenListResponse,
  AccessTokenStatus,
  BatchToggleDefinitionsResponse,
  BootstrapResponse,
  CalendarExportResponse,
  CancelByBizKeyRequest,
  CancelByBizKeyResponse,
  CancelExecutionResponse,
  CleanupOfflineNodesResponse,
  CancelWorkflowRunByBizKeyRequest,
  CancelWorkflowRunByBizKeyResponse,
  CancelWorkflowRunResponse,
  CreateAccessTokenRequest,
  CreateAccessTokenResponse,
  CreateCalendarRequest,
  CreateDefinitionRequest,
  CreateWorkflowRequest,
  CronPreviewRequest,
  CronPreviewResponse,
  DefinitionRevisionAction,
  DefinitionRevisionDetailResponse,
  DefinitionRevisionSummaryResponse,
  DefinitionSchemaResponse,
  ExclusionCalendarResponse,
  ExecutionChildrenResponse,
  ExecutionKind,
  ExecutionLogPageResponse,
  ExecutionShardsResponse,
  HandlerSummaryResponse,
  ImportCalendarsRequest,
  ImportCalendarsResponse,
  JobDefinitionResponse,
  JobExecutionResponse,
  JobExecutionStatus,
  LogLevel,
  LogSearchHitResponse,
  OverviewMetricsResponse,
  PageResult,
  ProblemDetail,
  RerunExecutionRequest,
  RerunExecutionResponse,
  ResumeShardingExecutionRequest,
  ResumeShardingExecutionResponse,
  ResumeWorkflowRunRequest,
  ResumeWorkflowRunResponse,
  RollbackDefinitionRequest,
  RollbackDefinitionResponse,
  RollbackWorkflowRequest,
  RollbackWorkflowResponse,
  ToggleWorkflowRequest,
  TriggerDefinitionRequest,
  TriggerSource,
  TriggerWorkflowApiRequest,
  UpdateAccessTokenRequest,
  UpdateCalendarRequest,
  UpdateDefinitionRequest,
  UpdateWorkflowRequest,
  ValidateWorkflowDagRequest,
  ValidateWorkflowDagResponse,
  WorkerNodeDetailResponse,
  WorkerNodeResponse,
  WorkerNodeStatus,
  WorkflowDefinitionResponse,
  WorkflowRevisionAction,
  WorkflowRevisionDetailResponse,
  WorkflowRevisionSummaryResponse,
  WorkflowRunDetailResponse,
  WorkflowRunResponse,
  WorkflowRunStatus,
} from './types';

// ===== 内存态会话上下文（严禁写入 localStorage / sessionStorage / Cookie） =====

export type AuthRefreshReason = 'expiring' | 'unauthorized';
export type AuthRefreshHandler = (reason: AuthRefreshReason) => Promise<string | null>;
export type StandaloneUnauthorizedHandler = () => void;

let memoryAccessToken: string | null = null;
let memoryTokenExpiresAt: number | null = null;
let memoryTenantOverride: string | null = null;
let runtimeApiPrefix: string | null = null;
let authRefreshHandler: AuthRefreshHandler | null = null;
let standaloneUnauthorizedHandler: StandaloneUnauthorizedHandler | null = null;
let inFlightRefreshPromise: Promise<string | null> | null = null;

export interface RequestHeaderConfig {
  authHeaderName: string;
  authHeaderPrefix: string;
  tenantHeaderName: string;
}

const DEFAULT_REQUEST_HEADERS: RequestHeaderConfig = {
  authHeaderName: DEFAULT_AUTH_HEADER_NAME,
  authHeaderPrefix: DEFAULT_AUTH_HEADER_PREFIX,
  tenantHeaderName: DEFAULT_TENANT_HEADER_NAME,
};

let memoryRequestHeaders: RequestHeaderConfig = { ...DEFAULT_REQUEST_HEADERS };

/**
 * 配置内存态认证头名、前缀与租户覆盖头名（非法值或同名冲突防御性回落安全默认值）。
 */
export function configureRequestHeaders(options: {
  authHeaderName?: unknown;
  authHeaderPrefix?: unknown;
  tenantHeaderName?: unknown;
  fallbackTenantHeaderName?: string;
}): RequestHeaderConfig {
  const safeFallbackTenant =
    sanitizeTenantHeaderName(options.fallbackTenantHeaderName) ?? DEFAULT_TENANT_HEADER_NAME;
  let nextAuthName = sanitizeAuthHeaderName(options.authHeaderName) ?? DEFAULT_AUTH_HEADER_NAME;
  const nextAuthPrefix =
    options.authHeaderPrefix !== undefined
      ? (sanitizeAuthHeaderPrefix(options.authHeaderPrefix) ?? DEFAULT_AUTH_HEADER_PREFIX)
      : DEFAULT_AUTH_HEADER_PREFIX;
  let nextTenantName = sanitizeTenantHeaderName(options.tenantHeaderName) ?? safeFallbackTenant;

  // 防御性避免认证头与租户头大小写无关同名冲突导致互相覆盖
  if (nextAuthName.toLowerCase() === nextTenantName.toLowerCase()) {
    if (options.tenantHeaderName !== undefined && safeFallbackTenant.toLowerCase() !== nextAuthName.toLowerCase()) {
      nextTenantName = safeFallbackTenant;
    } else if (DEFAULT_TENANT_HEADER_NAME.toLowerCase() !== nextAuthName.toLowerCase()) {
      nextTenantName = DEFAULT_TENANT_HEADER_NAME;
    } else {
      nextAuthName = DEFAULT_AUTH_HEADER_NAME;
      nextTenantName = safeFallbackTenant;
    }
  }

  memoryRequestHeaders = {
    authHeaderName: nextAuthName,
    authHeaderPrefix: nextAuthPrefix,
    tenantHeaderName: nextTenantName,
  };
  return getRequestHeadersConfig();
}

export function resetRequestHeaders(): void {
  memoryRequestHeaders = { ...DEFAULT_REQUEST_HEADERS };
}

export function getRequestHeadersConfig(): RequestHeaderConfig {
  return { ...memoryRequestHeaders };
}

export function setMemoryAccessToken(token: string | null, expiresAt?: number | null): void {
  const normalized = token && token.trim().length > 0 ? token.trim() : null;
  memoryAccessToken = normalized;
  if (!normalized) {
    memoryTokenExpiresAt = null;
    return;
  }
  if (expiresAt === undefined) {
    memoryTokenExpiresAt = null;
    return;
  }
  memoryTokenExpiresAt =
    typeof expiresAt === 'number' && Number.isFinite(expiresAt) && expiresAt > 0
      ? Math.floor(expiresAt)
      : null;
}

export function getMemoryTokenExpiresAt(): number | null {
  return memoryTokenExpiresAt;
}

export function hasMemoryAccessToken(): boolean {
  return memoryAccessToken !== null;
}

export function setAuthRefreshHandler(handler: AuthRefreshHandler | null): void {
  authRefreshHandler = handler;
  if (!handler) {
    inFlightRefreshPromise = null;
  }
}

export function setStandaloneUnauthorizedHandler(handler: StandaloneUnauthorizedHandler | null): void {
  standaloneUnauthorizedHandler = handler;
}

/**
 * 单飞合并触发宿主静默续期回调（并发 401 仅发出一次 AUTH_REFRESH_REQUEST）。
 */
export async function refreshAccessTokenSingleFlight(reason: AuthRefreshReason): Promise<string | null> {
  if (!authRefreshHandler) {
    return null;
  }
  if (inFlightRefreshPromise) {
    return inFlightRefreshPromise;
  }
  const activeHandler = authRefreshHandler;
  let currentPromise: Promise<string | null> | null = null;
  currentPromise = (async () => {
    try {
      const nextToken = await activeHandler(reason);
      if (nextToken && nextToken.trim().length > 0) {
        const trimmed = nextToken.trim();
        // 若回调内已同步更新 token 与 expiresAt，避免将新 expiresAt 清空
        if (memoryAccessToken !== trimmed) {
          setMemoryAccessToken(trimmed);
        }
        return trimmed;
      }
      return null;
    } catch {
      return null;
    } finally {
      if (inFlightRefreshPromise === currentPromise) {
        inFlightRefreshPromise = null;
      }
    }
  })();
  inFlightRefreshPromise = currentPromise;
  return currentPromise;
}

export function setTenantOverride(tenantId: string | null): void {
  memoryTenantOverride = tenantId && tenantId.trim().length > 0 ? tenantId.trim() : null;
}

export function getTenantOverride(): string | null {
  return memoryTenantOverride;
}

function sanitizeRelativePrefix(raw: string | null): string | null {
  if (!raw) {
    return null;
  }
  const trimmed = raw.trim().replace(/\/+$/, '');
  if (
    trimmed.length === 0 ||
    !trimmed.startsWith('/') ||
    trimmed.startsWith('//') ||
    trimmed.includes('\\') ||
    /[\u0000-\u001f\u007f]/.test(trimmed)
  ) {
    return null;
  }
  try {
    const parsed = new URL(trimmed, window.location.origin);
    if (parsed.origin !== window.location.origin) {
      return null;
    }
    return parsed.pathname.replace(/\/+$/, '');
  } catch {
    return null;
  }
}

export function setRuntimeApiPrefix(prefix: string | null): void {
  runtimeApiPrefix = sanitizeRelativePrefix(prefix);
}

/**
 * 依据浏览器当前 pathname 推导 GET /bootstrap 请求地址，兼容任意非根 context-path 与反向代理前缀。
 */
export function resolveBootstrapUrl(pathname: string): string {
  const safePath = pathname && pathname.trim().length > 0 ? pathname.trim() : '/';
  let baseDir = safePath;
  if (baseDir.endsWith('/index.html')) {
    baseDir = baseDir.slice(0, -'/index.html'.length);
  }
  baseDir = baseDir.replace(/\/+$/, '');
  if (baseDir === '' || baseDir === '/') {
    return '/ateng-job/api/v1/bootstrap';
  }
  return `${baseDir}/api/v1/bootstrap`;
}

/**
 * 解析相对控制面 API 路径为完整同源 URL（拒绝绝对外部 URL 以防鉴权头泄漏）。
 */
export function resolveApiUrl(path: string): string {
  const trimmed = path.trim();
  if (
    !trimmed.startsWith('/') ||
    trimmed.startsWith('//') ||
    trimmed.includes('\\') ||
    /[\u0000-\u001f\u007f]/.test(trimmed)
  ) {
    throw new Error('控制面 API 请求仅允许单斜杠开头的同源相对路径，禁止向外部源透传鉴权头');
  }
  const basePrefix =
    runtimeApiPrefix ?? resolveBootstrapUrl(window.location.pathname).replace(/\/bootstrap$/, '');
  const candidate = `${basePrefix}${trimmed}`;
  const parsed = new URL(candidate, window.location.origin);
  if (parsed.origin !== window.location.origin) {
    throw new Error('控制面 API 请求必须与当前页面同源');
  }
  return `${parsed.pathname}${parsed.search}${parsed.hash}`;
}

export interface AuthHeaderOptions {
  accept?: string;
  hasJsonBody?: boolean;
  extra?: Record<string, string | undefined>;
}

/**
 * 构造统一鉴权与多租户请求头（供普通 REST 请求与原生 fetch SSE 流复用）。
 */
export function createAuthHeaders(options: AuthHeaderOptions = {}): Headers {
  const headers = new Headers();
  headers.set('Accept', options.accept ?? 'application/json');
  if (options.hasJsonBody) {
    headers.set('Content-Type', 'application/json');
  }
  if (memoryAccessToken) {
    headers.set(
      memoryRequestHeaders.authHeaderName,
      `${memoryRequestHeaders.authHeaderPrefix}${memoryAccessToken}`,
    );
  }
  if (memoryTenantOverride) {
    headers.set(memoryRequestHeaders.tenantHeaderName, memoryTenantOverride);
  }
  if (options.extra) {
    for (const [key, value] of Object.entries(options.extra)) {
      if (value !== undefined && value !== '') {
        headers.set(key, value);
      }
    }
  }
  return headers;
}

// ===== 错误归一化与通用请求器 =====

export class AdminApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly requiredPermission?: string;
  readonly workerGroup?: string;
  readonly problem?: ProblemDetail;

  constructor(status: number, message: string, problem?: ProblemDetail) {
    super(message);
    this.name = 'AdminApiError';
    this.status = status;
    this.code = problem?.code ?? `HTTP_${status}`;
    this.requiredPermission = problem?.requiredPermission;
    this.workerGroup = problem?.workerGroup;
    this.problem = problem;
  }
}

export async function parseErrorResponse(response: Response): Promise<AdminApiError> {
  const contentType = response.headers.get('content-type') ?? '';
  if (contentType.includes('json')) {
    try {
      const problem = (await response.json()) as ProblemDetail;
      const message = problem.detail ?? problem.title ?? `请求失败（HTTP ${response.status}）`;
      return new AdminApiError(response.status, message, problem);
    } catch {
      // 回退为状态码文本
    }
  }
  const text = await response.text().catch(() => '');
  return new AdminApiError(
    response.status,
    text.trim().length > 0 ? text.trim() : `请求失败（HTTP ${response.status}）`,
  );
}

async function fetchWithSingleAuthRetry(
  url: string,
  init: RequestInit,
  options: AuthHeaderOptions,
  extraHeaders?: HeadersInit,
): Promise<Response> {
  const buildHeaders = () => {
    const headers = createAuthHeaders(options);
    if (extraHeaders) {
      new Headers(extraHeaders).forEach((value, key) => headers.set(key, value));
    }
    return headers;
  };

  let response = await fetch(url, {
    ...init,
    headers: buildHeaders(),
    credentials: 'same-origin',
  });
  if (response.status === 401 && authRefreshHandler) {
    const refreshed = await refreshAccessTokenSingleFlight('unauthorized');
    if (refreshed) {
      response = await fetch(url, {
        ...init,
        headers: buildHeaders(),
        credentials: 'same-origin',
      });
    }
  } else if (response.status === 401 && !authRefreshHandler && standaloneUnauthorizedHandler && memoryAccessToken !== null) {
    standaloneUnauthorizedHandler();
  }
  return response;
}

async function requestJson<T>(path: string, init: RequestInit = {}): Promise<T> {
  const url = resolveApiUrl(path);
  const hasJsonBody = typeof init.body === 'string' && init.body.length > 0;
  const response = await fetchWithSingleAuthRetry(url, init, { hasJsonBody }, init.headers);
  if (!response.ok) {
    throw await parseErrorResponse(response);
  }
  if (response.status === 204) {
    return undefined as T;
  }
  const data = (await response.json()) as T;
  if (data && typeof data === 'object') {
    const record = data as Record<string, unknown>;
    if (typeof record.serverTimeMs === 'number') {
      syncServerTime(record.serverTimeMs);
    } else if (Array.isArray(record.items) && record.items.length > 0) {
      const first = record.items[0] as Record<string, unknown> | undefined;
      if (first && typeof first.serverTimeMs === 'number') {
        syncServerTime(first.serverTimeMs);
      }
    }
  }
  return data;
}

function toQueryString(
  params: Record<string, string | number | boolean | null | undefined>,
): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== '') {
      search.set(key, String(value));
    }
  }
  const qs = search.toString();
  return qs ? `?${qs}` : '';
}

// ===== 业务参数契约与控制面 API 入口 =====

export interface DefinitionListParams {
  workerGroup?: string;
  keyword?: string;
  triggerType?: string;
  enabled?: boolean | '';
  page?: number;
  size?: number;
}

export interface ExecutionListParams {
  definitionKey?: string;
  workerGroup?: string;
  status?: JobExecutionStatus | '';
  triggerSource?: TriggerSource | '';
  executionKind?: ExecutionKind | '';
  topLevelOnly?: boolean;
  leaseOwner?: string;
  bizKey?: string;
  traceParent?: string;
  from?: number;
  to?: number;
  page?: number;
  size?: number;
}

export interface ExecutionLogListParams {
  attempt?: number;
  afterSeq?: number;
  limit?: number;
}

export interface ExecutionShardListParams {
  status?: JobExecutionStatus | '';
  page?: number;
  size?: number;
}

export interface LogSearchParams {
  keyword?: string;
  definitionKey?: string;
  workerGroup?: string;
  level?: LogLevel | '';
  from?: number;
  to?: number;
  page?: number;
  size?: number;
}

export interface OverviewMetricsParams {
  from?: number;
  to?: number;
  buckets?: number;
  workerGroup?: string;
}

export interface NodeListParams {
  workerGroup?: string;
  status?: WorkerNodeStatus | '';
  page?: number;
  size?: number;
}

export interface CalendarListParams {
  includeGlobal?: boolean;
  keyword?: string;
  page?: number;
  size?: number;
}

export interface CalendarExportParams {
  includeGlobal?: boolean;
  keys?: string[];
}

export interface DefinitionRevisionListParams {
  action?: DefinitionRevisionAction | '';
  page?: number;
  size?: number;
}

export interface WorkflowListParams {
  keyword?: string;
  triggerType?: string;
  enabled?: boolean | '';
  page?: number;
  size?: number;
}

export interface WorkflowRevisionListParams {
  action?: WorkflowRevisionAction | '';
  page?: number;
  size?: number;
}

export interface WorkflowRunListParams {
  workflowKey?: string;
  status?: WorkflowRunStatus | '';
  bizKey?: string;
  page?: number;
  size?: number;
}

export const adminApi = {
  async fetchBootstrap(embedMode = false): Promise<BootstrapResponse> {
    const qs = embedMode ? '?embed=true' : '';
    const url = `${resolveBootstrapUrl(window.location.pathname)}${qs}`;
    const response = await fetchWithSingleAuthRetry(url, { method: 'GET' }, {});
    if (!response.ok) {
      throw await parseErrorResponse(response);
    }
    const data = (await response.json()) as BootstrapResponse;
    setRuntimeApiPrefix(data.apiPrefix ?? null);
    return data;
  },

  listHandlers(): Promise<HandlerSummaryResponse[]> {
    return requestJson('/handlers');
  },

  listDefinitions(params: DefinitionListParams): Promise<PageResult<JobDefinitionResponse>> {
    return requestJson(
      `/definitions${toQueryString({
        workerGroup: params.workerGroup,
        keyword: params.keyword,
        triggerType: params.triggerType,
        enabled: params.enabled === '' ? undefined : params.enabled,
        page: params.page ?? 1,
        size: params.size ?? 20,
      })}`,
    );
  },

  getDefinition(key: string): Promise<JobDefinitionResponse> {
    return requestJson(`/definitions/${encodeURIComponent(key)}`);
  },

  createDefinition(body: CreateDefinitionRequest): Promise<JobDefinitionResponse> {
    return requestJson('/definitions', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  updateDefinition(key: string, body: UpdateDefinitionRequest): Promise<JobDefinitionResponse> {
    return requestJson(`/definitions/${encodeURIComponent(key)}`, {
      method: 'PUT',
      body: JSON.stringify(body),
    });
  },

  deleteDefinition(key: string): Promise<void> {
    return requestJson(`/definitions/${encodeURIComponent(key)}`, {
      method: 'DELETE',
    });
  },

  enableDefinition(key: string): Promise<JobDefinitionResponse> {
    return requestJson(`/definitions/${encodeURIComponent(key)}/enable`, {
      method: 'POST',
    });
  },

  disableDefinition(key: string): Promise<JobDefinitionResponse> {
    return requestJson(`/definitions/${encodeURIComponent(key)}/disable`, {
      method: 'POST',
    });
  },

  batchEnableDefinitions(definitionKeys: string[]): Promise<BatchToggleDefinitionsResponse> {
    return requestJson('/definitions/batch-enable', {
      method: 'POST',
      body: JSON.stringify({ definitionKeys }),
    });
  },

  batchDisableDefinitions(definitionKeys: string[]): Promise<BatchToggleDefinitionsResponse> {
    return requestJson('/definitions/batch-disable', {
      method: 'POST',
      body: JSON.stringify({ definitionKeys }),
    });
  },

  getDefinitionSchema(key: string): Promise<DefinitionSchemaResponse> {
    return requestJson(`/definitions/${encodeURIComponent(key)}/schema`);
  },

  triggerDefinition(key: string, body: TriggerDefinitionRequest): Promise<JobExecutionResponse> {
    return requestJson(`/definitions/${encodeURIComponent(key)}/trigger`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  previewCron(body: CronPreviewRequest): Promise<CronPreviewResponse> {
    return requestJson('/cron/preview', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  listDefinitionRevisions(
    key: string,
    params: DefinitionRevisionListParams = {},
  ): Promise<PageResult<DefinitionRevisionSummaryResponse>> {
    return requestJson(
      `/definitions/${encodeURIComponent(key)}/revisions${toQueryString({
        action: params.action === '' ? undefined : params.action,
        page: params.page ?? 1,
        size: params.size ?? 20,
      })}`,
    );
  },

  getDefinitionRevision(key: string, revisionNo: number): Promise<DefinitionRevisionDetailResponse> {
    return requestJson(`/definitions/${encodeURIComponent(key)}/revisions/${revisionNo}`);
  },

  rollbackDefinition(
    key: string,
    revisionNo: number,
    body: RollbackDefinitionRequest = {},
  ): Promise<RollbackDefinitionResponse> {
    return requestJson(`/definitions/${encodeURIComponent(key)}/revisions/${revisionNo}/rollback`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  listCalendars(params: CalendarListParams = {}): Promise<PageResult<ExclusionCalendarResponse>> {
    return requestJson(
      `/calendars${toQueryString({
        includeGlobal: params.includeGlobal,
        keyword: params.keyword,
        page: params.page ?? 1,
        size: params.size ?? 50,
      })}`,
    );
  },

  getCalendar(
    key: string,
    scope: 'resolved' | 'tenant' | 'global' = 'resolved',
  ): Promise<ExclusionCalendarResponse> {
    return requestJson(`/calendars/${encodeURIComponent(key)}${toQueryString({ scope })}`);
  },

  createCalendar(body: CreateCalendarRequest): Promise<ExclusionCalendarResponse> {
    return requestJson('/calendars', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  updateCalendar(key: string, body: UpdateCalendarRequest): Promise<ExclusionCalendarResponse> {
    return requestJson(`/calendars/${encodeURIComponent(key)}`, {
      method: 'PUT',
      body: JSON.stringify(body),
    });
  },

  deleteCalendar(key: string, scope: 'tenant' | 'global' = 'tenant'): Promise<void> {
    return requestJson(`/calendars/${encodeURIComponent(key)}${toQueryString({ scope })}`, {
      method: 'DELETE',
    });
  },

  exportCalendars(params: CalendarExportParams = {}): Promise<CalendarExportResponse> {
    const keys = params.keys?.filter((k) => k.trim().length > 0).join(',');
    return requestJson(
      `/calendars/export${toQueryString({
        includeGlobal: params.includeGlobal,
        keys: keys || undefined,
      })}`,
    );
  },

  importCalendars(body: ImportCalendarsRequest): Promise<ImportCalendarsResponse> {
    return requestJson('/calendars/import', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  getOverviewMetrics(params: OverviewMetricsParams | number = 12): Promise<OverviewMetricsResponse> {
    const normalized = typeof params === 'number' ? { buckets: params } : params;
    return requestJson(
      `/overview/metrics${toQueryString({
        from: normalized.from,
        to: normalized.to,
        buckets: normalized.buckets ?? 12,
        workerGroup: normalized.workerGroup,
      })}`,
    );
  },

  listExecutions(
    paramsOrPage: ExecutionListParams | number = {},
    legacySize?: number,
  ): Promise<PageResult<JobExecutionResponse>> {
    const params: ExecutionListParams =
      typeof paramsOrPage === 'number'
        ? { page: paramsOrPage, size: legacySize ?? 20 }
        : paramsOrPage;
    return requestJson(
      `/executions${toQueryString({
        definitionKey: params.definitionKey,
        workerGroup: params.workerGroup,
        status: params.status === '' ? undefined : params.status,
        triggerSource: params.triggerSource === '' ? undefined : params.triggerSource,
        executionKind: params.executionKind === '' ? undefined : params.executionKind,
        topLevelOnly: params.topLevelOnly ? true : undefined,
        leaseOwner: params.leaseOwner,
        bizKey: params.bizKey,
        traceParent: params.traceParent,
        from: params.from,
        to: params.to,
        page: params.page ?? 1,
        size: params.size ?? 20,
      })}`,
    );
  },

  getExecution(id: string): Promise<JobExecutionResponse> {
    return requestJson(`/executions/${encodeURIComponent(id)}`);
  },

  listExecutionChildren(id: string): Promise<ExecutionChildrenResponse> {
    return requestJson(`/executions/${encodeURIComponent(id)}/children`);
  },

  listExecutionShards(
    id: string,
    params: ExecutionShardListParams = {},
  ): Promise<ExecutionShardsResponse> {
    return requestJson(
      `/executions/${encodeURIComponent(id)}/shards${toQueryString({
        status: params.status === '' ? undefined : params.status,
        page: params.page ?? 1,
        size: params.size ?? 20,
      })}`,
    );
  },

  resumeFailedShards(
    id: string,
    body: ResumeShardingExecutionRequest = {},
  ): Promise<ResumeShardingExecutionResponse> {
    return requestJson(`/executions/${encodeURIComponent(id)}/resume-failed-shards`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  cancelExecution(id: string): Promise<CancelExecutionResponse> {
    return requestJson(`/executions/${encodeURIComponent(id)}/cancel`, {
      method: 'POST',
    });
  },

  cancelExecutionByBizKey(body: CancelByBizKeyRequest): Promise<CancelByBizKeyResponse> {
    return requestJson('/executions/cancel-by-biz-key', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  rerunExecution(id: string, body: RerunExecutionRequest = {}): Promise<RerunExecutionResponse> {
    return requestJson(`/executions/${encodeURIComponent(id)}/rerun`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  listExecutionLogs(
    id: string,
    params: ExecutionLogListParams = {},
  ): Promise<ExecutionLogPageResponse> {
    return requestJson(
      `/executions/${encodeURIComponent(id)}/logs${toQueryString({
        attempt: params.attempt,
        afterSeq: params.afterSeq,
        limit: params.limit,
      })}`,
    );
  },

  searchLogs(params: LogSearchParams = {}): Promise<PageResult<LogSearchHitResponse>> {
    return requestJson(
      `/logs/search${toQueryString({
        keyword: params.keyword,
        definitionKey: params.definitionKey,
        workerGroup: params.workerGroup,
        level: params.level === '' ? undefined : params.level,
        from: params.from,
        to: params.to,
        page: params.page ?? 1,
        size: params.size ?? 50,
      })}`,
    );
  },

  listNodes(
    paramsOrPage: NodeListParams | number = {},
    legacySize?: number,
  ): Promise<PageResult<WorkerNodeResponse>> {
    const params: NodeListParams =
      typeof paramsOrPage === 'number'
        ? { page: paramsOrPage, size: legacySize ?? 50 }
        : paramsOrPage;
    return requestJson(
      `/nodes${toQueryString({
        workerGroup: params.workerGroup,
        status: params.status === '' ? undefined : params.status,
        page: params.page ?? 1,
        size: params.size ?? 50,
      })}`,
    );
  },

  getNodeDetail(nodeId: string): Promise<WorkerNodeDetailResponse> {
    return requestJson(`/nodes/${encodeURIComponent(nodeId)}`);
  },

  deleteOfflineNode(nodeId: string): Promise<void> {
    return requestJson(`/nodes/${encodeURIComponent(nodeId)}`, {
      method: 'DELETE',
    });
  },

  cleanupOfflineNodes(workerGroup?: string): Promise<CleanupOfflineNodesResponse> {
    return requestJson(`/nodes/offline${toQueryString({ workerGroup })}`, {
      method: 'DELETE',
    });
  },

  // ===== M3 工作流（WorkflowDefinition / WorkflowRevision / WorkflowRun） =====

  listWorkflows(params: WorkflowListParams = {}): Promise<PageResult<WorkflowDefinitionResponse>> {
    return requestJson(
      `/workflows${toQueryString({
        keyword: params.keyword,
        triggerType: params.triggerType,
        enabled: params.enabled === '' ? undefined : params.enabled,
        page: params.page ?? 1,
        size: params.size ?? 20,
      })}`,
    );
  },

  getWorkflow(key: string): Promise<WorkflowDefinitionResponse> {
    return requestJson(`/workflows/${encodeURIComponent(key)}`);
  },

  createWorkflow(body: CreateWorkflowRequest): Promise<WorkflowDefinitionResponse> {
    return requestJson('/workflows', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  updateWorkflow(key: string, body: UpdateWorkflowRequest): Promise<WorkflowDefinitionResponse> {
    return requestJson(`/workflows/${encodeURIComponent(key)}`, {
      method: 'PUT',
      body: JSON.stringify(body),
    });
  },

  deleteWorkflow(key: string): Promise<void> {
    return requestJson(`/workflows/${encodeURIComponent(key)}`, {
      method: 'DELETE',
    });
  },

  enableWorkflow(key: string, body: ToggleWorkflowRequest = {}): Promise<WorkflowDefinitionResponse> {
    return requestJson(`/workflows/${encodeURIComponent(key)}/enable`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  disableWorkflow(key: string, body: ToggleWorkflowRequest = {}): Promise<WorkflowDefinitionResponse> {
    return requestJson(`/workflows/${encodeURIComponent(key)}/disable`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  validateWorkflowDag(body: ValidateWorkflowDagRequest): Promise<ValidateWorkflowDagResponse> {
    return requestJson('/workflows/validate', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  listWorkflowRevisions(
    key: string,
    params: WorkflowRevisionListParams = {},
  ): Promise<PageResult<WorkflowRevisionSummaryResponse>> {
    return requestJson(
      `/workflows/${encodeURIComponent(key)}/revisions${toQueryString({
        action: params.action === '' ? undefined : params.action,
        page: params.page ?? 1,
        size: params.size ?? 20,
      })}`,
    );
  },

  getWorkflowRevision(key: string, revisionNo: number): Promise<WorkflowRevisionDetailResponse> {
    return requestJson(`/workflows/${encodeURIComponent(key)}/revisions/${revisionNo}`);
  },

  rollbackWorkflow(
    key: string,
    revisionNo: number,
    body: RollbackWorkflowRequest = {},
  ): Promise<RollbackWorkflowResponse> {
    return requestJson(`/workflows/${encodeURIComponent(key)}/revisions/${revisionNo}/rollback`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  triggerWorkflow(key: string, body: TriggerWorkflowApiRequest = {}): Promise<WorkflowRunResponse> {
    return requestJson(`/workflows/${encodeURIComponent(key)}/trigger`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  listWorkflowRuns(params: WorkflowRunListParams = {}): Promise<PageResult<WorkflowRunResponse>> {
    return requestJson(
      `/workflow-runs${toQueryString({
        workflowKey: params.workflowKey,
        status: params.status === '' ? undefined : params.status,
        bizKey: params.bizKey,
        page: params.page ?? 1,
        size: params.size ?? 20,
      })}`,
    );
  },

  getWorkflowRunDetail(runId: string): Promise<WorkflowRunDetailResponse> {
    return requestJson(`/workflow-runs/${encodeURIComponent(runId)}`);
  },

  cancelWorkflowRun(runId: string): Promise<CancelWorkflowRunResponse> {
    return requestJson(`/workflow-runs/${encodeURIComponent(runId)}/cancel`, {
      method: 'POST',
    });
  },

  cancelWorkflowRunByBizKey(
    body: CancelWorkflowRunByBizKeyRequest,
  ): Promise<CancelWorkflowRunByBizKeyResponse> {
    return requestJson('/workflow-runs/cancel-by-biz-key', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  resumeWorkflowRun(
    runId: string,
    body: ResumeWorkflowRunRequest = {},
  ): Promise<ResumeWorkflowRunResponse> {
    return requestJson(`/workflow-runs/${encodeURIComponent(runId)}/resume`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  // ===== 独立服务端托管 AccessToken 管理（仅 ACCESS_TOKEN 模式注册） =====

  listAccessTokens(params: {
    status?: AccessTokenStatus | '';
    keyword?: string;
    page?: number;
    size?: number;
  } = {}): Promise<AccessTokenListResponse> {
    return requestJson(
      `/access-tokens${toQueryString({
        status: params.status === '' ? undefined : params.status,
        keyword: params.keyword,
        page: params.page ?? 1,
        size: params.size ?? 20,
      })}`,
    );
  },

  getAccessToken(id: string): Promise<AccessTokenItemResponse> {
    return requestJson(`/access-tokens/${encodeURIComponent(id)}`);
  },

  createAccessToken(body: CreateAccessTokenRequest): Promise<CreateAccessTokenResponse> {
    return requestJson('/access-tokens', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  updateAccessToken(id: string, body: UpdateAccessTokenRequest): Promise<AccessTokenItemResponse> {
    return requestJson(`/access-tokens/${encodeURIComponent(id)}`, {
      method: 'PUT',
      body: JSON.stringify(body),
    });
  },

  revokeAccessToken(id: string): Promise<AccessTokenItemResponse> {
    return requestJson(`/access-tokens/${encodeURIComponent(id)}/revoke`, {
      method: 'POST',
    });
  },
};
