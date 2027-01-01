/**
 * 内置 HttpJob (`ateng.http`) 参数表单与原始 JSON 双向转换、校验及明文密钥安全提示工具。
 *
 * 主流程：
 * 1. `parseHttpJobParamsJson`：将 JSON 对象解析为可视化草稿，保护字符串字面量（如 `"0"`、`"true"`）不被误转类型，并拦截原型污染键；
 * 2. `serializeHttpJobDraft` / `serializeHttpJobBestEffort`：严格校验 HTTP 方法、状态码范围、超时、重定向、请求头与确定性 JSONPath 断言，同时提供中间输入态无损容错序列化；
 * 3. `detectPlaintextSecretWarnings`：对齐后端 `HttpSecretProtector` 策略，扫描敏感请求头、查询参数与 URL 内嵌凭据，引导改用 `${ENV_VAR}` 占位符。
 *
 * @author Ateng
 * @since 2026-12-30
 */

// ===== 1. 常量与数据结构 =====

export const HTTP_JOB_HANDLER_NAME = 'ateng.http';

export const HTTP_METHODS = [
  'GET',
  'POST',
  'PUT',
  'PATCH',
  'DELETE',
  'HEAD',
  'OPTIONS',
] as const;

export type HttpMethod = (typeof HTTP_METHODS)[number];

export interface JsonPathOperatorOption {
  symbol: string;
  label: string;
  requiresExpected: boolean;
  numericOnly?: boolean;
}

export const JSON_PATH_OPERATORS: readonly JsonPathOperatorOption[] = [
  { symbol: '==', label: '==（等于）', requiresExpected: true },
  { symbol: '!=', label: '!=（不等于）', requiresExpected: true },
  { symbol: '>', label: '>（大于）', requiresExpected: true, numericOnly: true },
  { symbol: '>=', label: '>=（大于等于）', requiresExpected: true, numericOnly: true },
  { symbol: '<', label: '<（小于）', requiresExpected: true, numericOnly: true },
  { symbol: '<=', label: '<=（小于等于）', requiresExpected: true, numericOnly: true },
  { symbol: 'contains', label: 'contains（包含）', requiresExpected: true },
  { symbol: 'regex', label: 'regex（正则匹配）', requiresExpected: true },
  { symbol: 'exists', label: 'exists（路径存在）', requiresExpected: false },
  { symbol: 'notNull', label: 'notNull（值非空）', requiresExpected: false },
] as const;

const OPERATOR_MAP = new Map<string, JsonPathOperatorOption>(
  JSON_PATH_OPERATORS.map((item) => [item.symbol, item]),
);

const KNOWN_HTTP_JOB_KEYS = new Set<string>([
  'url',
  'method',
  'headers',
  'queryParams',
  'body',
  'contentType',
  'connectTimeoutMs',
  'readTimeoutMs',
  'followRedirects',
  'maxRedirects',
  'expectedStatusMin',
  'expectedStatusMax',
  'assertions',
  'logResponseBody',
]);

const FORBIDDEN_OBJECT_KEYS = new Set<string>(['__proto__', 'constructor', 'prototype']);

/** 与后端 HttpSecretProtector 对齐：匹配常见认证与密钥关键词 */
const SENSITIVE_KEY_PATTERN =
  /(?:authorization|cookie|token|secret|password|passwd|pwd|api[-_]?key|credential|signature|access[-_]?key)/i;
const ENV_PLACEHOLDER_PATTERN = /\$\{[A-Za-z_][A-Za-z0-9_]*\}/;
const URL_EMBEDDED_CREDENTIAL_PATTERN = /^[a-zA-Z][a-zA-Z0-9+.-]*:\/\/[^/@\s]+:[^/@\s]*@/;
const HEADER_TOKEN_VALID_PATTERN = /^[\x21-\x39\x3B-\x7E]+$/;

export interface HttpKeyValueEntry {
  key: string;
  value: string;
}

export interface HttpAssertionDraft {
  path: string;
  operator: string;
  expectedText: string;
}

