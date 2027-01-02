/**
 * 自研轻薄 JSON Schema Draft 2020-12 递归解析与校验引擎（零 Formily / RJSF 依赖）。
 *
 * <p>支持子集：object、string（enum / format: date-time|date|email|uri / minLength / maxLength / pattern）、
 * integer / number（minimum / maximum）、boolean、array（标量或扁平对象）、required、default、
 * title / description、victools 可空联合类型（[T, "null"]）以及深度不超过 5 层的 $defs / $ref。
 * 超出子集或出现循环引用时返回 supported: false 并引导降级为原始 JSON 编辑器。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */

export type PrimitiveSchemaType = 'string' | 'integer' | 'number' | 'boolean';
export type SupportedFormat = 'date-time' | 'date' | 'email' | 'uri';

export interface BaseResolvedSchema {
  title?: string;
  description?: string;
  nullable: boolean;
  defaultValue?: unknown;
}

export interface ObjectSchemaNode extends BaseResolvedSchema {
  kind: 'object';
  properties: Record<string, ResolvedSchemaNode>;
  required: string[];
}

export interface StringSchemaNode extends BaseResolvedSchema {
  kind: 'string';
  enumValues?: string[];
  format?: SupportedFormat;
  minLength?: number;
  maxLength?: number;
  pattern?: string;
}

export interface NumberSchemaNode extends BaseResolvedSchema {
  kind: 'integer' | 'number';
  enumValues?: number[];
  minimum?: number;
  maximum?: number;
}

export interface BooleanSchemaNode extends BaseResolvedSchema {
  kind: 'boolean';
}

export interface ArraySchemaNode extends BaseResolvedSchema {
  kind: 'array';
  items: ResolvedSchemaNode;
  minItems?: number;
  maxItems?: number;
}

/**
 * 宽松任意值字段节点：用于承载缺失 type 声明或声明了多基础类型联合（如 ["string", "number", "boolean"]）
 * 的单个字段（例如 HttpJob assertions[].expected），避免单个宽松字段导致整张表单降级为原始 JSON。
 */
export interface AnySchemaNode extends BaseResolvedSchema {
  kind: 'any';
  allowedTypes?: string[];
}

export type ResolvedSchemaNode =
  | ObjectSchemaNode
  | StringSchemaNode
  | NumberSchemaNode
  | BooleanSchemaNode
  | ArraySchemaNode
  | AnySchemaNode;

export type SchemaParseResult =
  | { supported: true; root: ObjectSchemaNode }
  | { supported: false; reason: string };

const MAX_REF_DEPTH = 5;
const UNSUPPORTED_COMBINATORS = ['oneOf', 'anyOf', 'allOf', 'not', 'if', 'patternProperties'] as const;
const SUPPORTED_FORMATS = new Set<SupportedFormat>(['date-time', 'date', 'email', 'uri']);
const EMAIL_REGEX = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
const DATE_REGEX = /^\d{4}-\d{2}-\d{2}$/;
const DATE_TIME_REGEX = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:\d{2})$/;

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function lookupJsonPointer(rootDoc: Record<string, unknown>, ref: string): unknown {
  if (!ref.startsWith('#/')) {
    return undefined;
  }
  const segments = ref
    .slice(2)
    .split('/')
    .map((seg) => seg.replace(/~1/g, '/').replace(/~0/g, '~'));
  let current: unknown = rootDoc;
  for (const seg of segments) {
    if (!isRecord(current) || !(seg in current)) {
      return undefined;
    }
    current = current[seg];
  }
  return current;
}

const VALID_JSON_TYPES = new Set(['string', 'integer', 'number', 'boolean', 'object', 'array']);

