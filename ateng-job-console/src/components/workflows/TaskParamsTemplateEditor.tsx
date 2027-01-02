/**
 * TASK 节点入参模板编辑器：按绑定 JobDefinition 拉取 Draft 2020-12 Schema 渲染 DTO 字段表单，
 * 支持与原始 JSON 模板双向同步，并内置 ${workflow.input.*} / ${nodes.<id>.output.*} 变量快捷提示。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Check, Code2, FormInput, Sparkles } from 'lucide-react';
import { adminApi } from '../../api/client';
import { buildInitialValue, parseSchemaDocument } from '../schema-form/schemaEngine';
import { cn } from '../ui/cn';

export interface TaskParamsTemplateEditorProps {
  definitionKey?: string;
  value: string;
  onChange: (nextJson: string) => void;
  upstreamNodeIds?: string[];
  disabled?: boolean;
}

const INPUT_CLASS =
  'console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-panel)] px-2.5 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';

// ===== JSON 对象解析与模式管理 =====

function parseObjectOrEmpty(raw: string): { ok: true; obj: Record<string, unknown> } | { ok: false; error: string } {
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: true, obj: {} };
  }
  try {
    const parsed = JSON.parse(trimmed) as unknown;
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return { ok: true, obj: parsed as Record<string, unknown> };
    }
    return { ok: false, error: '入参模板根节点必须为 JSON 对象' };
  } catch (err) {
    return { ok: false, error: `JSON 语法错误：${err instanceof Error ? err.message : String(err)}` };
  }
}

// ===== 模板编辑器主组件 =====

export function TaskParamsTemplateEditor({
  definitionKey,
  value,
  onChange,
  upstreamNodeIds = [],
  disabled = false,
}: TaskParamsTemplateEditorProps) {
  const fieldIdPrefix = useId();
  const schemaQuery = useQuery({
    queryKey: ['definition-schema', definitionKey],
    queryFn: () => adminApi.getDefinitionSchema(definitionKey!),
    enabled: Boolean(definitionKey),
  });

  const parsedSchema = useMemo(
    () => parseSchemaDocument(schemaQuery.data?.paramsSchema),
    [schemaQuery.data?.paramsSchema],
  );
  const schemaProperties = useMemo(
    () => (parsedSchema.supported ? Object.entries(parsedSchema.root.properties) : []),
    [parsedSchema],
  );
  const canUseForm = parsedSchema.supported && schemaProperties.length > 0;

  const [mode, setMode] = useState<'form' | 'json'>('json');
  const [jsonError, setJsonError] = useState<string | null>(null);
  const [fieldDrafts, setFieldDrafts] = useState<Record<string, string>>({});
  const [copiedToken, setCopiedToken] = useState<string | null>(null);
  const manualModeForDefRef = useRef<string | undefined>(undefined);

  const handleUseHintToken = async (token: string) => {
    if (navigator.clipboard?.writeText) {
      try {
        await navigator.clipboard.writeText(token);
      } catch {
        // 忽略剪贴板受限环境
      }
    }
    setCopiedToken(token);
    window.setTimeout(() => setCopiedToken((prev) => (prev === token ? null : prev)), 1300);
  };

  useEffect(() => {
    const parsed = parseObjectOrEmpty(value);
    setJsonError(parsed.ok ? null : parsed.error);
  }, [value]);

  useEffect(() => {
    // 切换绑定定义或切回表单模式时清空临时字段草稿
    setFieldDrafts({});
  }, [definitionKey, mode]);

  // 首次检测到强类型 DTO Schema 且用户尚未手动切模式时自动切入表单视图
  useEffect(() => {
    if (manualModeForDefRef.current === definitionKey) {
      if (!canUseForm) {
        setMode('json');
      }
      return;
    }
    if (canUseForm && parseObjectOrEmpty(value).ok) {
      setMode('form');
    } else if (!canUseForm) {
      setMode('json');
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [definitionKey, canUseForm]);

  const currentObj = useMemo(() => {
    const parsed = parseObjectOrEmpty(value);
    if (!parsed.ok) return {};
    if (parsedSchema.supported) {
      return buildInitialValue(parsedSchema.root, parsed.obj);
    }
    return parsed.obj;
  }, [value, parsedSchema]);

  const updateField = (key: string, nextVal: unknown) => {
    const parsed = parseObjectOrEmpty(value);
    const base = parsed.ok ? { ...parsed.obj } : {};
    if (nextVal === undefined || nextVal === '') {
      delete base[key];
    } else {
      base[key] = nextVal;
    }
    const serialized = Object.keys(base).length > 0 ? JSON.stringify(base, null, 2) : '';
    setJsonError(null);
    onChange(serialized);
  };

  const templateHints = useMemo(() => {
    const hints = ['${workflow.input.orderNo}', '${workflow.runId}'];
    for (const upId of upstreamNodeIds.slice(0, 3)) {
      hints.push(`\${nodes.${upId}.output.value}`);
      hints.push(`\${nodes.${upId}.status}`);
    }
    return hints;
  }, [upstreamNodeIds]);

  return (
    <div className="space-y-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-2.5">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="text-xs font-semibold text-[var(--text-primary)]">
          入参模板 (paramsTemplate)
        </span>
        <div role="tablist" aria-label="入参模板编辑模式" className="inline-flex items-center gap-1 rounded-md bg-[var(--surface-elevated)] p-0.5">
          <button
            type="button"
            role="tab"
            aria-selected={mode === 'form'}
            disabled={!canUseForm || disabled}
            onClick={() => {
              if (parseObjectOrEmpty(value).ok) {
                manualModeForDefRef.current = definitionKey;
                setMode('form');
              }
            }}
            className={cn(
              'inline-flex h-6 items-center gap-1 rounded px-2 text-[11px] font-medium cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed',
              mode === 'form'
                ? 'bg-[var(--surface-panel)] text-[var(--brand)] shadow-xs'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            )}
          >
            <FormInput className="size-3" aria-hidden="true" />
            DTO 表单
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={mode === 'json'}
            disabled={disabled}
            onClick={() => {
              manualModeForDefRef.current = definitionKey;
              setMode('json');
            }}
            className={cn(
              'inline-flex h-6 items-center gap-1 rounded px-2 text-[11px] font-medium cursor-pointer',
              mode === 'json'
                ? 'bg-[var(--surface-panel)] text-[var(--brand)] shadow-xs'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            )}
          >
            <Code2 className="size-3" aria-hidden="true" />
            JSON 模板
          </button>
        </div>
      </div>

      {/* ${...} 上下文传参提示胶囊 */}
      <div className="space-y-1 rounded-md border border-sky-500/25 bg-sky-500/[0.05] px-2.5 py-2 text-[11px]">
        <p className="flex items-start gap-1.5 font-medium text-sky-700 dark:text-sky-300">
          <Sparkles className="mt-0.5 size-3 shrink-0" aria-hidden="true" />
          <span>
            支持 <code className="font-mono-tabular">${'{...}'}</code> 声明式上下文传参（单值占位符保留原始 JSON 类型）
          </span>
        </p>
        <div className="flex flex-wrap gap-1">
          {templateHints.map((token) => (
            <button
              key={token}
              type="button"
              disabled={disabled}
              onClick={() => void handleUseHintToken(token)}
              title="点击复制变量占位符"
              className="inline-flex items-center gap-1 rounded border border-transparent bg-[var(--surface-panel)] px-1.5 py-0.5 font-mono-tabular text-[10px] text-[var(--text-secondary)] transition-colors hover:border-sky-500/40 hover:text-[var(--brand)] cursor-pointer disabled:cursor-default"
            >
              {copiedToken === token && <Check className="size-2.5 text-emerald-500" aria-hidden="true" />}
              <span>{token}</span>
            </button>
          ))}
        </div>
      </div>

      {mode === 'form' && canUseForm ? (
        <div className="space-y-2">
          {schemaProperties.map(([fieldKey, prop]) => {
            const inputId = `${fieldIdPrefix}-field-${fieldKey}`;
            const rawVal = currentObj[fieldKey];
            const derivedVal =
              rawVal === undefined || rawVal === null
                ? ''
                : typeof rawVal === 'string'
                  ? rawVal
                  : JSON.stringify(rawVal);
            const displayVal = fieldKey in fieldDrafts ? fieldDrafts[fieldKey] : derivedVal;
            const trimmedTitle = prop.title?.trim();
            const hasDistinctTitle = Boolean(trimmedTitle && trimmedTitle !== fieldKey);
            return (
              <div key={fieldKey} className="space-y-0.5">
                <label
                  htmlFor={inputId}
                  className="block text-[11px] font-medium text-[var(--text-secondary)]"
                >
                  {hasDistinctTitle ? trimmedTitle : fieldKey}
                  <span className="ml-1 font-mono-tabular text-[10px] text-[var(--text-muted)]">
                    ({hasDistinctTitle ? `${fieldKey}: ${prop.kind}` : prop.kind})
                  </span>
                </label>
                <input
                  id={inputId}
                  type="text"
                  disabled={disabled}
                  value={displayVal}
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  onChange={(e) => {
                    const txt = e.target.value;
                    setFieldDrafts((prev) => ({ ...prev, [fieldKey]: txt }));
                    if (txt.includes('${')) {
                      // 含 ${...} 模板占位符直接存字符串，交由后端保留类型求值
                      updateField(fieldKey, txt);
                      return;
                    }
                    if (prop.kind === 'integer' || prop.kind === 'number') {
                      const trimmed = txt.trim();
                      if (trimmed === '') {
                        updateField(fieldKey, undefined);
                        return;
                      }
                      // 输入小数点或负号中间态（如 "1." / "-"）暂留本地草稿，不吞字符
                      if (trimmed === '-' || trimmed.endsWith('.')) {
                        return;
                      }
                      const num = Number(trimmed);
                      updateField(fieldKey, Number.isFinite(num) ? num : txt);
                    } else if (prop.kind === 'boolean') {
                      updateField(fieldKey, txt === 'true' ? true : txt === 'false' ? false : txt);
                    } else if (prop.kind === 'object' || prop.kind === 'array') {
                      const trimmed = txt.trim();
                      if (trimmed === '') {
                        updateField(fieldKey, undefined);
                        return;
                      }
                      try {
                        updateField(fieldKey, JSON.parse(trimmed));
                      } catch {
                        // 复杂 JSON 中间态留在草稿，避免破坏已有合法结构
                      }
                    } else {
                      updateField(fieldKey, txt);
                    }
                  }}
                  onBlur={() => {
                    setFieldDrafts((prev) => {
                      if (!(fieldKey in prev)) return prev;
                      const next = { ...prev };
                      delete next[fieldKey];
                      return next;
                    });
                  }}
                  placeholder={
                    prop.description ??
                    (prop.kind === 'object' || prop.kind === 'array'
                      ? `填写 JSON 或 \${workflow.input.${fieldKey}}`
                      : `填写值或 \${workflow.input.${fieldKey}}`)
                  }
                  className={cn(INPUT_CLASS, 'font-mono-tabular')}
                />
              </div>
            );
          })}
        </div>
      ) : (
        <textarea
          rows={4}
          disabled={disabled}
          spellCheck={false}
          aria-label="TASK 节点 JSON 入参模板"
          value={value}
          onChange={(e) => onChange(e.target.value)}
          placeholder='{"orderNo": "${workflow.input.orderNo}", "prev": "${nodes.step1.output.result}"}'
          className="console-field-input w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-panel)] p-2 font-mono-tabular text-[11px] leading-5 text-[var(--text-primary)]"
        />
      )}

      {jsonError && (
        <p role="alert" className="text-[11px] text-[var(--status-danger)]">
          {jsonError}
        </p>
      )}
    </div>
  );
}