export interface HttpJobFormDraft {
  url: string;
  method: HttpMethod;
  headers: HttpKeyValueEntry[];
  queryParams: HttpKeyValueEntry[];
  body: string;
  contentType: string;
  connectTimeoutMs: string;
  readTimeoutMs: string;
  followRedirects: boolean;
  maxRedirects: string;
  expectedStatusMin: string;
  expectedStatusMax: string;
  assertions: HttpAssertionDraft[];
  logResponseBody: boolean;
  /** 透传未知扩展字段，避免表单 ↔ JSON 往返切换丢失自定义属性 */
  extraFields: Record<string, unknown>;
}

export function createDefaultHttpJobDraft(): HttpJobFormDraft {
  return {
    url: '',
    method: 'GET',
    headers: [],
    queryParams: [],
    body: '',
    contentType: '',
    connectTimeoutMs: '',
    readTimeoutMs: '',
    followRedirects: true,
    maxRedirects: '',
    expectedStatusMin: '200',
    expectedStatusMax: '299',
    assertions: [],
    logResponseBody: true,
    extraFields: Object.create(null) as Record<string, unknown>,
  };
}

// ===== 2. 内部规范化与类型保真辅助 =====

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function createSafeRecord<T>(): Record<string, T> {
  return Object.create(null) as Record<string, T>;
}

function setSafeProperty<T>(target: Record<string, T>, key: string, value: T): void {
  if (FORBIDDEN_OBJECT_KEYS.has(key)) {
    return;
  }
  Object.defineProperty(target, key, {
    value,
    enumerable: true,
    writable: true,
    configurable: true,
  });
}

function needsQuotesToPreserveStringType(raw: string): boolean {
  const trimmed = raw.trim();
  if (trimmed === 'true' || trimmed === 'false' || trimmed === 'null') {
    return true;
  }
  if (/^-?\d+(?:\.\d+)?$/.test(trimmed)) {
    return true;
  }
  if (trimmed.startsWith('"') && trimmed.endsWith('"') && trimmed.length >= 2) {
    return true;
  }
  return false;
}

function formatExpectedValueForInput(operator: string, value: unknown): string {
  if (value === undefined || value === null) {
    return '';
  }
  if (typeof value === 'string') {
    // 对 == / != 下的类数字/布尔/null 字符串保留显式双引号，防止再次序列化时类型失真
    if ((operator === '==' || operator === '!=') && needsQuotesToPreserveStringType(value)) {
      return JSON.stringify(value);
    }
    return value;
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value);
  }
  try {
    return JSON.stringify(value);
  } catch {
    return String(value);
  }
}

function normalizeMethod(raw: unknown): HttpMethod {
  if (typeof raw === 'string') {
    const upper = raw.trim().toUpperCase();
    if ((HTTP_METHODS as readonly string[]).includes(upper)) {
      return upper as HttpMethod;
    }
  }
  return 'GET';
}

function normalizeOperator(raw: unknown): string {
  if (typeof raw !== 'string' || raw.trim().length === 0) {
    return '==';
  }
  const trimmed = raw.trim();
  if (OPERATOR_MAP.has(trimmed)) {
    return trimmed;
  }
  const lower = trimmed.toLowerCase();
  switch (lower) {
    case 'eq':
    case 'equals':
      return '==';
    case 'ne':
    case 'neq':
      return '!=';
    case 'gt':
      return '>';
    case 'gte':
      return '>=';
    case 'lt':
      return '<';
    case 'lte':
      return '<=';
    case 'contains':
      return 'contains';
    case 'regex':
      return 'regex';
    case 'exists':
      return 'exists';
    case 'notnull':
    case 'not_null':
      return 'notNull';
    default:
      return trimmed;
  }
}

// ===== 3. JSON 解析为结构化草稿 =====

export type ParseHttpJobResult =
  | { ok: true; draft: HttpJobFormDraft }
  | { ok: false; error: string };

/**
 * 将原始 JSON 字符串解析为结构化 HttpJob 表单草稿。
 */