function normalizeType(
  rawType: unknown,
): { type: string; nullable: boolean; allowedTypes?: string[] } | null {
  if (typeof rawType === 'string') {
    return { type: rawType, nullable: false };
  }
  if (Array.isArray(rawType)) {
    const nullable = rawType.includes('null');
    const nonNull = rawType.filter((item): item is string => typeof item === 'string' && item !== 'null');
    if (nonNull.length === 1 && rawType.length === (nullable ? 2 : 1)) {
      return { type: nonNull[0], nullable };
    }
    if (nonNull.length > 1 && nonNull.every((t) => VALID_JSON_TYPES.has(t))) {
      return { type: 'any', nullable, allowedTypes: nonNull };
    }
  }
  return null;
}

function resolveNode(
  node: unknown,
  rootDoc: Record<string, unknown>,
  refDepth: number,
  activeRefs: Set<string>,
  inArrayItem: boolean,
): { ok: true; value: ResolvedSchemaNode } | { ok: false; reason: string } {
  if (!isRecord(node)) {
    return { ok: false, reason: 'Schema 节点必须是 JSON 对象' };
  }

  for (const kw of UNSUPPORTED_COMBINATORS) {
    if (kw in node) {
      return { ok: false, reason: `暂不支持组合或条件关键字 "${kw}"` };
    }
  }

  if (typeof node.$ref === 'string') {
    const ref = node.$ref;
    if (activeRefs.has(ref)) {
      return { ok: false, reason: `检测到循环 $ref 引用: ${ref}` };
    }
    if (refDepth >= MAX_REF_DEPTH) {
      return { ok: false, reason: `$ref 引用嵌套深度超过上限 ${MAX_REF_DEPTH}` };
    }
    const target = lookupJsonPointer(rootDoc, ref);
    if (!isRecord(target)) {
      return { ok: false, reason: `无法解析本地 $ref 引用: ${ref}` };
    }
    const nextRefs = new Set(activeRefs);
    nextRefs.add(ref);
    // 合并外层标注字段（title/description/default）覆盖目标节点描述
    const merged: Record<string, unknown> = { ...target };
    if (typeof node.title === 'string') merged.title = node.title;
    if (typeof node.description === 'string') merged.description = node.description;
    if ('default' in node) merged.default = node.default;
    return resolveNode(merged, rootDoc, refDepth + 1, nextRefs, inArrayItem);
  }

  const normalized = normalizeType(node.type);
  const inferredType =
    normalized ??
    (isRecord(node.properties)
      ? { type: 'object', nullable: false }
      : node.type === undefined && !('items' in node)
        ? { type: 'any', nullable: true }
        : null);
  if (!inferredType) {
    return { ok: false, reason: '存在缺失或不支持的联合 type 定义' };
  }

  const base: BaseResolvedSchema = {
    title: typeof node.title === 'string' ? node.title : undefined,
    description: typeof node.description === 'string' ? node.description : undefined,
    nullable: inferredType.nullable,
    defaultValue: 'default' in node ? node.default : undefined,
  };

  switch (inferredType.type) {
    case 'object': {
      // 动态字典（如 Map<String, V>）超出强类型静态表单范围，主动降级至原始 JSON 编辑器
      if (node.additionalProperties !== undefined && node.additionalProperties !== false) {
        return { ok: false, reason: '暂不支持动态键值对象（additionalProperties）' };
      }
      const propsRaw = isRecord(node.properties) ? node.properties : {};
      const requiredRaw = Array.isArray(node.required)
        ? node.required.filter((item): item is string => typeof item === 'string')
        : [];
      const properties: Record<string, ResolvedSchemaNode> = {};
      for (const [key, propNode] of Object.entries(propsRaw)) {
        const resolvedProp = resolveNode(propNode, rootDoc, refDepth, activeRefs, false);
        if (!resolvedProp.ok) {
          return { ok: false, reason: `字段 "${key}": ${resolvedProp.reason}` };
        }
        if (inArrayItem && (resolvedProp.value.kind === 'object' || resolvedProp.value.kind === 'array')) {
          return { ok: false, reason: `数组对象项字段 "${key}" 超出扁平对象支持范围` };
        }
        properties[key] = resolvedProp.value;
      }
      return {
        ok: true,
        value: {
          kind: 'object',
          ...base,
          properties,
          required: requiredRaw,
        },
      };
    }

    case 'string': {
      const formatRaw = typeof node.format === 'string' ? node.format : undefined;
      if (formatRaw && !SUPPORTED_FORMATS.has(formatRaw as SupportedFormat)) {
        return { ok: false, reason: `暂不支持字符串 format "${formatRaw}"` };
      }
      const enumValues = Array.isArray(node.enum)
        ? node.enum.filter((v): v is string => typeof v === 'string')
        : undefined;
      if (Array.isArray(node.enum) && enumValues && enumValues.length !== node.enum.length) {
        return { ok: false, reason: 'string enum 包含非字符串项' };
      }
      return {
        ok: true,
        value: {
          kind: 'string',
          ...base,
          enumValues,
          format: formatRaw as SupportedFormat | undefined,
          minLength: typeof node.minLength === 'number' ? node.minLength : undefined,
          maxLength: typeof node.maxLength === 'number' ? node.maxLength : undefined,
          pattern: typeof node.pattern === 'string' ? node.pattern : undefined,
        },
      };
    }

    case 'integer':
    case 'number': {
      const enumValues = Array.isArray(node.enum)
        ? node.enum.filter((v): v is number => typeof v === 'number')
        : undefined;
      if (Array.isArray(node.enum) && enumValues && enumValues.length !== node.enum.length) {
        return { ok: false, reason: `${inferredType.type} enum 包含非数字项` };
      }
      return {
        ok: true,
        value: {
          kind: inferredType.type,
          ...base,
          enumValues,
          minimum: typeof node.minimum === 'number' ? node.minimum : undefined,
          maximum: typeof node.maximum === 'number' ? node.maximum : undefined,
        },
      };
    }

    case 'boolean':
      return {
        ok: true,
        value: {
          kind: 'boolean',
          ...base,
        },
      };

    case 'any':
      return {
        ok: true,
        value: {
          kind: 'any',
          ...base,
          allowedTypes: inferredType.allowedTypes,
        },
      };

    case 'array': {
      if (inArrayItem) {
        return { ok: false, reason: '暂不支持多维嵌套数组' };
      }
      if (!('items' in node)) {
        return { ok: false, reason: '数组缺少 items 定义' };
      }
      const resolvedItems = resolveNode(node.items, rootDoc, refDepth, activeRefs, true);
      if (!resolvedItems.ok) {
        return { ok: false, reason: `数组元素: ${resolvedItems.reason}` };
      }
      if (resolvedItems.value.kind === 'array') {
        return { ok: false, reason: '暂不支持多维嵌套数组' };
      }
      return {
        ok: true,
        value: {
          kind: 'array',
          ...base,
          items: resolvedItems.value,
          minItems: typeof node.minItems === 'number' ? node.minItems : undefined,
          maxItems: typeof node.maxItems === 'number' ? node.maxItems : undefined,
        },
      };
    }

    default:
      return { ok: false, reason: `暂不支持类型 "${inferredType.type}"` };
  }
}

