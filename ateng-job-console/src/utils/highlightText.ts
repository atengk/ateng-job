/**
 * 纯文本多词关键词高亮分段工具（严格零 innerHTML，输出供 React <mark> 安全渲染）。
 *
 * @author Ateng
 * @since 2026-12-31
 */

export interface HighlightSegment {
  text: string;
  matched: boolean;
}

function escapeRegExp(raw: string): string {
  return raw.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/**
 * 按空白拆分检索关键词并在文本中做大小写不敏感匹配，返回覆盖原始全文的有序片段数组。
 */
export function splitHighlightSegments(
  text: string,
  keyword?: string | null,
): HighlightSegment[] {
  if (!text) {
    return [];
  }
  const trimmed = keyword?.trim() ?? '';
  if (!trimmed) {
    return [{ text, matched: false }];
  }

  const tokens = Array.from(
    new Set(
      trimmed
        .split(/\s+/)
        .map((t) => t.trim())
        .filter((t) => t.length > 0),
    ),
  ).sort((a, b) => b.length - a.length);

  if (tokens.length === 0) {
    return [{ text, matched: false }];
  }

  const pattern = new RegExp(tokens.map(escapeRegExp).join('|'), 'gi');
  const segments: HighlightSegment[] = [];
  let cursor = 0;

  for (const match of text.matchAll(pattern)) {
    const start = match.index ?? 0;
    const matchedText = match[0];
    if (!matchedText) {
      continue;
    }
    if (start > cursor) {
      segments.push({ text: text.slice(cursor, start), matched: false });
    }
    segments.push({ text: matchedText, matched: true });
    cursor = start + matchedText.length;
  }

  if (cursor < text.length) {
    segments.push({ text: text.slice(cursor), matched: false });
  }

  return segments.length > 0 ? segments : [{ text, matched: false }];
}