export function parseHttpJobParamsJson(rawJson?: string | null): ParseHttpJobResult {
  if (!rawJson || rawJson.trim().length === 0) {
    return { ok: true, draft: createDefaultHttpJobDraft() };
  }

  let parsed: unknown;
  try {
    parsed = JSON.parse(rawJson.trim());
  } catch (err) {
    return {
      ok: false,
      error: `默认入参 JSON 语法错误：${err instanceof Error ? err.message : String(err)}`,
    };
  }

  if (!isPlainRecord(parsed)) {
    return { ok: false, error: 'HttpJob 入参根节点必须是 JSON 对象' };
  }

  const draft = createDefaultHttpJobDraft();
  draft.url = typeof parsed.url === 'string' ? parsed.url : '';
  draft.method = normalizeMethod(parsed.method);

  if (isPlainRecord(parsed.headers)) {
    draft.headers = Object.entries(parsed.headers)
      .filter(([key]) => !FORBIDDEN_OBJECT_KEYS.has(key))
      .map(([key, val]) => ({
        key,
        value: val === null || val === undefined ? '' : String(val),
      }));
  }

  if (isPlainRecord(parsed.queryParams)) {
    draft.queryParams = Object.entries(parsed.queryParams)
      .filter(([key]) => !FORBIDDEN_OBJECT_KEYS.has(key))
      .map(([key, val]) => ({
        key,
        value: val === null || val === undefined ? '' : String(val),
      }));
  }

  draft.body = typeof parsed.body === 'string' ? parsed.body : '';
  draft.contentType = typeof parsed.contentType === 'string' ? parsed.contentType : '';
  draft.connectTimeoutMs =
    typeof parsed.connectTimeoutMs === 'number' && Number.isFinite(parsed.connectTimeoutMs)
      ? String(parsed.connectTimeoutMs)
      : '';
  draft.readTimeoutMs =
    typeof parsed.readTimeoutMs === 'number' && Number.isFinite(parsed.readTimeoutMs)
      ? String(parsed.readTimeoutMs)
      : '';
  draft.followRedirects =
    typeof parsed.followRedirects === 'boolean' ? parsed.followRedirects : true;
  draft.maxRedirects =
    typeof parsed.maxRedirects === 'number' && Number.isFinite(parsed.maxRedirects)
      ? String(parsed.maxRedirects)
      : '';
  draft.expectedStatusMin =
    typeof parsed.expectedStatusMin === 'number' && Number.isFinite(parsed.expectedStatusMin)
      ? String(parsed.expectedStatusMin)
      : '200';
  draft.expectedStatusMax =
    typeof parsed.expectedStatusMax === 'number' && Number.isFinite(parsed.expectedStatusMax)
      ? String(parsed.expectedStatusMax)
      : '299';
  draft.logResponseBody =
    typeof parsed.logResponseBody === 'boolean' ? parsed.logResponseBody : true;

  if (Array.isArray(parsed.assertions)) {
    draft.assertions = parsed.assertions
      .filter(isPlainRecord)
      .map((item) => {
        const op = normalizeOperator(item.operator);
        return {
          path: typeof item.path === 'string' ? item.path : '',
          operator: op,
          expectedText: formatExpectedValueForInput(op, item.expected),
        };
      });
  }

  const extraFields = createSafeRecord<unknown>();
  for (const [key, value] of Object.entries(parsed)) {
    if (!KNOWN_HTTP_JOB_KEYS.has(key) && !FORBIDDEN_OBJECT_KEYS.has(key)) {
      setSafeProperty(extraFields, key, value);
    }
  }
  draft.extraFields = extraFields;

  return { ok: true, draft };
}

// ===== 4. 严格校验序列化与编辑中间态容错序列化 =====

function parseAssertionExpected(
  operator: string,
  rawText: string,
): { ok: true; value: unknown } | { ok: false; error: string } {
  const trimmed = rawText.trim();
  if (operator === 'regex' || operator === 'contains') {
    if (trimmed.length === 0) {
      return { ok: false, error: `${operator} 操作符必须填写期望匹配文本` };
    }
    if (operator === 'regex') {
      try {
        new RegExp(trimmed);
      } catch (err) {
        return {
          ok: false,
          error: `正则表达式语法非法：${err instanceof Error ? err.message : String(err)}`,
        };
      }
    }
    return { ok: true, value: rawText };
  }

  if (operator === '>' || operator === '>=' || operator === '<' || operator === '<=') {
    if (trimmed.length === 0) {
      return { ok: false, error: `${operator} 操作符必须填写比较数值` };
    }
    const num = Number(trimmed);
    if (!Number.isFinite(num)) {
      return { ok: false, error: `${operator} 操作符要求期望值为合法数值` };
    }
    return { ok: true, value: num };
  }

  // == / !=：优先识别数字、布尔与 null，其余保留为字符串；允许用 JSON 引号强制保持字符串类型
  if (trimmed === 'true') return { ok: true, value: true };
  if (trimmed === 'false') return { ok: true, value: false };
  if (trimmed === 'null') return { ok: true, value: null };
  if (/^-?\d+(?:\.\d+)?$/.test(trimmed)) {
    const num = Number(trimmed);
    if (Number.isFinite(num)) {
      return { ok: true, value: num };
    }
  }
  if (trimmed.startsWith('"') && trimmed.endsWith('"') && trimmed.length >= 2) {
    try {
      return { ok: true, value: JSON.parse(trimmed) };
    } catch {
      return { ok: true, value: trimmed };
    }
  }
  return { ok: true, value: rawText };
}

