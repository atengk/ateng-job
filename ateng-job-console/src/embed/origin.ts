/**
 * 安全起源校验与归一化工具：遵循 Modern Web Guidance validate-origins 最佳实践，
 * 优先特性检测全局 Origin.from() / isSameOrigin()，在旧引擎回退 new URL() 严格比对，
 * 严禁通配符 *、不透明 "null" 起源与前缀/子串欺骗匹配。
 *
 * @author Ateng
 * @since 2026-12-28
 */

interface OriginLike {
  readonly opaque?: boolean;
  isSameOrigin(other: OriginLike): boolean;
}

interface OriginConstructorLike {
  from(candidate: unknown): OriginLike;
}

const CONTROL_CHAR_PATTERN = /[\u0000-\u001f\u007f]/;

function getOriginApi(): OriginConstructorLike | null {
  const candidate = (globalThis as { Origin?: unknown }).Origin;
  if (candidate && typeof (candidate as OriginConstructorLike).from === 'function') {
    return candidate as OriginConstructorLike;
  }
  return null;
}

/**
 * 校验并归一化单个受信任 HTTP(S) 起源（剥离默认端口 :80 / :443）。
 * 拒绝通配符 *、不透明 "null"、凭据 userinfo、非根路径、查询串、锚点与控制字符。
 */
export function normalizeTrustedOrigin(raw: string): string | null {
  if (typeof raw !== 'string' || CONTROL_CHAR_PATTERN.test(raw)) {
    return null;
  }
  const trimmed = raw.trim();
  if (trimmed.length === 0) {
    return null;
  }
  const lower = trimmed.toLowerCase();
  if (trimmed === '*' || lower === 'null' || lower === "'null'") {
    return null;
  }
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return null;
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    return null;
  }
  if (parsed.origin === 'null' || parsed.username !== '' || parsed.password !== '') {
    return null;
  }
  if ((parsed.pathname !== '/' && parsed.pathname !== '') || parsed.search !== '' || parsed.hash !== '') {
    return null;
  }
  return parsed.origin;
}

/**
 * 从完整 URL 或相对路径中安全提取 HTTP(S) 精确起源，拒绝 data:/blob:/javascript: 与不透明 "null"。
 */
export function extractOriginFromUrl(urlLike: string, base?: string): string | null {
  if (typeof urlLike !== 'string' || CONTROL_CHAR_PATTERN.test(urlLike)) {
    return null;
  }
  const trimmed = urlLike.trim();
  if (trimmed.length === 0) {
    return null;
  }
  const lower = trimmed.toLowerCase();
  if (trimmed === '*' || lower === 'null' || lower === "'null'") {
    return null;
  }
  try {
    const parsed = base ? new URL(trimmed, base) : new URL(trimmed);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
      return null;
    }
    if (parsed.origin === 'null') {
      return null;
    }
    return parsed.origin;
  } catch {
    return null;
  }
}

function isHttpOriginString(raw: string): boolean {
  return normalizeTrustedOrigin(raw) !== null;
}

function extractNativeOrigin(originApi: OriginConstructorLike, candidate: MessageEvent | string): OriginLike | null {
  if (typeof candidate === 'string') {
    const normalized = normalizeTrustedOrigin(candidate);
    if (!normalized) {
      return null;
    }
    try {
      const origin = originApi.from(normalized);
      return origin.opaque ? null : origin;
    } catch {
      return null;
    }
  }
  if (typeof MessageEvent !== 'undefined' && candidate instanceof MessageEvent) {
    try {
      const origin = originApi.from(candidate);
      if (origin.opaque) {
        return null;
      }
      // 二次确认序列化起源本身属于合法 HTTP(S) 起源，避免异常宿主扩展放行非 HTTP 协议
      return isHttpOriginString(candidate.origin) ? origin : null;
    } catch {
      // 单元测试或合成 new MessageEvent('message', { origin }) 不含浏览器内部起源，回退至 candidate.origin 严格校验
      const normalized = normalizeTrustedOrigin(candidate.origin);
      if (!normalized) {
        return null;
      }
      try {
        const origin = originApi.from(normalized);
        return origin.opaque ? null : origin;
      } catch {
        return null;
      }
    }
  }
  return null;
}

/**
 * 严格比对候选消息事件或起源字符串是否精确命中白名单（(scheme, host, port) 全等）。
 */
export function isOriginAllowed(candidate: MessageEvent | string, allowedOrigins: readonly string[]): boolean {
  if (!allowedOrigins || allowedOrigins.length === 0) {
    return false;
  }
  const normalizedAllowlist = allowedOrigins
    .map((item) => normalizeTrustedOrigin(item))
    .filter((item): item is string => item !== null);
  if (normalizedAllowlist.length === 0) {
    return false;
  }

  const originApi = getOriginApi();
  if (originApi) {
    const senderOrigin = extractNativeOrigin(originApi, candidate);
    if (!senderOrigin) {
      return false;
    }
    for (const trusted of normalizedAllowlist) {
      try {
        const trustedOrigin = originApi.from(trusted);
        if (!trustedOrigin.opaque && senderOrigin.isSameOrigin(trustedOrigin)) {
          return true;
        }
      } catch {
        // 忽略单条无法转换的起源项
      }
    }
    return false;
  }

  const rawOrigin =
    typeof candidate === 'string'
      ? candidate
      : typeof MessageEvent !== 'undefined' && candidate instanceof MessageEvent
        ? candidate.origin
        : '';
  const normalizedCandidate = normalizeTrustedOrigin(rawOrigin);
  if (!normalizedCandidate) {
    return false;
  }
  return normalizedAllowlist.includes(normalizedCandidate);
}

/**
 * 解析服务端注入的 `<meta name="ateng-job-allowed-origins">` 内容。
 * 将 `'self'` 展开为当前文档起源，跳过 `'none'` 与一切非法项并保持去重。
 */
export function parseAllowedOriginsMeta(metaContent: string | null | undefined, selfOrigin: string): string[] {
  if (!metaContent || metaContent.trim().length === 0) {
    return [];
  }
  const result = new Set<string>();
  const normalizedSelf = normalizeTrustedOrigin(selfOrigin);
  for (const token of metaContent.trim().split(/\s+/)) {
    const lower = token.toLowerCase();
    if (lower === "'none'") {
      continue;
    }
    if (lower === "'self'") {
      if (normalizedSelf) {
        result.add(normalizedSelf);
      }
      continue;
    }
    const normalized = normalizeTrustedOrigin(token);
    if (normalized) {
      result.add(normalized);
    }
  }
  return [...result];
}
