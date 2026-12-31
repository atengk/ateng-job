/**
 * 关键词高亮分段工具单元测试（覆盖多词分词、大小写忽略、正则特殊字符与空输入边界）。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { describe, expect, it } from 'vitest';
import { splitHighlightSegments } from './highlightText';

describe('highlightText 纯文本关键词安全高亮分段', () => {
  it('空文本或空关键词返回安全原样分段', () => {
    expect(splitHighlightSegments('', 'order')).toEqual([]);
    expect(splitHighlightSegments('普通日志文本', '')).toEqual([
      { text: '普通日志文本', matched: false },
    ]);
    expect(splitHighlightSegments('普通日志文本', '   ')).toEqual([
      { text: '普通日志文本', matched: false },
    ]);
  });

  it('支持大小写不敏感多词分词与长词优先匹配', () => {
    const segments = splitHighlightSegments(
      'Shard #2 ORDER_TIMEOUT happened on order-reconcile',
      'order ORDER_TIMEOUT',
    );
    expect(segments).toEqual([
      { text: 'Shard #2 ', matched: false },
      { text: 'ORDER_TIMEOUT', matched: true },
      { text: ' happened on ', matched: false },
      { text: 'order', matched: true },
      { text: '-reconcile', matched: false },
    ]);
  });

  it('安全转义正则元字符而不触发语法错误或误匹配', () => {
    const segments = splitHighlightSegments(
      '异常码 [ERR.*01] (timeout) 发生在节点 a+b',
      '[ERR.*01] (timeout)',
    );
    expect(segments).toEqual([
      { text: '异常码 ', matched: false },
      { text: '[ERR.*01]', matched: true },
      { text: ' ', matched: false },
      { text: '(timeout)', matched: true },
      { text: ' 发生在节点 a+b', matched: false },
    ]);
  });
});
