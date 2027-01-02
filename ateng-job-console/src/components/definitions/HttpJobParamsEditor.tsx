/**
 * 内置 HttpJob (`ateng.http`) 专属结构化参数编辑器：支持 HTTP 请求配置、确定性 JSONPath 断言可视化编排、
 * `${ENV_VAR}` 占位符安全提示以及与原始 JSON 模式的一键无损双向切换。
 *
 * 主流程：
 * 1. 通过 `lastEmittedJsonRef` 隔离内部输入写回与外部 `value` 重置，彻底避免中间态输入回弹或空行丢失；
 * 2. 合法时通过 `serializeHttpJobDraft` 产出标准 JSON，中间未填完态通过 `serializeHttpJobBestEffort` 保底保留全部字段；
 * 3. 原始 JSON 模式遵循交互后校验原则，仅在失焦或切回可视化表单时提示 JSON 语法错误。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import {
  AlertCircle,
  AlertTriangle,
  Code2,
  FormInput,
  Plus,
  ShieldAlert,
  Trash2,
} from 'lucide-react';
import {
  HTTP_METHODS,
  JSON_PATH_OPERATORS,
  createDefaultHttpJobDraft,
  detectPlaintextSecretWarnings,
  parseHttpJobParamsJson,
  serializeHttpJobBestEffort,
  serializeHttpJobDraft,
  type HttpJobFormDraft,
  type HttpMethod,
} from '../../utils/httpJobParams';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';

export interface HttpJobParamsEditorProps {
  value: string;
  onChange: (nextJson: string) => void;
  externalError?: string;
  /** 可选覆盖模式切换 tablist 的无障碍名称（默认 "HttpJob 参数编辑模式"）。 */
  tabListAriaLabel?: string;
}

const BASE_FIELD_CLASS =
  'console-field-input rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 py-1.5 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';
const FIELD_CLASS = `w-full ${BASE_FIELD_CLASS}`;