export type SerializeHttpJobResult =
  | { ok: true; payload: Record<string, unknown>; json: string }
  | { ok: false; fieldErrors: Record<string, string> };

/**
 * 校验结构化 HttpJob 表单草稿并序列化为标准 JSON 字符串。
 */
export function serializeHttpJobDraft(draft: HttpJobFormDraft): SerializeHttpJobResult {
  const fieldErrors: Record<string, string> = {};

  const url = draft.url.trim();
  if (url.length === 0) {
    fieldErrors.url = '目标 HTTP/HTTPS URL 不能为空';
  }

  const method = normalizeMethod(draft.method);

  // 状态码范围校验
  const minRaw = draft.expectedStatusMin.trim();
  const maxRaw = draft.expectedStatusMax.trim();
  const minCode = minRaw.length === 0 ? 200 : Number(minRaw);
  const maxCode = maxRaw.length === 0 ? 299 : Number(maxRaw);
  if (
    !Number.isInteger(minCode) ||
    !Number.isInteger(maxCode) ||
    minCode < 100 ||
    maxCode > 599 ||
    minCode > maxCode
  ) {
    fieldErrors.expectedStatusRange = '期望状态码范围必须满足 100 ≤ 下限 ≤ 上限 ≤ 599';
  }

  // 超时与重定向配置校验
  let connectTimeoutMs: number | undefined;
  if (draft.connectTimeoutMs.trim().length > 0) {
    const n = Number(draft.connectTimeoutMs.trim());
    if (!Number.isInteger(n) || n <= 0) {
      fieldErrors.connectTimeoutMs = '建连超时毫秒数必须为正整数';
    } else {
      connectTimeoutMs = n;
    }
  }

  let readTimeoutMs: number | undefined;
  if (draft.readTimeoutMs.trim().length > 0) {
    const n = Number(draft.readTimeoutMs.trim());
    if (!Number.isInteger(n) || n <= 0) {
      fieldErrors.readTimeoutMs = '读超时毫秒数必须为正整数';
    } else {
      readTimeoutMs = n;
    }
  }

  let maxRedirects: number | undefined;
  if (draft.maxRedirects.trim().length > 0) {
    const n = Number(draft.maxRedirects.trim());
    if (!Number.isInteger(n) || n < 0) {
      fieldErrors.maxRedirects = '最大重定向跳数必须为非负整数';
    } else {
      maxRedirects = n;
    }
  }

  // 请求头收集（严格校验 ASCII token 规范与防 CRLF 注入，并阻断原型键名）
  const headers = createSafeRecord<string>();
  let headerCount = 0;
  draft.headers.forEach((entry, idx) => {
    const k = entry.key.trim();
    if (k.length === 0 && entry.value.trim().length === 0) {
      return;
    }
    if (k.length === 0) {
      fieldErrors[`headers.${idx}`] = `第 ${idx + 1} 行请求头名称不能为空`;
      return;
    }
    if (FORBIDDEN_OBJECT_KEYS.has(k) || !HEADER_TOKEN_VALID_PATTERN.test(k)) {
      fieldErrors[`headers.${idx}`] = `请求头名称包含非法字符：${k}`;
      return;
    }
    if (/[\r\n]/.test(entry.value)) {
      fieldErrors[`headers.${idx}`] = `请求头 ${k} 的值禁止包含换行符`;
      return;
    }
    setSafeProperty(headers, k, entry.value);
    headerCount++;
  });

  // 查询参数收集
  const queryParams = createSafeRecord<string>();
  let queryCount = 0;
  draft.queryParams.forEach((entry, idx) => {
    const k = entry.key.trim();
    if (k.length === 0 && entry.value.trim().length === 0) {
      return;
    }
    if (k.length === 0) {
      fieldErrors[`queryParams.${idx}`] = `第 ${idx + 1} 行查询参数键名不能为空`;
      return;
    }
    if (FORBIDDEN_OBJECT_KEYS.has(k)) {
      fieldErrors[`queryParams.${idx}`] = `查询参数键名非法：${k}`;
      return;
    }
    setSafeProperty(queryParams, k, entry.value);
    queryCount++;
  });

  // 确定性 JSONPath 断言校验
  const assertions: Array<{ path: string; operator: string; expected?: unknown }> = [];
  draft.assertions.forEach((item, idx) => {
    const path = item.path.trim();
    const op = item.operator.trim();
    if (path.length === 0 && item.expectedText.trim().length === 0) {
      return;
    }
    if (!path.startsWith('$')) {
      fieldErrors[`assertions.${idx}`] = `第 ${idx + 1} 条断言的 JSONPath 必须以 '$' 开头`;
      return;
    }
    if (path.includes('..')) {
      fieldErrors[`assertions.${idx}`] = `第 ${idx + 1} 条断言不支持递归深度扫描 '..'`;
      return;
    }
    const opMeta = OPERATOR_MAP.get(op);
    if (!opMeta) {
      fieldErrors[`assertions.${idx}`] = `第 ${idx + 1} 条断言包含不支持的操作符：${op}`;
      return;
    }
    if (!opMeta.requiresExpected) {
      assertions.push({ path, operator: op });
      return;
    }
    const parsedExpected = parseAssertionExpected(op, item.expectedText);
    if (!parsedExpected.ok) {
      fieldErrors[`assertions.${idx}`] = `第 ${idx + 1} 条断言${parsedExpected.error}`;
      return;
    }
    assertions.push({ path, operator: op, expected: parsedExpected.value });
  });

  if (Object.keys(fieldErrors).length > 0) {
    return { ok: false, fieldErrors };
  }

  const payload = createSafeRecord<unknown>();
  for (const [k, v] of Object.entries(draft.extraFields)) {
    setSafeProperty(payload, k, v);
  }
  payload.url = url;
  payload.method = method;

  if (headerCount > 0) {
    payload.headers = headers;
  }
  if (queryCount > 0) {
    payload.queryParams = queryParams;
  }
  if (draft.contentType.trim().length > 0) {
    payload.contentType = draft.contentType.trim();
  }
  if (draft.body.length > 0 && method !== 'GET' && method !== 'HEAD') {
    payload.body = draft.body;
  }
  if (connectTimeoutMs !== undefined) {
    payload.connectTimeoutMs = connectTimeoutMs;
  }
  if (readTimeoutMs !== undefined) {
    payload.readTimeoutMs = readTimeoutMs;
  }
  if (!draft.followRedirects) {
    payload.followRedirects = false;
  }
  if (maxRedirects !== undefined) {
    payload.maxRedirects = maxRedirects;
  }
  payload.expectedStatusMin = minCode;
  payload.expectedStatusMax = maxCode;
  if (assertions.length > 0) {
    payload.assertions = assertions;
  }
  payload.logResponseBody = draft.logResponseBody;

  return {
    ok: true,
    payload,
    json: JSON.stringify(payload, null, 2),
  };
}

