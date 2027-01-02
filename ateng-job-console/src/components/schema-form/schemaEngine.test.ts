/**
 * 自研 JSON Schema Draft 2020-12 递归解析、校验与降级判定单元测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { describe, expect, it } from 'vitest';
import {
  buildInitialValue,
  parseSchemaDocument,
  validateValueAgainstSchema,
} from './schemaEngine';

describe('schemaEngine', () => {
  it('解析常规 object Schema 并支持 victools 可空类型数组与默认值', () => {
    const raw = JSON.stringify({
      $schema: 'https://json-schema.org/draft/2020-12/schema',
      type: 'object',
      required: ['orderNo', 'retryLimit'],
      properties: {
        orderNo: { type: 'string', minLength: 3, maxLength: 32, pattern: '^ORD-[0-9]+$' },
        retryLimit: { type: 'integer', minimum: 1, maximum: 10, default: 3 },
        ratio: { type: ['number', 'null'], minimum: 0, maximum: 1 },
        email: { type: 'string', format: 'email' },
        homepage: { type: 'string', format: 'uri' },
        runDate: { type: 'string', format: 'date' },
        runAt: { type: 'string', format: 'date-time' },
        mode: { type: 'string', enum: ['FAST', 'SAFE'], default: 'FAST' },
        dryRun: { type: 'boolean', default: true },
        tags: { type: 'array', minItems: 1, maxItems: 3, items: { type: 'string', minLength: 2 } },
      },
    });

    const parsed = parseSchemaDocument(raw);
    expect(parsed.supported).toBe(true);
    if (!parsed.supported) return;

    const initial = buildInitialValue(parsed.root);
    expect(initial).toMatchObject({
      retryLimit: 3,
      mode: 'FAST',
      dryRun: true,
    });

    const invalidErrors = validateValueAgainstSchema(parsed.root, {
      orderNo: 'bad',
      retryLimit: 1.5,
      ratio: 2,
      email: 'not-email',
      homepage: 'ftp-broken',
      runDate: '2026/12/28',
      runAt: 'invalid-dt',
      mode: 'OTHER',
      tags: ['x'],
    });
    expect(invalidErrors['$.orderNo']).toBeTruthy();
    expect(invalidErrors['$.retryLimit']).toBeTruthy();
    expect(invalidErrors['$.ratio']).toBeTruthy();
    expect(invalidErrors['$.email']).toBeTruthy();
    expect(invalidErrors['$.homepage']).toBeTruthy();
    expect(invalidErrors['$.runDate']).toBeTruthy();
    expect(invalidErrors['$.runAt']).toBeTruthy();
    expect(invalidErrors['$.mode']).toBeTruthy();
    expect(invalidErrors['$.tags[0]']).toBeTruthy();

    const okErrors = validateValueAgainstSchema(parsed.root, {
      orderNo: 'ORD-202601',
      retryLimit: 3,
      ratio: null,
      email: 'ops@example.com',
      homepage: 'https://example.com/hook',
      runDate: '2026-12-28',
      runAt: '2026-12-28T08:00:00Z',
      mode: 'SAFE',
      dryRun: false,
      tags: ['alpha'],
    });
    expect(Object.keys(okErrors)).toHaveLength(0);
  });

  it('支持深度 <= 5 的 $defs/$ref 递归展开', () => {
    const schema5 = {
      type: 'object',
      properties: {
        a: { $ref: '#/$defs/L1' },
      },
      $defs: {
        L1: { type: 'object', properties: { b: { $ref: '#/$defs/L2' } } },
        L2: { type: 'object', properties: { c: { $ref: '#/$defs/L3' } } },
        L3: { type: 'object', properties: { d: { $ref: '#/$defs/L4' } } },
        L4: { type: 'object', properties: { e: { $ref: '#/$defs/L5' } } },
        L5: { type: 'object', properties: { name: { type: 'string', minLength: 1 } }, required: ['name'] },
      },
    };
    const parsed = parseSchemaDocument(JSON.stringify(schema5));
    expect(parsed.supported).toBe(true);
    if (!parsed.supported) return;
    const errs = validateValueAgainstSchema(parsed.root, { a: { b: { c: { d: { e: { name: '' } } } } } });
    expect(errs['$.a.b.c.d.e.name']).toBeTruthy();
  });

  it('深度 > 5 的 $ref、循环引用、组合关键字与非法 JSON 自动降级', () => {
    const depth6 = {
      type: 'object',
      properties: { a: { $ref: '#/$defs/L1' } },
      $defs: {
        L1: { type: 'object', properties: { b: { $ref: '#/$defs/L2' } } },
        L2: { type: 'object', properties: { c: { $ref: '#/$defs/L3' } } },
        L3: { type: 'object', properties: { d: { $ref: '#/$defs/L4' } } },
        L4: { type: 'object', properties: { e: { $ref: '#/$defs/L5' } } },
        L5: { type: 'object', properties: { f: { $ref: '#/$defs/L6' } } },
        L6: { type: 'object', properties: { x: { type: 'string' } } },
      },
    };
    expect(parseSchemaDocument(JSON.stringify(depth6)).supported).toBe(false);

    const cyclic = {
      type: 'object',
      properties: { next: { $ref: '#/$defs/Node' } },
      $defs: { Node: { type: 'object', properties: { next: { $ref: '#/$defs/Node' } } } },
    };
    expect(parseSchemaDocument(JSON.stringify(cyclic)).supported).toBe(false);

    const union = {
      type: 'object',
      oneOf: [{ properties: { a: { type: 'string' } } }, { properties: { b: { type: 'number' } } }],
    };
    expect(parseSchemaDocument(JSON.stringify(union)).supported).toBe(false);

    const nestedArray = {
      type: 'object',
      properties: { matrix: { type: 'array', items: { type: 'array', items: { type: 'number' } } } },
    };
    expect(parseSchemaDocument(JSON.stringify(nestedArray)).supported).toBe(false);

    expect(parseSchemaDocument('{bad-json').supported).toBe(false);

    const dynamicMap = {
      type: 'object',
      additionalProperties: { type: 'string' },
    };
    expect(parseSchemaDocument(JSON.stringify(dynamicMap)).supported).toBe(false);
  });

  it('覆盖 minLength/maxLength、数值 enum、嵌套对象 default 与 date-time 日历溢出', () => {
    const schema = {
      type: 'object',
      properties: {
        code: { type: 'string', minLength: 3, maxLength: 6 },
        level: { type: 'integer', enum: [1, 2, 5] },
        runAt: { type: 'string', format: 'date-time' },
        nested: {
          type: 'object',
          properties: {
            region: { type: 'string', default: 'cn-east' },
          },
        },
      },
    };
    const parsed = parseSchemaDocument(JSON.stringify(schema));
    expect(parsed.supported).toBe(true);
    if (!parsed.supported) return;

    expect(buildInitialValue(parsed.root)).toEqual({
      nested: { region: 'cn-east' },
    });
    expect(validateValueAgainstSchema(parsed.root, { code: 'ab' })['$.code']).toContain('少于 3');
    expect(validateValueAgainstSchema(parsed.root, { code: 'abcdefg' })['$.code']).toContain('超过 6');
    expect(validateValueAgainstSchema(parsed.root, { level: 3 })['$.level']).toContain('可选值');
    expect(validateValueAgainstSchema(parsed.root, { runAt: '2026-02-31T08:00:00Z' })['$.runAt']).toBeTruthy();
  });

  it('校验扁平对象数组子字段', () => {
    const schema = {
      type: 'object',
      required: ['items'],
      properties: {
        items: {
          type: 'array',
          minItems: 1,
          items: {
            type: 'object',
            required: ['sku'],
            properties: {
              sku: { type: 'string', pattern: '^SKU-[0-9]+$' },
              qty: { type: 'integer', minimum: 1 },
            },
          },
        },
      },
    };
    const parsed = parseSchemaDocument(JSON.stringify(schema));
    expect(parsed.supported).toBe(true);
    if (!parsed.supported) return;
    expect(validateValueAgainstSchema(parsed.root, { items: [] })['$.items']).toBeTruthy();
    const rowErr = validateValueAgainstSchema(parsed.root, { items: [{ sku: 'bad', qty: 0 }] });
    expect(rowErr['$.items[0].sku']).toBeTruthy();
    expect(rowErr['$.items[0].qty']).toBeTruthy();
  });

  it('单个字段缺失 type 或为多基础类型联合时仅降级为 any 字段，不导致整表降级（如 HttpJob assertions[].expected）', () => {
    const schema = {
      type: 'object',
      required: ['url'],
      properties: {
        url: { type: 'string', format: 'uri' },
        assertions: {
          type: 'array',
          items: {
            type: 'object',
            required: ['path'],
            properties: {
              path: { type: 'string' },
              expected: { type: ['string', 'number', 'boolean', 'null'] },
              rawFallback: { description: '任意值字段' },
            },
          },
        },
      },
    };
    const parsed = parseSchemaDocument(JSON.stringify(schema));
    expect(parsed.supported).toBe(true);
    if (!parsed.supported) return;

    const okErrs = validateValueAgainstSchema(parsed.root, {
      url: 'https://example.com/health',
      assertions: [{ path: '$.code', expected: 0, rawFallback: { ok: true } }],
    });
    expect(Object.keys(okErrs)).toHaveLength(0);

    const badTypeErrs = validateValueAgainstSchema(parsed.root, {
      url: 'https://example.com/health',
      assertions: [{ path: '$.code', expected: { unexpected: true } }],
    });
    expect(badTypeErrs['$.assertions[0].expected']).toContain('string / number / boolean');
  });
});