export function HttpJobParamsEditor({
  value,
  onChange,
  externalError,
  tabListAriaLabel = 'HttpJob 参数编辑模式',
}: HttpJobParamsEditorProps) {
  const idPrefix = useId();
  const rowSeqRef = useRef(0);
  const lastEmittedJsonRef = useRef<string | null>(null);

  const [mode, setMode] = useState<'form' | 'json'>('form');
  const [draft, setDraft] = useState<HttpJobFormDraft>(() => {
    const parsed = parseHttpJobParamsJson(value);
    return parsed.ok ? parsed.draft : createDefaultHttpJobDraft();
  });
  const draftRef = useRef<HttpJobFormDraft>(draft);
  const [rawJson, setRawJson] = useState<string>(value);
  const [modeError, setModeError] = useState<string | null>(null);

  // 稳定行 ID 列表，防止删除/重排动态项时 React 复用错位 DOM 焦点
  const [headerRowIds, setHeaderRowIds] = useState<string[]>(() =>
    draft.headers.map(() => `hdr-${++rowSeqRef.current}`),
  );
  const [queryRowIds, setQueryRowIds] = useState<string[]>(() =>
    draft.queryParams.map(() => `qry-${++rowSeqRef.current}`),
  );
  const [assertionRowIds, setAssertionRowIds] = useState<string[]>(() =>
    draft.assertions.map(() => `asr-${++rowSeqRef.current}`),
  );

  // 仅当外部真正重置或切换编辑对象时同步，跳过本组件自身 onChange 引起的回灌
  useEffect(() => {
    if (lastEmittedJsonRef.current !== null && value === lastEmittedJsonRef.current) {
      return;
    }
    lastEmittedJsonRef.current = null;
    setRawJson(value);
    const parsed = parseHttpJobParamsJson(value);
    if (parsed.ok) {
      draftRef.current = parsed.draft;
      setDraft(parsed.draft);
      setHeaderRowIds(parsed.draft.headers.map(() => `hdr-${++rowSeqRef.current}`));
      setQueryRowIds(parsed.draft.queryParams.map(() => `qry-${++rowSeqRef.current}`));
      setAssertionRowIds(parsed.draft.assertions.map(() => `asr-${++rowSeqRef.current}`));
      setModeError(null);
    } else if (value.trim().length > 0) {
      setMode('json');
      setModeError(parsed.error);
    }
  }, [value]);

  const secretWarnings = useMemo(() => detectPlaintextSecretWarnings(draft), [draft]);

  const emitJson = (nextJson: string) => {
    lastEmittedJsonRef.current = nextJson;
    onChange(nextJson);
  };

  const commitDraft = (updater: (prev: HttpJobFormDraft) => HttpJobFormDraft) => {
    const next = updater(draftRef.current);
    draftRef.current = next;
    setDraft(next);
    const serialized = serializeHttpJobDraft(next);
    const nextJson = serialized.ok ? serialized.json : serializeHttpJobBestEffort(next);
    setRawJson(nextJson);
    if (serialized.ok) {
      setModeError(null);
    }
    emitJson(nextJson);
  };

  const switchToJson = () => {
    const current = draftRef.current;
    const serialized = serializeHttpJobDraft(current);
    const nextJson = serialized.ok ? serialized.json : serializeHttpJobBestEffort(current);
    setRawJson(nextJson);
    emitJson(nextJson);
    setModeError(null);
    setMode('json');
  };

  const switchToForm = () => {
    const parsed = parseHttpJobParamsJson(rawJson);
    if (!parsed.ok) {
      setModeError(parsed.error);
      return;
    }
    draftRef.current = parsed.draft;
    setDraft(parsed.draft);
    setHeaderRowIds(parsed.draft.headers.map(() => `hdr-${++rowSeqRef.current}`));
    setQueryRowIds(parsed.draft.queryParams.map(() => `qry-${++rowSeqRef.current}`));
    setAssertionRowIds(parsed.draft.assertions.map(() => `asr-${++rowSeqRef.current}`));
    setModeError(null);
    setMode('form');
  };

  const hasBodyMethod = draft.method !== 'GET' && draft.method !== 'HEAD';
  const activeError = modeError ?? externalError ?? null;
  const errorId = `${idPrefix}-error`;

  return (
    <fieldset
      data-testid="http-job-editor"
      className="space-y-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3.5"
    >
      <legend className="px-1 text-xs font-semibold text-[var(--text-primary)]">
        HttpJob (ateng.http) 请求与断言配置
      </legend>

      {/* 安全边界常驻提示：强制引导使用 ${ENV_VAR} 占位符，杜绝明文凭据落库 */}
      <div
        role="note"
        className="flex items-start gap-2 rounded-lg border border-sky-500/30 bg-sky-500/8 px-3 py-2 text-[11px] text-sky-800 dark:text-sky-200"
      >
        <ShieldAlert className="mt-0.5 size-4 shrink-0 text-sky-600 dark:text-sky-400" aria-hidden="true" />
        <span>
          安全规范：URL、Query 与 Header 均支持 <code className="font-mono-tabular font-semibold">{'${ENV_VAR}'}</code>{' '}
          环境变量占位符（默认白名单仅放行 <code className="font-mono-tabular font-semibold">ATENG_JOB_HTTP_SECRET_</code>{' '}
          前缀，仅在 Worker 执行期内存替换，入参快照与执行日志绝不泄露明文密钥，严禁直接填写生产 Token）。
        </span>
      </div>

      {secretWarnings.length > 0 && (
        <div
          role="alert"
          className="flex items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-[11px] text-amber-800 dark:text-amber-200"
        >
          <AlertTriangle className="mt-0.5 size-4 shrink-0 text-amber-600 dark:text-amber-400" aria-hidden="true" />
          <div className="space-y-0.5">
            {secretWarnings.map((warn) => (
              <p key={warn}>{warn}</p>
            ))}
          </div>
        </div>
      )}

      {/* 模式切换 WAI-ARIA Tablist：结构化表单 ↔ 原始 JSON */}
      <div className="flex items-center justify-between border-b border-[var(--border-subtle)] pb-2">
        <div
          role="tablist"
          aria-label={tabListAriaLabel}
          className="flex items-center gap-4"
          onKeyDown={(e) => {
            if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') {
              e.preventDefault();
              if (mode === 'form') {
                switchToJson();
                document.getElementById(`${idPrefix}-tab-json`)?.focus();
              } else {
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
            onClick={switchToForm}
            className={cn(
              'relative inline-flex items-center gap-1.5 pb-1.5 text-xs font-medium transition-colors cursor-pointer',
              mode === 'form'
                ? 'text-[var(--brand)] after:absolute after:inset-x-0 after:bottom-[-9px] after:border-b-2 after:border-[var(--brand)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            )}
          >
            <FormInput className="size-3.5" aria-hidden="true" />
            HTTP 结构化表单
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
              'relative inline-flex items-center gap-1.5 pb-1.5 text-xs font-medium transition-colors cursor-pointer',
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

      {activeError && (
        <div
          id={errorId}
          role="alert"
          className="flex items-start gap-1.5 text-xs text-[var(--status-danger)]"
        >
          <AlertCircle className="mt-0.5 size-3.5 shrink-0" aria-hidden="true" />
          <span>{activeError}</span>
        </div>
      )}

      {mode === 'json' ? (
        <div
          id={`${idPrefix}-panel-json`}
          role="tabpanel"
          aria-labelledby={`${idPrefix}-tab-json`}
          className="space-y-1"
        >
          <label htmlFor="http-raw-json" className="block text-xs font-medium text-[var(--text-secondary)]">
            HttpJob 原始 JSON 配置
          </label>
          <textarea
            id="http-raw-json"
            rows={10}
            spellCheck={false}
            value={rawJson}
            aria-invalid={activeError ? 'true' : 'false'}
            aria-describedby={activeError ? errorId : undefined}
            onChange={(e) => {
              const nextRaw = e.target.value;
              setRawJson(nextRaw);
              if (modeError) setModeError(null);
              emitJson(nextRaw);
            }}
            onBlur={() => {
              if (rawJson.trim().length === 0) {
                setModeError(null);
                return;
              }
              const parsed = parseHttpJobParamsJson(rawJson);
              if (!parsed.ok) {
                setModeError(parsed.error);
              }
            }}
            placeholder='{"url": "https://api.example.com/health", "method": "GET"}'
            className={cn(FIELD_CLASS, 'font-mono-tabular leading-5')}
          />
        </div>
      ) : (
        <div
          id={`${idPrefix}-panel-form`}
          role="tabpanel"
          aria-labelledby={`${idPrefix}-tab-form`}
          className="space-y-3.5"
        >
          {/* 方法与目标 URL */}
          <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-[7.5rem_1fr]">
            <div className="space-y-1">
              <label htmlFor="http-method" className="block text-xs font-medium text-[var(--text-secondary)]">
                HTTP 方法
              </label>
              <select
                id="http-method"
                value={draft.method}
                onChange={(e) =>
                  commitDraft((prev) => ({ ...prev, method: e.target.value as HttpMethod }))
                }
                className={cn(FIELD_CLASS, 'font-mono-tabular')}
              >
                {HTTP_METHODS.map((m) => (
                  <option key={m} value={m}>
                    {m}
                  </option>
                ))}
              </select>
            </div>
            <div className="space-y-1">
              <label htmlFor="http-url" className="block text-xs font-medium text-[var(--text-secondary)]">
                目标 URL <span className="text-[var(--status-danger)]">*</span>
              </label>
              <input
                id="http-url"
                type="text"
                value={draft.url}
                aria-invalid={activeError && draft.url.trim().length === 0 ? 'true' : 'false'}
                aria-describedby={activeError ? errorId : undefined}
                onChange={(e) => commitDraft((prev) => ({ ...prev, url: e.target.value }))}
                autoCorrect="off"
                autoCapitalize="none"
                spellCheck={false}
                placeholder="https://api.example.com/v1/sync?sig=${ATENG_JOB_HTTP_SECRET_SIG}"
                className={cn(FIELD_CLASS, 'font-mono-tabular')}
              />
            </div>
          </div>

          {/* 请求头 */}
          <div className="space-y-2">
            <div className="flex items-center justify-between">
              <span className="text-xs font-medium text-[var(--text-secondary)]">
                自定义请求头 (headers)
              </span>
              <Button
                type="button"
                size="sm"
                variant="secondary"
                onClick={() => {
                  setHeaderRowIds((prev) => [...prev, `hdr-${++rowSeqRef.current}`]);
                  commitDraft((prev) => ({
                    ...prev,
                    headers: [...prev.headers, { key: '', value: '' }],
                  }));
                }}
              >
                <Plus className="size-3.5" aria-hidden="true" />
                添加 Header
              </Button>
            </div>
            {draft.headers.map((entry, idx) => (
              <div
                key={headerRowIds[idx] ?? `hdr-fallback-${idx}`}
                className="grid grid-cols-[10rem_minmax(0,1fr)_auto] items-center gap-2"
              >
                <input
                  type="text"
                  aria-label={`请求头名称 ${idx + 1}`}
                  value={entry.key}
                  onChange={(e) =>
                    commitDraft((prev) => {
                      const headers = [...prev.headers];
                      headers[idx] = { ...headers[idx], key: e.target.value };
                      return { ...prev, headers };
                    })
                  }
                  placeholder="Authorization"
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  className={cn(FIELD_CLASS, 'font-mono-tabular')}
                />
                <input
                  type="text"
                  aria-label={`请求头值 ${idx + 1}`}
                  value={entry.value}
                  onChange={(e) =>
                    commitDraft((prev) => {
                      const headers = [...prev.headers];
                      headers[idx] = { ...headers[idx], value: e.target.value };
                      return { ...prev, headers };
                    })
                  }
                  placeholder="Bearer ${ATENG_JOB_HTTP_SECRET_API_TOKEN}"
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  className={cn(FIELD_CLASS, 'font-mono-tabular')}
                />
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  aria-label={`删除请求头 ${idx + 1}`}
                  onClick={() => {
                    setHeaderRowIds((prev) => prev.filter((_, i) => i !== idx));
                    commitDraft((prev) => ({
                      ...prev,
                      headers: prev.headers.filter((_, i) => i !== idx),
                    }));
                  }}
                >
                  <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                </Button>
              </div>
            ))}
          </div>

          {/* Query 参数 */}
          <div className="space-y-2">
            <div className="flex items-center justify-between">
              <span className="text-xs font-medium text-[var(--text-secondary)]">
                查询参数 (queryParams)
              </span>
              <Button
                type="button"
                size="sm"
                variant="secondary"
                onClick={() => {
                  setQueryRowIds((prev) => [...prev, `qry-${++rowSeqRef.current}`]);
                  commitDraft((prev) => ({
                    ...prev,
                    queryParams: [...prev.queryParams, { key: '', value: '' }],
                  }));
                }}
              >
                <Plus className="size-3.5" aria-hidden="true" />
                添加 Query
              </Button>
            </div>
            {draft.queryParams.map((entry, idx) => (
              <div
                key={queryRowIds[idx] ?? `qry-fallback-${idx}`}
                className="grid grid-cols-[10rem_minmax(0,1fr)_auto] items-center gap-2"
              >
                <input
                  type="text"
                  aria-label={`查询参数键 ${idx + 1}`}
                  value={entry.key}
                  onChange={(e) =>
                    commitDraft((prev) => {
                      const queryParams = [...prev.queryParams];
                      queryParams[idx] = { ...queryParams[idx], key: e.target.value };
                      return { ...prev, queryParams };
                    })
                  }
                  placeholder="batchId"
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  className={cn(FIELD_CLASS, 'font-mono-tabular')}
                />
                <input
                  type="text"
                  aria-label={`查询参数值 ${idx + 1}`}
                  value={entry.value}
                  onChange={(e) =>
                    commitDraft((prev) => {
                      const queryParams = [...prev.queryParams];
                      queryParams[idx] = { ...queryParams[idx], value: e.target.value };
                      return { ...prev, queryParams };
                    })
                  }
                  placeholder="daily"
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  className={cn(FIELD_CLASS, 'font-mono-tabular')}
                />
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  aria-label={`删除查询参数 ${idx + 1}`}
                  onClick={() => {
                    setQueryRowIds((prev) => prev.filter((_, i) => i !== idx));
                    commitDraft((prev) => ({
                      ...prev,
                      queryParams: prev.queryParams.filter((_, i) => i !== idx),
                    }));
                  }}
                >
                  <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                </Button>
              </div>
            ))}
          </div>

          {/* 请求体（非 GET/HEAD 显示） */}
          {hasBodyMethod && (
            <div className="space-y-2">
              <div className="space-y-1">
                <label htmlFor="http-content-type" className="block text-xs font-medium text-[var(--text-secondary)]">
                  Content-Type（可选，默认 application/json; charset=UTF-8）
                </label>
                <input
                  id="http-content-type"
                  type="text"
                  value={draft.contentType}
                  onChange={(e) =>
                    commitDraft((prev) => ({ ...prev, contentType: e.target.value }))
                  }
                  placeholder="application/json; charset=UTF-8"
                  className={cn(FIELD_CLASS, 'font-mono-tabular')}
                />
              </div>
              <div className="space-y-1">
                <label htmlFor="http-body" className="block text-xs font-medium text-[var(--text-secondary)]">
                  请求体 (body)
                </label>
                <textarea
                  id="http-body"
                  rows={3}
                  spellCheck={false}
                  value={draft.body}
                  onChange={(e) => commitDraft((prev) => ({ ...prev, body: e.target.value }))}
                  placeholder='{"action": "sync"}'
                  className={cn(FIELD_CLASS, 'font-mono-tabular')}
                />
              </div>
            </div>
          )}

          {/* 状态码范围与超时设置 */}
          <div className="grid grid-cols-2 gap-2.5 sm:grid-cols-4">
            <div className="space-y-1">
              <label htmlFor="http-status-min" className="block text-[11px] font-medium text-[var(--text-secondary)]">
                期望状态码下限
              </label>
              <input
                id="http-status-min"
                type="number"
                min={100}
                max={599}
                value={draft.expectedStatusMin}
                onChange={(e) =>
                  commitDraft((prev) => ({ ...prev, expectedStatusMin: e.target.value }))
                }
                className={cn(FIELD_CLASS, 'font-mono-tabular')}
              />
            </div>
            <div className="space-y-1">
              <label htmlFor="http-status-max" className="block text-[11px] font-medium text-[var(--text-secondary)]">
                期望状态码上限
              </label>
              <input
                id="http-status-max"
                type="number"
                min={100}
                max={599}
                value={draft.expectedStatusMax}
                onChange={(e) =>
                  commitDraft((prev) => ({ ...prev, expectedStatusMax: e.target.value }))
                }
                className={cn(FIELD_CLASS, 'font-mono-tabular')}
              />
            </div>
            <div className="space-y-1">
              <label htmlFor="http-connect-timeout" className="block text-[11px] font-medium text-[var(--text-secondary)]">
                建连超时 (ms)
              </label>
              <input
                id="http-connect-timeout"
                type="number"
                min={1}
                placeholder="默认"
                value={draft.connectTimeoutMs}
                onChange={(e) =>
                  commitDraft((prev) => ({ ...prev, connectTimeoutMs: e.target.value }))
                }
                className={cn(FIELD_CLASS, 'font-mono-tabular')}
              />
            </div>
            <div className="space-y-1">
              <label htmlFor="http-read-timeout" className="block text-[11px] font-medium text-[var(--text-secondary)]">
                读超时 (ms)
              </label>
              <input
                id="http-read-timeout"
                type="number"
                min={1}
                placeholder="默认"
                value={draft.readTimeoutMs}
                onChange={(e) =>
                  commitDraft((prev) => ({ ...prev, readTimeoutMs: e.target.value }))
                }
                className={cn(FIELD_CLASS, 'font-mono-tabular')}
              />
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-4 text-xs text-[var(--text-secondary)]">
            <label htmlFor="http-follow-redirects" className="inline-flex items-center gap-1.5 cursor-pointer">
              <input
                id="http-follow-redirects"
                type="checkbox"
                checked={draft.followRedirects}
                onChange={(e) =>
                  commitDraft((prev) => ({ ...prev, followRedirects: e.target.checked }))
                }
                className="size-3.5 accent-[var(--brand)]"
              />
              <span>跟随重定向（逐跳 SSRF 校验）</span>
            </label>
            {draft.followRedirects && (
              <div className="inline-flex items-center gap-1.5">
                <label htmlFor="http-max-redirects" className="whitespace-nowrap text-[11px] text-[var(--text-secondary)]">
                  最大跳数
                </label>
                <input
                  id="http-max-redirects"
                  type="number"
                  min={0}
                  max={10}
                  placeholder="默认"
                  value={draft.maxRedirects}
                  onChange={(e) =>
                    commitDraft((prev) => ({ ...prev, maxRedirects: e.target.value }))
                  }
                  className={cn(BASE_FIELD_CLASS, 'h-7 w-20 font-mono-tabular')}
                />
              </div>
            )}
            <label htmlFor="http-log-body" className="inline-flex items-center gap-1.5 cursor-pointer">
              <input
                id="http-log-body"
                type="checkbox"
                checked={draft.logResponseBody}
                onChange={(e) =>
                  commitDraft((prev) => ({ ...prev, logResponseBody: e.target.checked }))
                }
                className="size-3.5 accent-[var(--brand)]"
              />
              <span>日志输出截断响应体预览</span>
            </label>
          </div>

          {/* 确定性 JSONPath 断言列表 */}
          <div className="space-y-2 border-t border-[var(--border-subtle)] pt-3">
            <div className="flex items-center justify-between gap-2">
              <div>
                <span className="block text-xs font-medium text-[var(--text-primary)]">
                  确定性 JSONPath 响应断言 (assertions)
                </span>
                <span className="text-[11px] text-[var(--text-muted)]">
                  支持 $.a.b、[0]、[*]、.length()；全部通过任务才判定 SUCCEEDED。
                </span>
              </div>
              <Button
                type="button"
                size="sm"
                variant="secondary"
                onClick={() => {
                  setAssertionRowIds((prev) => [...prev, `asr-${++rowSeqRef.current}`]);
                  commitDraft((prev) => ({
                    ...prev,
                    assertions: [...prev.assertions, { path: '$.code', operator: '==', expectedText: '0' }],
                  }));
                }}
              >
                <Plus className="size-3.5" aria-hidden="true" />
                添加断言
              </Button>
            </div>
            {draft.assertions.length === 0 ? (
              <p className="text-xs text-[var(--text-muted)]">暂未配置响应体断言（仅校验期望 HTTP 状态码范围）</p>
            ) : (
              <div className="space-y-2">
                {draft.assertions.map((item, idx) => {
                  const opMeta = JSON_PATH_OPERATORS.find((o) => o.symbol === item.operator);
                  const needsExpected = opMeta ? opMeta.requiresExpected : true;
                  return (
                    <div
                      key={assertionRowIds[idx] ?? `asr-fallback-${idx}`}
                      className="grid grid-cols-1 items-center gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-2 sm:grid-cols-[minmax(0,1fr)_10.5rem_minmax(0,1fr)_auto]"
                    >
                      <input
                        type="text"
                        aria-label={`断言路径 ${idx + 1}`}
                        value={item.path}
                        onChange={(e) =>
                          commitDraft((prev) => {
                            const assertions = [...prev.assertions];
                            assertions[idx] = { ...assertions[idx], path: e.target.value };
                            return { ...prev, assertions };
                          })
                        }
                        placeholder="$.code"
                        autoCorrect="off"
                        autoCapitalize="none"
                        spellCheck={false}
                        className={cn(FIELD_CLASS, 'font-mono-tabular')}
                      />
                      <select
                        aria-label={`断言操作符 ${idx + 1}`}
                        value={item.operator}
                        onChange={(e) =>
                          commitDraft((prev) => {
                            const assertions = [...prev.assertions];
                            assertions[idx] = { ...assertions[idx], operator: e.target.value };
                            return { ...prev, assertions };
                          })
                        }
                        className={cn(FIELD_CLASS, 'font-mono-tabular')}
                      >
                        {JSON_PATH_OPERATORS.map((op) => (
                          <option key={op.symbol} value={op.symbol}>
                            {op.label}
                          </option>
                        ))}
                      </select>
                      <input
                        type="text"
                        aria-label={`断言期望值 ${idx + 1}`}
                        value={needsExpected ? item.expectedText : ''}
                        disabled={!needsExpected}
                        onChange={(e) =>
                          commitDraft((prev) => {
                            const assertions = [...prev.assertions];
                            assertions[idx] = { ...assertions[idx], expectedText: e.target.value };
                            return { ...prev, assertions };
                          })
                        }
                        placeholder={needsExpected ? '期望值（如 0 / ok / true）' : '无需填写期望值'}
                        autoCorrect="off"
                        autoCapitalize="none"
                        spellCheck={false}
                        className={cn(FIELD_CLASS, 'font-mono-tabular disabled:opacity-50')}
                      />
                      <Button
                        type="button"
                        size="sm"
                        variant="ghost"
                        aria-label={`删除断言 ${idx + 1}`}
                        onClick={() => {
                          setAssertionRowIds((prev) => prev.filter((_, i) => i !== idx));
                          commitDraft((prev) => ({
                            ...prev,
                            assertions: prev.assertions.filter((_, i) => i !== idx),
                          }));
                        }}
                      >
                        <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                      </Button>
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        </div>
      )}
    </fieldset>
  );
}
