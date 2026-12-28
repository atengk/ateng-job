/**
 * 控制面 API 请求封装：基于浏览器原生 fetch()、内存态 Token 闭包与 RFC 9457 错误归一化。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import type {
  BootstrapResponse,
  CancelExecutionResponse,
  CreateDefinitionRequest,
  CronPreviewRequest,
  CronPreviewResponse,
  DefinitionSchemaResponse,
  ExecutionLogPageResponse,
  HandlerSummaryResponse,
  JobDefinitionResponse,
  JobExecutionResponse,
  JobExecutionStatus,
  OverviewMetricsResponse,
  PageResult,
  ProblemDetail,
  RerunExecutionRequest,
  RerunExecutionResponse,
  TriggerDefinitionRequest,
  TriggerSource,
  UpdateDefinitionRequest,
  WorkerNodeResponse,
  WorkerNodeStatus,
} from './types';

// ===== 内存态会话上下文（严禁写入 localStorage / sessionStorage / Cookie） =====

let memoryAccessToken: string | null = null;
let memoryTenantOverride: string | null = null;
let runtimeApiPrefix: string | null = null;

export function setMemoryAccessToken(token: string | null): void {
  memoryAccessToken = token && token.trim().length > 0 ? token.trim() : null;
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
    headers.set('Authorization', `Bearer ${memoryAccessToken}`);
  }
  if (memoryTenantOverride) {
    headers.set('X-Tenant-Id', memoryTenantOverride);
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

async function requestJson<T>(path: string, init: RequestInit = {}): Promise<T> {
  const url = resolveApiUrl(path);
  const hasJsonBody = typeof init.body === 'string' && init.body.length > 0;
  const headers = createAuthHeaders({ hasJsonBody });
  if (init.headers) {
    new Headers(init.headers).forEach((value, key) => headers.set(key, value));
  }

  const response = await fetch(url, {
    ...init,
    headers,
    credentials: 'same-origin',
  });
  if (!response.ok) {
    throw await parseErrorResponse(response);
  }
  if (response.status === 204) {
    return undefined as T;
  }
  return (await response.json()) as T;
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

export interface OverviewMetricsParams {
  from?: number;
  to?: number;
  buckets?: number;
}

export interface NodeListParams {
  workerGroup?: string;
  status?: WorkerNodeStatus | '';
  page?: number;
  size?: number;
}

export const adminApi = {
  async fetchBootstrap(embedMode = false): Promise<BootstrapResponse> {
    const qs = embedMode ? '?embed=true' : '';
    const url = `${resolveBootstrapUrl(window.location.pathname)}${qs}`;
    const response = await fetch(url, {
      method: 'GET',
      headers: createAuthHeaders(),
      credentials: 'same-origin',
    });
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

  getOverviewMetrics(params: OverviewMetricsParams | number = 12): Promise<OverviewMetricsResponse> {
    const normalized = typeof params === 'number' ? { buckets: params } : params;
    return requestJson(
      `/overview/metrics${toQueryString({
        from: normalized.from,
        to: normalized.to,
        buckets: normalized.buckets ?? 12,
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

  cancelExecution(id: string): Promise<CancelExecutionResponse> {
    return requestJson(`/executions/${encodeURIComponent(id)}/cancel`, {
      method: 'POST',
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
};
