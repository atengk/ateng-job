/**
 * 轻薄 JSON Schema Draft 2020-12 递归动态表单渲染器。
 *
 * <p>原生支持「可视化表单 ↔ 原始 JSON」一键双向切换；遇到超纲复杂 Schema
 * （如 $ref 深度 > 5、循环引用、组合关键字）自动锁定原始 JSON 模式并展示清晰提示。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { AlertTriangle, Code2, FormInput, Plus, Trash2 } from 'lucide-react';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';
import {
  buildEmptyItemValue,
  buildInitialValue,
  parseSchemaDocument,
  validateValueAgainstSchema,
  type AnySchemaNode,
  type ArraySchemaNode,
  type ObjectSchemaNode,
  type ResolvedSchemaNode,
} from './schemaEngine';

export interface SchemaDynamicFormProps {
  schemaJson?: string | null;
  defaultParamsJson?: string | null;
  submitLabel?: string;
  submitting?: boolean;
  onCancel?: () => void;
  onSubmit: (params: Record<string, unknown> | undefined) => void | Promise<void>;
  /** 附加到表单提交按钮前方的额外字段区（如 bizKey、延迟毫秒数）。 */
  extraFields?: React.ReactNode;
}

function parseSeedObject(raw?: string | null): Record<string, unknown> | undefined {
  if (!raw || raw.trim().length === 0) {
    return undefined;
  }
  try {
    const parsed = JSON.parse(raw) as unknown;
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>;
    }
  } catch {
    return undefined;
  }
  return undefined;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

const INPUT_CLASS =
  'console-field-input w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-3 py-2 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] transition-colors';

