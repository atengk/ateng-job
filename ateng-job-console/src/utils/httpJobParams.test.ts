/**
 * 内置 HttpJob (ateng.http) 结构化表单与 JSON 双向转换、参数校验及明文密钥检测单元测试。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { describe, expect, it } from 'vitest';
import {
  createDefaultHttpJobDraft,
  detectPlaintextSecretWarnings,
  parseHttpJobParamsJson,
  serializeHttpJobDraft,
} from './httpJobParams';

describe('httpJobParams 结构化表单 ↔ JSON 双向转换与安全提示', () => {
  it('完整往返序列化 HTTP 请求头、查询参数、超时、状态码范围与确定性 JSONPath 断言', () => {
    const draft = createDefaultHttpJobDraft();
    draft.url = 'https://api.example.com/v1/orders/sync';
    draft.method = 'POST';
    draft.headers = [
      { key: 'Authorization', value: 'Bearer ${ERP_API_TOKEN}' },
      { key: 'X-Trace-Source', value: 'ateng-job' },
    ];
    draft.queryParams = [{ key: 'dryRun', value: 'false' }];
    draft.contentType = 'application/json; charset=UTF-8';
    draft.body = '{"batchSize": 50}';
    draft.connectTimeoutMs = '3000';
    draft.readTimeoutMs = '15000';
    draft.followRedirects = false;
    draft.maxRedirects = '2';
    draft.expectedStatusMin = '200';
    draft.expectedStatusMax = '204';
    draft.logResponseBody = true;
    draft.assertions = [
      { path: '$.code', operator: '==', expectedText: '0' },
      { path: '$.data.items.length()', operator: '>=', expectedText: '1' },
      { path: '$.message', operator: 'contains', expectedText: 'ok' },
      { path: '$.requestId', operator: 'notNull', expectedText: '' },
      { path: '$.meta.cursor', operator: 'exists', expectedText: '' },
    ];

    const serialized = serializeHttpJobDraft(draft);
    expect(serialized.ok).toBe(true);
    if (!serialized.ok) return;

    expect(serialized.payload).toEqual({
      url: 'https://api.example.com/v1/orders/sync',
      method: 'POST',
      headers: {
        Authorization: 'Bearer ${ERP_API_TOKEN}',
        'X-Trace-Source': 'ateng-job',
      },
      queryParams: { dryRun: 'false' },
      contentType: 'application/json; charset=UTF-8',
      body: '{"batchSize": 50}',
      connectTimeoutMs: 3000,
      readTimeoutMs: 15000,
      followRedirects: false,
      maxRedirects: 2,
      expectedStatusMin: 200,
      expectedStatusMax: 204,
      assertions: [
        { path: '$.code', operator: '==', expected: 0 },
        { path: '$.data.items.length()', operator: '>=', expected: 1 },
        { path: '$.message', operator: 'contains', expected: 'ok' },
        { path: '$.requestId', operator: 'notNull' },
        { path: '$.meta.cursor', operator: 'exists' },
      ],
      logResponseBody: true,
    });

    const parsed = parseHttpJobParamsJson(serialized.json);
    expect(parsed.ok).toBe(true);
    if (!parsed.ok) return;
    expect(parsed.draft.url).toBe('https://api.example.com/v1/orders/sync');
    expect(parsed.draft.method).toBe('POST');
    expect(parsed.draft.headers).toHaveLength(2);
    expect(parsed.draft.assertions).toHaveLength(5);
    expect(parsed.draft.assertions[0]).toEqual({ path: '$.code', operator: '==', expectedText: '0' });
    expect(parsed.draft.followRedirects).toBe(false);
  });

  it('保留未知扩展字段不丢失，并精准拦截非法状态码范围与非法 JSONPath 语法', () => {
    const parsed = parseHttpJobParamsJson(
      JSON.stringify({
        url: 'https://example.com/hook',
        method: 'GET',
        customExt: 'keep-me',
      }),
    );
    expect(parsed.ok).toBe(true);
    if (!parsed.ok) return;

    const roundtrip = serializeHttpJobDraft(parsed.draft);
    expect(roundtrip.ok).toBe(true);
    if (roundtrip.ok) {
      expect(roundtrip.payload.customExt).toBe('keep-me');
    }

    const invalidDraft = createDefaultHttpJobDraft();
    invalidDraft.url = '';
    invalidDraft.expectedStatusMin = '500';
    invalidDraft.expectedStatusMax = '200';
    invalidDraft.connectTimeoutMs = '-10';
    invalidDraft.assertions = [
      { path: 'code', operator: '==', expectedText: '0' },
      { path: '$..secret', operator: 'exists', expectedText: '' },
      { path: '$.count', operator: '>', expectedText: 'not-a-number' },
    ];

    const invalidRes = serializeHttpJobDraft(invalidDraft);
    expect(invalidRes.ok).toBe(false);
    if (invalidRes.ok) return;
    expect(invalidRes.fieldErrors.url).toBeTruthy();
    expect(invalidRes.fieldErrors.expectedStatusRange).toBeTruthy();
    expect(invalidRes.fieldErrors.connectTimeoutMs).toBeTruthy();
    expect(invalidRes.fieldErrors['assertions.0']).toContain('$');
    expect(invalidRes.fieldErrors['assertions.1']).toContain('..');
    expect(invalidRes.fieldErrors['assertions.2']).toContain('数值');
  });

  it('无损保留字符串类型期望值（如 "0"/"true"/"null"）并阻断 __proto__ 键名与扩展敏感扫描', () => {
    const parsed = parseHttpJobParamsJson(
      JSON.stringify({
        url: 'https://api.example.com/check',
        method: 'GET',
        assertions: [
          { path: '$.strCode', operator: '==', expected: '0' },
          { path: '$.strFlag', operator: '==', expected: 'true' },
          { path: '$.numCode', operator: '==', expected: 0 },
        ],
      }),
    );
    expect(parsed.ok).toBe(true);
    if (!parsed.ok) return;
    expect(parsed.draft.assertions[0].expectedText).toBe('"0"');
    expect(parsed.draft.assertions[1].expectedText).toBe('"true"');
    expect(parsed.draft.assertions[2].expectedText).toBe('0');

    const roundtrip = serializeHttpJobDraft(parsed.draft);
    expect(roundtrip.ok).toBe(true);
    if (!roundtrip.ok) return;
    expect(roundtrip.payload.assertions).toEqual([
      { path: '$.strCode', operator: '==', expected: '0' },
      { path: '$.strFlag', operator: '==', expected: 'true' },
      { path: '$.numCode', operator: '==', expected: 0 },
    ]);

    const protoDraft = createDefaultHttpJobDraft();
    protoDraft.url = 'https://api.example.com/hook';
    protoDraft.headers = [{ key: '__proto__', value: 'bad' }];
    const protoRes = serializeHttpJobDraft(protoDraft);
    expect(protoRes.ok).toBe(false);

    const warnDraft = createDefaultHttpJobDraft();
    warnDraft.url = 'https://user:plainpass@api.example.com/hook';
    warnDraft.headers = [
      { key: 'Authorization', value: 'Bearer sk-hardcoded-plain-secret' },
      { key: 'X-Custom-Secret', value: 'raw-secret-123' },
      { key: 'X-API-Key', value: '${SAFE_ENV_API_KEY}' },
    ];
    warnDraft.queryParams = [{ key: 'access_token', value: 'plain-query-token' }];

    const warnings = detectPlaintextSecretWarnings(warnDraft);
    expect(warnings).toHaveLength(4);
    expect(warnings.some((w) => w.includes('Authorization'))).toBe(true);
    expect(warnings.some((w) => w.includes('X-Custom-Secret'))).toBe(true);
    expect(warnings.some((w) => w.includes('access_token'))).toBe(true);
    expect(warnings.some((w) => w.includes('URL'))).toBe(true);
  });
});