export function parseSchemaDocument(rawSchema?: string | null): SchemaParseResult {
  if (!rawSchema || rawSchema.trim().length === 0) {
    return { supported: false, reason: '当前任务未声明参数 Schema' };
  }
  let doc: unknown;
  try {
    doc = JSON.parse(rawSchema);
  } catch (err) {
    return {
      supported: false,
      reason: `Schema JSON 语法错误: ${err instanceof Error ? err.message : String(err)}`,
    };
  }
  if (!isRecord(doc)) {
    return { supported: false, reason: 'Schema 根节点必须是 JSON 对象' };
  }
  const resolved = resolveNode(doc, doc, 0, new Set(), false);
  if (!resolved.ok) {
    return { supported: false, reason: resolved.reason };
  }
  if (resolved.value.kind !== 'object') {
    return { supported: false, reason: '根参数 Schema 必须为 object 类型' };
  }
  return { supported: true, root: resolved.value };
}

export function buildEmptyItemValue(schema: ResolvedSchemaNode): unknown {
  if (schema.defaultValue !== undefined) {
    return structuredClone(schema.defaultValue);
  }
  switch (schema.kind) {
    case 'string':
      return schema.enumValues && schema.enumValues.length > 0 ? schema.enumValues[0] : '';
    case 'integer':
    case 'number':
      return schema.minimum ?? 0;
    case 'boolean':
      return false;
    case 'any':
      return '';
    case 'array':
      return [];
    case 'object': {
      const obj: Record<string, unknown> = {};
      for (const [k, prop] of Object.entries(schema.properties)) {
        if (prop.defaultValue !== undefined) {
          obj[k] = structuredClone(prop.defaultValue);
        } else if (schema.required.includes(k)) {
          obj[k] = buildEmptyItemValue(prop);
        }
      }
      return obj;
    }
  }
}

