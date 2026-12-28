/**
 * 控制面 API 请求封装：基于浏览器原生 fetch()、内存态 Token 闭包与 RFC 9457 错误归一化。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import type {
  BootstrapResponse,
  CreateDefinitionRequest,
  CronPreviewRequest,
  CronPreviewResponse,
  DefinitionSchemaResponse,
  HandlerSummaryResponse,
  JobDefinitionResponse,
  JobExecutionResponse,
  OverviewMetricsResponse,
  PageResult,
  ProblemDetail,
  TriggerDefinitionRequest,
  UpdateDefinitionRequest,
  WorkerNodeResponse,
} from './types';

// 仅驻留内存闭包：严禁将 Access Token 写入 localStorage / sessionStorage / Cookie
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

export function setRuntimeApiPrefix(prefix: string | null): void {
  runtimeApiPrefix = prefix && prefix.trim().length > 0 ? prefix.replace(/\/+$/, '') : null;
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

function buildHeaders(hasJsonBody: boolean): Headers {
  const headers = new Headers();
  headers.set('Accept', 'application/json');
  if (hasJsonBody) {
    headers.set('Content-Type', 'application/json');
  }
  if (memoryAccessToken) {
    headers.set('Authorization', `Bearer ${memoryAccessToken}`);
  }
  if (memoryTenantOverride) {
    headers.set('X-Tenant-Id', memoryTenantOverride);
  }
  return headers;
}

async function parseErrorResponse(response: Response): Promise<AdminApiError> {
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
  const basePrefix = runtimeApiPrefix ?? resolveBootstrapUrl(window.location.pathname).replace(/\/bootstrap$/, '');
  if (path.startsWith('http://') || path.startsWith('https://')) {
    throw new Error('控制面 API 请求仅允许相对路径，禁止向外部源透传鉴权头');
  }
  const url = `${basePrefix}${path}`;
  const hasJsonBody = typeof init.body === 'string' && init.body.length > 0;
  const headers = buildHeaders(hasJsonBody);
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

function toQueryString(params: Record<string, string | number | boolean | null | undefined>): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== '') {
      search.set(key, String(value));
    }
  }
  const qs = search.toString();
  return qs ? `?${qs}` : '';
}

export interface DefinitionListParams {
  workerGroup?: string;
  keyword?: string;
  triggerType?: string;
  enabled?: boolean | '';
  page?: number;
  size?: number;
}

export const adminApi = {
  async fetchBootstrap(embedMode = false): Promise<BootstrapResponse> {
    const qs = embedMode ? '?embed=true' : '';
    const url = `${resolveBootstrapUrl(window.location.pathname)}${qs}`;
    const response = await fetch(url, {
      method: 'GET',
      headers: buildHeaders(false),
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

  getOverviewMetrics(buckets = 12): Promise<OverviewMetricsResponse> {
    return requestJson(`/overview/metrics${toQueryString({ buckets })}`);
  },

  listExecutions(page = 1, size = 20): Promise<PageResult<JobExecutionResponse>> {
    return requestJson(`/executions${toQueryString({ page, size })}`);
  },

  listNodes(page = 1, size = 50): Promise<PageResult<WorkerNodeResponse>> {
    return requestJson(`/nodes${toQueryString({ page, size })}`);
  },
};