/**
 * 在用户处于中间编辑态时无损构造容错 JSON 快照，确保全部超时、状态码与开关字段不丢失，
 * 以便提交或切换原始 JSON 时完整触发精确校验反馈。
 */
export function serializeHttpJobBestEffort(draft: HttpJobFormDraft): string {
  const payload = createSafeRecord<unknown>();
  for (const [k, v] of Object.entries(draft.extraFields)) {
    setSafeProperty(payload, k, v);
  }
  payload.url = draft.url.trim();
  payload.method = normalizeMethod(draft.method);

  const headers = createSafeRecord<string>();
  let headerCount = 0;
  for (const h of draft.headers) {
    const k = h.key.trim();
    if (k && !FORBIDDEN_OBJECT_KEYS.has(k)) {
      setSafeProperty(headers, k, h.value);
      headerCount++;
    }
  }
  if (headerCount > 0) payload.headers = headers;

  const queryParams = createSafeRecord<string>();
  let queryCount = 0;
  for (const q of draft.queryParams) {
    const k = q.key.trim();
    if (k && !FORBIDDEN_OBJECT_KEYS.has(k)) {
      setSafeProperty(queryParams, k, q.value);
      queryCount++;
    }
  }
  if (queryCount > 0) payload.queryParams = queryParams;

  if (draft.contentType.trim()) payload.contentType = draft.contentType.trim();
  if (draft.body.length > 0 && draft.method !== 'GET' && draft.method !== 'HEAD') {
    payload.body = draft.body;
  }

  const maybeNumber = (raw: string): number | undefined => {
    const trimmed = raw.trim();
    if (!trimmed) return undefined;
    const n = Number(trimmed);
    return Number.isFinite(n) ? n : undefined;
  };
  const connectMs = maybeNumber(draft.connectTimeoutMs);
  if (connectMs !== undefined) payload.connectTimeoutMs = connectMs;
  const readMs = maybeNumber(draft.readTimeoutMs);
  if (readMs !== undefined) payload.readTimeoutMs = readMs;
  if (!draft.followRedirects) payload.followRedirects = false;
  const maxRedir = maybeNumber(draft.maxRedirects);
  if (maxRedir !== undefined) payload.maxRedirects = maxRedir;
  const minCode = maybeNumber(draft.expectedStatusMin);
  if (minCode !== undefined) payload.expectedStatusMin = minCode;
  const maxCode = maybeNumber(draft.expectedStatusMax);
  if (maxCode !== undefined) payload.expectedStatusMax = maxCode;
  payload.logResponseBody = draft.logResponseBody;

  if (draft.assertions.length > 0) {
    payload.assertions = draft.assertions.map((a) => {
      const opMeta = OPERATOR_MAP.get(a.operator);
      if (opMeta && !opMeta.requiresExpected) {
        return { path: a.path, operator: a.operator };
      }
      const parsedExp = parseAssertionExpected(a.operator, a.expectedText);
      return {
        path: a.path,
        operator: a.operator,
        expected: parsedExp.ok ? parsedExp.value : a.expectedText,
      };
    });
  }
  return JSON.stringify(payload, null, 2);
}