export function SchemaDynamicForm({
  schemaJson,
  defaultParamsJson,
  submitLabel = '确认提交',
  submitting = false,
  onCancel,
  onSubmit,
  extraFields,
}: SchemaDynamicFormProps) {
  const idPrefix = useId();
  const formRef = useRef<HTMLFormElement>(null);

  const parsedSchema = useMemo(() => parseSchemaDocument(schemaJson), [schemaJson]);
  const seedObject = useMemo(() => parseSeedObject(defaultParamsJson), [defaultParamsJson]);

  const initialFormValue = useMemo(() => {
    if (parsedSchema.supported) {
      return buildInitialValue(parsedSchema.root, seedObject);
    }
    return seedObject ?? {};
  }, [parsedSchema, seedObject]);

  const [mode, setMode] = useState<'form' | 'json'>(parsedSchema.supported ? 'form' : 'json');
  const [formValue, setFormValue] = useState<Record<string, unknown>>(initialFormValue);
  const [rawJsonText, setRawJsonText] = useState<string>(() =>
    Object.keys(initialFormValue).length > 0 ? JSON.stringify(initialFormValue, null, 2) : '{}',
  );
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [rawJsonError, setRawJsonError] = useState<string | null>(null);

  const switchToJson = () => {
    setRawJsonError(null);
    setRawJsonText(JSON.stringify(formValue, null, 2));
    setMode('json');
  };

  const switchToForm = () => {
    if (!parsedSchema.supported) {
      return;
    }
    const trimmed = rawJsonText.trim();
    if (trimmed.length === 0) {
      setRawJsonError(null);
      setErrors({});
      setFormValue(buildInitialValue(parsedSchema.root));
      setMode('form');
      return;
    }
    try {
      const parsed = JSON.parse(trimmed) as unknown;
      if (!isRecord(parsed)) {
        setRawJsonError('参数根节点必须是 JSON 对象（例如 {"key": "value"}）');
        return;
      }
      setRawJsonError(null);
      setErrors({});
      setFormValue(parsed);
      setMode('form');
    } catch (err) {
      setRawJsonError(`JSON 语法错误：${err instanceof Error ? err.message : String(err)}`);
    }
  };

  const clearErrorSubtree = (path: string) => {
    setErrors((prev) => {
      let changed = false;
      const next: Record<string, string> = {};
      for (const [k, v] of Object.entries(prev)) {
        if (k === path || k.startsWith(`${path}.`) || k.startsWith(`${path}[`)) {
          changed = true;
        } else {
          next[k] = v;
        }
      }
      return changed ? next : prev;
    });
  };

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (mode === 'json') {
      const trimmed = rawJsonText.trim();
      if (trimmed.length === 0) {
        setRawJsonError(null);
        await onSubmit(undefined);
        return;
      }
      let parsed: unknown;
      try {
        parsed = JSON.parse(trimmed);
      } catch (err) {
        setRawJsonError(`JSON 语法错误：${err instanceof Error ? err.message : String(err)}`);
        return;
      }
      if (!isRecord(parsed)) {
        setRawJsonError('参数根节点必须是 JSON 对象');
        return;
      }
      setRawJsonError(null);
      await onSubmit(parsed);
      return;
    }

    if (!parsedSchema.supported) {
      await onSubmit(undefined);
      return;
    }

    const validationErrors = validateValueAgainstSchema(parsedSchema.root, formValue);
    setErrors(validationErrors);
    const errorPaths = Object.keys(validationErrors);
    if (errorPaths.length > 0) {
      // 聚焦首个非法字段以提升键盘与读屏无障碍体验
      const firstId = `${idPrefix}-${errorPaths[0]}`;
      const target = document.getElementById(firstId);
      if (target instanceof HTMLElement) {
        target.focus();
      }
      return;
    }
    await onSubmit(Object.keys(formValue).length > 0 ? formValue : undefined);
  };

  return (
    <form ref={formRef} onSubmit={handleSubmit} noValidate className="space-y-4">
      <div className="flex items-center justify-between border-b border-[var(--border-subtle)] pb-2">
        <div
          role="tablist"
          aria-label="参数编辑模式"
          className="flex items-center gap-4"
          onKeyDown={(e) => {
            if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') {
              e.preventDefault();
              if (mode === 'form') {
                switchToJson();
                document.getElementById(`${idPrefix}-tab-json`)?.focus();
              } else if (parsedSchema.supported) {
                switchToForm();
                document.getElementById(`${idPrefix}-tab-form`)?.focus();
              }
            }
          }}
        >
          <button
            id={`${idPrefix}-tab-form`}
            type="button"
            role="tab"
            aria-selected={mode === 'form'}
            aria-controls={`${idPrefix}-panel-form`}
            tabIndex={mode === 'form' ? 0 : -1}
            disabled={!parsedSchema.supported}
            onClick={switchToForm}
            className={cn(
              'relative inline-flex items-center gap-1.5 pb-2 text-xs font-medium transition-colors cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed',
              mode === 'form'
                ? 'text-[var(--brand)] after:absolute after:inset-x-0 after:bottom-[-9px] after:border-b-2 after:border-[var(--brand)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            )}
          >
            <FormInput className="size-3.5" aria-hidden="true" />
            可视化表单
          </button>
          <button
            id={`${idPrefix}-tab-json`}
            type="button"
            role="tab"
            aria-selected={mode === 'json'}
            aria-controls={`${idPrefix}-panel-json`}
            tabIndex={mode === 'json' ? 0 : -1}
            onClick={switchToJson}
            className={cn(
              'relative inline-flex items-center gap-1.5 pb-2 text-xs font-medium transition-colors cursor-pointer',
              mode === 'json'
                ? 'text-[var(--brand)] after:absolute after:inset-x-0 after:bottom-[-9px] after:border-b-2 after:border-[var(--brand)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            )}
          >
            <Code2 className="size-3.5" aria-hidden="true" />
            原始 JSON
          </button>
        </div>
      </div>

      {!parsedSchema.supported && (
        <div
          role="status"
          className="flex items-start gap-2 rounded-lg border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-700 dark:text-amber-300"
        >
          <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
          <span>已自动降级为原始 JSON 模式：{parsedSchema.reason}</span>
        </div>
      )}

      {mode === 'form' && parsedSchema.supported ? (
        <div
          id={`${idPrefix}-panel-form`}
          role="tabpanel"
          aria-labelledby={`${idPrefix}-tab-form`}
        >
          <ObjectFields
            idPrefix={idPrefix}
            schema={parsedSchema.root}
            value={formValue}
            path="$"
            errors={errors}
            onChange={(next) => setFormValue(next)}
            onClearError={clearErrorSubtree}
          />
        </div>
      ) : (
        <div
          id={`${idPrefix}-panel-json`}
          role="tabpanel"
          aria-labelledby={`${idPrefix}-tab-json`}
          className="space-y-1.5"
        >
          <label
            htmlFor={`${idPrefix}-raw-json`}
            className="block text-xs font-medium text-[var(--text-secondary)]"
          >
            原始 JSON 参数
          </label>
          <textarea
            id={`${idPrefix}-raw-json`}
            rows={8}
            spellCheck={false}
            value={rawJsonText}
            aria-invalid={rawJsonError ? 'true' : 'false'}
            aria-describedby={rawJsonError ? `${idPrefix}-raw-json-error` : undefined}
            onChange={(e) => {
              setRawJsonText(e.target.value);
              if (rawJsonError) setRawJsonError(null);
            }}
            className={cn(INPUT_CLASS, 'font-mono-tabular min-h-[160px] resize-y text-xs leading-5')}
            placeholder='{"orderNo": "ORD-202601"}'
          />
          {rawJsonError && (
            <p id={`${idPrefix}-raw-json-error`} role="alert" className="text-xs text-[var(--status-danger)]">
              {rawJsonError}
            </p>
          )}
        </div>
      )}

      {extraFields}

      <div className="flex items-center justify-end gap-2 border-t border-[var(--border-subtle)] pt-3">
        {onCancel && (
          <Button type="button" variant="secondary" onClick={onCancel} disabled={submitting}>
            取消
          </Button>
        )}
        <Button type="submit" variant="primary" disabled={submitting}>
          {submitting ? '提交中...' : submitLabel}
        </Button>
      </div>
    </form>
  );
}

interface ObjectFieldsProps {
  idPrefix: string;
  schema: ObjectSchemaNode;
  value: Record<string, unknown>;
  path: string;
  errors: Record<string, string>;
  onChange: (next: Record<string, unknown>) => void;
  onClearError: (path: string) => void;
}

function ObjectFields({
  idPrefix,
  schema,
  value,
  path,
  errors,
  onChange,
  onClearError,
}: ObjectFieldsProps) {
  const entries = Object.entries(schema.properties);
  if (entries.length === 0) {
    return <p className="text-xs text-[var(--text-muted)]">该任务无强类型入参字段，可直接触发或切换至原始 JSON 传入自定义载荷。</p>;
  }

  return (
    <div className="space-y-3.5">
      {entries.map(([key, propSchema]) => {
        const fieldPath = `${path}.${key}`;
        const required = schema.required.includes(key);
        const setField = (nextVal: unknown) => {
          const nextObj = { ...value };
          if (nextVal === undefined) {
            delete nextObj[key];
          } else {
            nextObj[key] = nextVal;
          }
          onChange(nextObj);
          onClearError(fieldPath);
        };
        return (
          <FieldNode
            key={fieldPath}
            idPrefix={idPrefix}
            name={key}
            schema={propSchema}
            value={value[key]}
            path={fieldPath}
            required={required}
            errors={errors}
            onChange={setField}
            onClearError={onClearError}
          />
        );
      })}
    </div>
  );
}

interface FieldNodeProps {
  idPrefix: string;
  name: string;
  schema: ResolvedSchemaNode;
  value: unknown;
  path: string;
  required: boolean;
  errors: Record<string, string>;
  onChange: (next: unknown) => void;
  onClearError: (path: string) => void;
}

function FieldNode({
  idPrefix,
  name,
  schema,
  value,
  path,
  required,
  errors,
  onChange,
  onClearError,
}: FieldNodeProps) {
  const controlId = `${idPrefix}-${path}`;
  const errorId = `${controlId}-err`;
  const hintId = `${controlId}-hint`;
  const error = errors[path];
  const labelText = schema.title ?? name;
  const describedBy = [schema.description ? hintId : null, error ? errorId : null]
    .filter(Boolean)
    .join(' ');

  if (schema.kind === 'object') {
    return (
      <fieldset className="rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3">
        <legend className="px-1 text-xs font-semibold text-[var(--text-primary)]">
          {labelText}
          {required && <span className="ml-0.5 text-[var(--status-danger)]">*</span>}
        </legend>
        {schema.description && (
          <p className="mb-2 text-[11px] text-[var(--text-secondary)]">{schema.description}</p>
        )}
        <ObjectFields
          idPrefix={idPrefix}
          schema={schema}
          value={isRecord(value) ? value : {}}
          path={path}
          errors={errors}
          onChange={onChange}
          onClearError={onClearError}
        />
      </fieldset>
    );
  }

  if (schema.kind === 'array') {
    return (
      <ArrayField
        idPrefix={idPrefix}
        name={name}
        labelText={labelText}
        schema={schema}
        value={Array.isArray(value) ? value : []}
        path={path}
        required={required}
        errors={errors}
        onChange={onChange}
        onClearError={onClearError}
      />
    );
  }

  if (schema.kind === 'any') {
    return (
      <AnyFieldInput
        controlId={controlId}
        hintId={hintId}
        errorId={errorId}
        labelText={labelText}
        schema={schema}
        value={value}
        required={required}
        error={error}
        describedBy={describedBy}
        onChange={onChange}
      />
    );
  }

  if (schema.kind === 'boolean') {
    return (
      <div className="space-y-1">
        <label htmlFor={controlId} className="inline-flex items-center gap-2 text-sm text-[var(--text-primary)] cursor-pointer">
          <input
            id={controlId}
            type="checkbox"
            checked={Boolean(value)}
            aria-invalid={error ? 'true' : 'false'}
            aria-describedby={describedBy || undefined}
            onChange={(e) => onChange(e.target.checked)}
            className="size-4 rounded border-[var(--border-strong)] accent-[var(--brand)]"
          />
          <span>{labelText}</span>
          {required && <span className="text-[var(--status-danger)]">*</span>}
        </label>
        {schema.description && (
          <p id={hintId} className="pl-6 text-[11px] text-[var(--text-secondary)]">{schema.description}</p>
        )}
        {error && (
          <p id={errorId} role="alert" className="pl-6 text-xs text-[var(--status-danger)]">{error}</p>
        )}
      </div>
    );
  }

  if (schema.kind === 'string' && schema.enumValues && schema.enumValues.length > 0) {
    return (
      <div className="space-y-1">
        <label htmlFor={controlId} className="block text-xs font-medium text-[var(--text-primary)]">
          {labelText}
          {required && <span className="ml-0.5 text-[var(--status-danger)]">*</span>}
        </label>
        {schema.description && (
          <p id={hintId} className="text-[11px] text-[var(--text-secondary)]">{schema.description}</p>
        )}
        <select
          id={controlId}
          value={typeof value === 'string' ? value : ''}
          aria-invalid={error ? 'true' : 'false'}
          aria-describedby={describedBy || undefined}
          onChange={(e) => onChange(e.target.value === '' ? undefined : e.target.value)}
          className={INPUT_CLASS}
        >
          <option value="">请选择</option>
          {schema.enumValues.map((opt) => (
            <option key={opt} value={opt}>
              {opt}
            </option>
          ))}
        </select>
        {error && (
          <p id={errorId} role="alert" className="text-xs text-[var(--status-danger)]">{error}</p>
        )}
      </div>
    );
  }

  if (schema.kind !== 'string') {
    if (schema.enumValues && schema.enumValues.length > 0) {
      return (
        <div className="space-y-1">
          <label htmlFor={controlId} className="block text-xs font-medium text-[var(--text-primary)]">
            {labelText}
            {required && <span className="ml-0.5 text-[var(--status-danger)]">*</span>}
          </label>
          {schema.description && (
            <p id={hintId} className="text-[11px] text-[var(--text-secondary)]">{schema.description}</p>
          )}
          <select
            id={controlId}
            value={typeof value === 'number' && Number.isFinite(value) ? String(value) : ''}
            aria-invalid={error ? 'true' : 'false'}
            aria-describedby={describedBy || undefined}
            onChange={(e) => onChange(e.target.value === '' ? undefined : Number(e.target.value))}
            className={cn(INPUT_CLASS, 'font-mono-tabular')}
          >
            <option value="">请选择</option>
            {schema.enumValues.map((opt) => (
              <option key={opt} value={String(opt)}>
                {opt}
              </option>
            ))}
          </select>
          {error && (
            <p id={errorId} role="alert" className="text-xs text-[var(--status-danger)]">{error}</p>
          )}
        </div>
      );
    }
    const displayValue = typeof value === 'number' && Number.isFinite(value) ? String(value) : '';
    return (
      <div className="space-y-1">
        <label htmlFor={controlId} className="block text-xs font-medium text-[var(--text-primary)]">
          {labelText}
          {required && <span className="ml-0.5 text-[var(--status-danger)]">*</span>}
        </label>
        {schema.description && (
          <p id={hintId} className="text-[11px] text-[var(--text-secondary)]">{schema.description}</p>
        )}
        <input
          id={controlId}
          type="number"
          step={schema.kind === 'integer' ? '1' : 'any'}
          min={schema.minimum}
          max={schema.maximum}
          value={displayValue}
          aria-invalid={error ? 'true' : 'false'}
          aria-describedby={describedBy || undefined}
          onChange={(e) => {
            const raw = e.target.value;
            if (raw.trim() === '') {
              onChange(undefined);
            } else {
              const num = Number(raw);
              onChange(Number.isNaN(num) ? undefined : num);
            }
          }}
          className={cn(INPUT_CLASS, 'font-mono-tabular')}
        />
        {error && (
          <p id={errorId} role="alert" className="text-xs text-[var(--status-danger)]">{error}</p>
        )}
      </div>
    );
  }

  const inputType =
    schema.format === 'email'
      ? 'email'
      : schema.format === 'uri'
        ? 'url'
        : schema.format === 'date'
          ? 'date'
          : 'text';

  return (
    <div className="space-y-1">
      <label htmlFor={controlId} className="block text-xs font-medium text-[var(--text-primary)]">
        {labelText}
        {required && <span className="ml-0.5 text-[var(--status-danger)]">*</span>}
      </label>
      {schema.description && (
        <p id={hintId} className="text-[11px] text-[var(--text-secondary)]">{schema.description}</p>
      )}
      <input
        id={controlId}
        type={inputType}
        value={typeof value === 'string' ? value : ''}
        autoCorrect="off"
        autoCapitalize="none"
        spellCheck={false}
        placeholder={schema.format === 'date-time' ? '2026-12-28T08:00:00Z' : undefined}
        aria-invalid={error ? 'true' : 'false'}
        aria-describedby={describedBy || undefined}
        onChange={(e) => onChange(e.target.value)}
        className={INPUT_CLASS}
      />
      {error && (
        <p id={errorId} role="alert" className="text-xs text-[var(--status-danger)]">{error}</p>
      )}
    </div>
  );
}

interface ArrayFieldProps {
  idPrefix: string;
  name: string;
  labelText: string;
  schema: ArraySchemaNode;
  value: unknown[];
  path: string;
  required: boolean;
  errors: Record<string, string>;
  onChange: (next: unknown) => void;
  onClearError: (path: string) => void;
}

function ArrayField({
  idPrefix,
  name,
  labelText,
  schema,
  value,
  path,
  required,
  errors,
  onChange,
  onClearError,
}: ArrayFieldProps) {
  const arrayError = errors[path];
  const fieldsetId = `${idPrefix}-${path}`;
  return (
    <fieldset
      id={fieldsetId}
      tabIndex={-1}
      className="rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3 space-y-2.5 focus:outline-2 focus:outline-[var(--brand)]"
    >
      <legend className="px-1 text-xs font-semibold text-[var(--text-primary)]">
        {labelText}
        {required && <span className="ml-0.5 text-[var(--status-danger)]">*</span>}
      </legend>
      <div className="flex items-center justify-between gap-2">
        {schema.description ? (
          <p className="text-[11px] text-[var(--text-secondary)]">{schema.description}</p>
        ) : (
          <span />
        )}
        <Button
          type="button"
          size="sm"
          variant="secondary"
          aria-label={`添加 ${name}`}
          onClick={() => {
            onChange([...value, buildEmptyItemValue(schema.items)]);
            onClearError(path);
          }}
        >
          <Plus className="size-3.5" aria-hidden="true" />
          添加项
        </Button>
      </div>
      {arrayError && (
        <p role="alert" className="text-xs text-[var(--status-danger)]">{arrayError}</p>
      )}
      {value.length === 0 ? (
        <p className="text-[11px] text-[var(--text-muted)]">暂无条目，点击右上角「添加项」新增。</p>
      ) : (
        <div className="space-y-2">
          {value.map((item, idx) => {
            const itemPath = `${path}[${idx}]`;
            return (
              <div
                key={itemPath}
                className="flex items-start gap-2 rounded-md border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-2"
              >
                <div className="min-w-0 flex-1">
                  <FieldNode
                    idPrefix={idPrefix}
                    name={`${name} [${idx + 1}]`}
                    schema={schema.items}
                    value={item}
                    path={itemPath}
                    required
                    errors={errors}
                    onChange={(nextItem) => {
                      const cloned = [...value];
                      cloned[idx] = nextItem;
                      onChange(cloned);
                    }}
                    onClearError={onClearError}
                  />
                </div>
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  aria-label={`删除 ${name} 第 ${idx + 1} 项`}
                  onClick={() => {
                    onChange(value.filter((_, i) => i !== idx));
                    onClearError(path);
                  }}
                >
                  <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                </Button>
              </div>
            );
          })}
        </div>
      )}
    </fieldset>
  );
}

function formatAnyValueForInput(value: unknown): string {
  if (value === undefined) return '';
  if (value === null) return 'null';
  if (typeof value === 'string') return value;
  try {
    return JSON.stringify(value);
  } catch {
    return String(value);
  }
}

function parseAnyInputValue(raw: string, schema: AnySchemaNode): unknown {
  if (raw === '') {
    return undefined;
  }
  const trimmed = raw.trim();
  if (trimmed === 'null' && schema.nullable) {
    return null;
  }
  const allowType = (t: string) =>
    !schema.allowedTypes || schema.allowedTypes.length === 0 || schema.allowedTypes.includes(t);

  if (trimmed === 'true' && allowType('boolean')) return true;
  if (trimmed === 'false' && allowType('boolean')) return false;

  if (/^-?(?:0|[1-9]\d*)(?:\.\d+)?$/.test(trimmed)) {
    const num = Number(trimmed);
    if (Number.isFinite(num)) {
      if (Number.isInteger(num) && (allowType('integer') || allowType('number'))) {
        return num;
      }
      if (allowType('number')) {
        return num;
      }
    }
  }

  if (
    (trimmed.startsWith('{') && trimmed.endsWith('}')) ||
    (trimmed.startsWith('[') && trimmed.endsWith(']'))
  ) {
    try {
      const parsed = JSON.parse(trimmed) as unknown;
      if (Array.isArray(parsed) && allowType('array')) return parsed;
      if (isRecord(parsed) && allowType('object')) return parsed;
    } catch {
      // 未输入完成的 JSON 暂按字符串保留，避免输入过程闪烁报错
    }
  }

  return raw;
}

function AnyFieldInput({
  controlId,
  hintId,
  errorId,
  labelText,
  schema,
  value,
  required,
  error,
  describedBy,
  onChange,
}: {
  controlId: string;
  hintId: string;
  errorId: string;
  labelText: string;
  schema: AnySchemaNode;
  value: unknown;
  required: boolean;
  error?: string;
  describedBy: string;
  onChange: (next: unknown) => void;
}) {
  const [text, setText] = useState<string>(() => formatAnyValueForInput(value));
  const lastEmittedRef = useRef<unknown>(value);

  useEffect(() => {
    if (!Object.is(value, lastEmittedRef.current)) {
      lastEmittedRef.current = value;
      setText(formatAnyValueForInput(value));
    }
  }, [value]);

  const typeHint =
    schema.allowedTypes && schema.allowedTypes.length > 0
      ? `支持 ${schema.allowedTypes.join(' / ')}`
      : '支持文本、数字、布尔或 JSON 值';

  return (
    <div className="space-y-1">
      <label htmlFor={controlId} className="block text-xs font-medium text-[var(--text-primary)]">
        {labelText}
        {required && <span className="ml-0.5 text-[var(--status-danger)]">*</span>}
      </label>
      {schema.description && (
        <p id={hintId} className="text-[11px] text-[var(--text-secondary)]">
          {schema.description}
        </p>
      )}
      <input
        id={controlId}
        type="text"
        value={text}
        placeholder={typeHint}
        autoCorrect="off"
        autoCapitalize="none"
        spellCheck={false}
        aria-invalid={error ? 'true' : 'false'}
        aria-describedby={describedBy || undefined}
        onChange={(e) => {
          const nextRaw = e.target.value;
          setText(nextRaw);
          const parsed = parseAnyInputValue(nextRaw, schema);
          lastEmittedRef.current = parsed;
          onChange(parsed);
        }}
        className={cn(INPUT_CLASS, 'font-mono-tabular')}
      />
      {error && (
        <p id={errorId} role="alert" className="text-xs text-[var(--status-danger)]">
          {error}
        </p>
      )}
    </div>
  );
}