function applyNestedDefaults(schema: ObjectSchemaNode, target: Record<string, unknown>): void {
  for (const [key, prop] of Object.entries(schema.properties)) {
    if (key in target) {
      if (prop.kind === 'object' && isRecord(target[key])) {
        applyNestedDefaults(prop, target[key]);
      }
      continue;
    }
    if (prop.defaultValue !== undefined) {
      target[key] = structuredClone(prop.defaultValue);
    } else if (prop.kind === 'object') {
      const nested: Record<string, unknown> = {};
      applyNestedDefaults(prop, nested);
      if (Object.keys(nested).length > 0) {
        target[key] = nested;
      }
    }
  }
}

export function buildInitialValue(root: ObjectSchemaNode, seed?: unknown): Record<string, unknown> {
  const result: Record<string, unknown> = {};
  if (isRecord(seed)) {
    for (const [key, val] of Object.entries(seed)) {
      result[key] = structuredClone(val);
    }
  }
  applyNestedDefaults(root, result);
  return result;
}

function isValidFormat(value: string, format: SupportedFormat): boolean {
  switch (format) {
    case 'email':
      return EMAIL_REGEX.test(value);
    case 'uri': {
      try {
        const parsed = new URL(value);
        return parsed.protocol === 'http:' || parsed.protocol === 'https:';
      } catch {
        return false;
      }
    }
    case 'date': {
      if (!DATE_REGEX.test(value)) return false;
      const dt = new Date(`${value}T00:00:00Z`);
      return !Number.isNaN(dt.getTime()) && dt.toISOString().startsWith(value);
    }
    case 'date-time': {
      if (!DATE_TIME_REGEX.test(value)) return false;
      const datePart = value.slice(0, 10);
      const dt = new Date(`${datePart}T00:00:00Z`);
      if (Number.isNaN(dt.getTime()) || !dt.toISOString().startsWith(datePart)) {
        return false;
      }
      return !Number.isNaN(Date.parse(value));
    }
  }
}