// ===== 5. 明文密钥安全提示扫描 =====

/**
 * 扫描敏感请求头、查询参数与 URL 内嵌凭据中是否疑似写入了明文密钥，
 * 返回非阻断安全提示建议改用 `${ENV_VAR}` 环境变量占位符。
 */
export function detectPlaintextSecretWarnings(draft: HttpJobFormDraft): string[] {
  const warnings: string[] = [];

  if (URL_EMBEDDED_CREDENTIAL_PATTERN.test(draft.url.trim()) && !ENV_PLACEHOLDER_PATTERN.test(draft.url)) {
    warnings.push(
      '目标 URL 疑似内嵌明文用户名密码，强烈建议改用白名单环境变量占位符（如 ${ATENG_JOB_HTTP_SECRET_TOKEN}）并移入受保护请求头。',
    );
  }

  for (const header of draft.headers) {
    const name = header.key.trim();
    const val = header.value.trim();
    if (!name || !val) {
      continue;
    }
    if (SENSITIVE_KEY_PATTERN.test(name) && !ENV_PLACEHOLDER_PATTERN.test(val)) {
      warnings.push(
        `请求头 ${name} 疑似包含明文凭证，强烈建议改用白名单环境变量占位符（如 \${ATENG_JOB_HTTP_SECRET_API_TOKEN}），避免敏感信息落库。`,
      );
    }
  }

  for (const qp of draft.queryParams) {
    const name = qp.key.trim();
    const val = qp.value.trim();
    if (!name || !val) {
      continue;
    }
    if (SENSITIVE_KEY_PATTERN.test(name) && !ENV_PLACEHOLDER_PATTERN.test(val)) {
      warnings.push(
        `查询参数 ${name} 疑似包含明文凭证，强烈建议改用白名单环境变量占位符（如 \${ATENG_JOB_HTTP_SECRET_API_KEY}），避免敏感信息落库。`,
      );
    }
  }

  return warnings;
}