function validateNode(
  schema: ResolvedSchemaNode,
  value: unknown,
  path: string,
  required: boolean,
  errors: Record<string, string>,
): void {
  const isMissing = value === undefined || value === null || (schema.kind === 'string' && value === '');
  if (value === null && schema.nullable) {
    return;
  }
  if (isMissing) {
    if (required) {
      errors[path] = '此字段为必填项';
    }
    return;
  }

  switch (schema.kind) {
    case 'string': {
      if (typeof value !== 'string') {
        errors[path] = '必须为字符串';
        return;
      }
      if (schema.enumValues && !schema.enumValues.includes(value)) {
        errors[path] = `必须为可选枚举值之一: ${schema.enumValues.join(' / ')}`;
        return;
      }
      if (schema.minLength !== undefined && value.length < schema.minLength) {
        errors[path] = `长度不能少于 ${schema.minLength} 个字符`;
        return;
      }
      if (schema.maxLength !== undefined && value.length > schema.maxLength) {
        errors[path] = `长度不能超过 ${schema.maxLength} 个字符`;
        return;
      }
      if (schema.pattern) {
        try {
          const regex = new RegExp(schema.pattern);
          if (!regex.test(value)) {
            errors[path] = `格式不符合正则规则 ${schema.pattern}`;
            return;
          }
        } catch {
          errors[path] = 'Schema 正则表达式非法';
          return;
        }
      }
      if (schema.format && !isValidFormat(value, schema.format)) {
        const formatLabels: Record<SupportedFormat, string> = {
          email: '请输入合法邮箱地址（如 user@example.com）',
          uri: '请输入合法 http(s) URL 地址',
          date: '请输入合法日期（YYYY-MM-DD）',
          'date-time': '请输入合法 ISO-8601 日期时间（含时区）',
        };
        errors[path] = formatLabels[schema.format];
      }
      return;
    }

    case 'integer':
    case 'number': {
      if (typeof value !== 'number' || !Number.isFinite(value)) {
        errors[path] = schema.kind === 'integer' ? '必须为整数' : '必须为合法数字';
        return;
      }
      if (schema.kind === 'integer' && !Number.isInteger(value)) {
        errors[path] = '必须为整数，不支持小数';
        return;
      }
      if (schema.enumValues && !schema.enumValues.includes(value)) {
        errors[path] = `必须为可选值之一: ${schema.enumValues.join(' / ')}`;
        return;
      }
      if (schema.minimum !== undefined && value < schema.minimum) {
        errors[path] = `数值不能小于 ${schema.minimum}`;
        return;
      }
      if (schema.maximum !== undefined && value > schema.maximum) {
        errors[path] = `数值不能大于 ${schema.maximum}`;
      }
      return;
    }

    case 'boolean': {
      if (typeof value !== 'boolean') {
        errors[path] = '必须为布尔值';
      }
      return;
    }

    case 'any': {
      if (schema.allowedTypes && schema.allowedTypes.length > 0) {
        const matches = schema.allowedTypes.some((t) => {
          if (t === 'string') return typeof value === 'string';
          if (t === 'number') return typeof value === 'number' && Number.isFinite(value);
          if (t === 'integer') return typeof value === 'number' && Number.isInteger(value);
          if (t === 'boolean') return typeof value === 'boolean';
          if (t === 'array') return Array.isArray(value);
          if (t === 'object') return isRecord(value);
          return false;
        });
        if (!matches) {
          errors[path] = `值类型必须为以下之一: ${schema.allowedTypes.join(' / ')}`;
        }
      }
      return;
    }

    case 'array': {
      if (!Array.isArray(value)) {
        errors[path] = '必须为数组';
        return;
      }
      if (schema.minItems !== undefined && value.length < schema.minItems) {
        errors[path] = `至少需要包含 ${schema.minItems} 项`;
      }
      if (schema.maxItems !== undefined && value.length > schema.maxItems) {
        errors[path] = `最多允许包含 ${schema.maxItems} 项`;
      }
      value.forEach((item, index) => {
        validateNode(schema.items, item, `${path}[${index}]`, true, errors);
      });
      return;
    }

    case 'object': {
      if (!isRecord(value)) {
        errors[path] = '必须为 JSON 对象';
        return;
      }
      for (const [propKey, propSchema] of Object.entries(schema.properties)) {
        validateNode(
          propSchema,
          value[propKey],
          `${path}.${propKey}`,
          schema.required.includes(propKey),
          errors,
        );
      }
    }
  }
}

export function validateValueAgainstSchema(
  root: ObjectSchemaNode,
  value: unknown,
): Record<string, string> {
  const errors: Record<string, string> = {};
  validateNode(root, value, '$', true, errors);
  return errors;
}
