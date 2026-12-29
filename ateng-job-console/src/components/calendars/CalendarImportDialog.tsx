/**
 * ExclusionCalendar 年度节假日批量 JSON 导入弹窗（支持本地文件上传、JSON 粘贴预览与覆盖策略选择）。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { useEffect, useMemo, useRef, useState } from 'react';
import { AlertCircle, CheckCircle2, FileUp } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type { ImportCalendarsResponse } from '../../api/types';
import { parseCalendarImportBundle, summarizeCalendarRules } from '../../utils/calendarRules';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';
import { Badge } from '../ui/Badge';

export interface CalendarImportDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  canTenantAdmin: boolean;
  onImported: (result: ImportCalendarsResponse) => void;
}

const SAMPLE_IMPORT_JSON = JSON.stringify(
  {
    formatVersion: '1.0',
    calendars: [
      {
        calendarKey: 'cn-holidays-2027',
        displayName: '中国法定节假日 2027',
        description: '年度节假日批量导入示例',
        zoneId: 'Asia/Shanghai',
        rules: {
          excludedDates: ['2027-01-01', '2027-05-01', '2027-10-01'],
          excludedDaysOfWeek: ['SATURDAY', 'SUNDAY'],
          excludedDailyWindows: [],
          excludedRanges: [],
        },
      },
    ],
  },
  null,
  2,
);

export function CalendarImportDialog({
  open,
  onOpenChange,
  canTenantAdmin,
  onImported,
}: CalendarImportDialogProps) {
  const fileInputRef = useRef<HTMLInputElement>(null);
  const sessionSeqRef = useRef(0);
  const [rawJson, setRawJson] = useState('');
  const [jsonTouched, setJsonTouched] = useState(false);
  const [overwrite, setOverwrite] = useState(true);
  const [importGlobal, setImportGlobal] = useState(false);
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    ++sessionSeqRef.current;
    if (open) {
      setRawJson('');
      setJsonTouched(false);
      setOverwrite(true);
      setImportGlobal(false);
      setSubmitError(null);
      setSubmitting(false);
    }
  }, [open]);

  const parsedPreview = useMemo(() => {
    if (rawJson.trim().length === 0) {
      return null;
    }
    return parseCalendarImportBundle(rawJson);
  }, [rawJson]);

  const showPreviewError = Boolean(jsonTouched && parsedPreview && !parsedPreview.ok);

  const handleFileChange = async (event: React.ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    if (!file) {
      return;
    }
    const activeSession = sessionSeqRef.current;
    try {
      const text = await file.text();
      if (sessionSeqRef.current !== activeSession) return;
      setRawJson(text);
      setJsonTouched(true);
      setSubmitError(null);
    } catch {
      if (sessionSeqRef.current !== activeSession) return;
      setSubmitError('读取所选 JSON 文件失败，请检查文件编码后重试');
    } finally {
      event.target.value = '';
    }
  };

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    setJsonTouched(true);
    setSubmitError(null);
    const parsed = parseCalendarImportBundle(rawJson);
    if (!parsed.ok) {
      setSubmitError(parsed.error);
      return;
    }

    const activeSession = sessionSeqRef.current;
    setSubmitting(true);
    try {
      const result = await adminApi.importCalendars({
        calendars: parsed.calendars,
        overwrite,
        global: canTenantAdmin && importGlobal ? true : undefined,
      });
      onImported(result);
      if (sessionSeqRef.current === activeSession) {
        onOpenChange(false);
      }
    } catch (err) {
      if (sessionSeqRef.current !== activeSession) return;
      setSubmitError(err instanceof AdminApiError ? err.message : '批量导入排除日历失败');
    } finally {
      if (sessionSeqRef.current === activeSession) {
        setSubmitting(false);
      }
    }
  };

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title="批量导入排除日历（JSON）"
      description="支持标准导出封套 { calendars: [...] }、日历数组或单个日历对象，全量预校验后落库"
      maxWidthClass="max-w-2xl"
    >
      <form onSubmit={handleSubmit} noValidate className="space-y-4">
        {submitError && (
          <div
            role="alert"
            className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
          >
            <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>{submitError}</span>
          </div>
        )}

        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <input
              ref={fileInputRef}
              type="file"
              accept=".json,application/json"
              onChange={(e) => void handleFileChange(e)}
              className="visually-hidden"
              id="cal-import-file"
            />
            <Button
              type="button"
              size="sm"
              variant="secondary"
              onClick={() => fileInputRef.current?.click()}
            >
              <FileUp className="size-3.5" aria-hidden="true" />
              选择 JSON 文件
            </Button>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={() => {
                setRawJson(SAMPLE_IMPORT_JSON);
                setJsonTouched(true);
                setSubmitError(null);
              }}
            >
              填充年度示例
            </Button>
          </div>
        </div>

        <div className="space-y-1.5">
          <label htmlFor="cal-import-json" className="block text-xs font-medium text-[var(--text-primary)]">
            导入 JSON 内容
          </label>
          <textarea
            id="cal-import-json"
            rows={10}
            spellCheck={false}
            value={rawJson}
            aria-invalid={showPreviewError ? 'true' : 'false'}
            aria-describedby={showPreviewError ? 'cal-import-json-error' : undefined}
            onChange={(e) => {
              setRawJson(e.target.value);
              if (submitError) setSubmitError(null);
            }}
            onBlur={() => {
              if (rawJson.trim().length > 0) setJsonTouched(true);
            }}
            placeholder='{"formatVersion": "1.0", "calendars": [...]}'
            className="console-field-input w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] p-3 font-mono-tabular text-xs text-[var(--text-primary)]"
          />
        </div>

        {parsedPreview && parsedPreview.ok && (
          <div
            role="status"
            className="space-y-2 rounded-xl border border-emerald-500/35 bg-emerald-500/10 p-3 text-xs text-emerald-800 dark:text-emerald-200"
          >
            <p className="flex items-center gap-1.5 font-semibold">
              <CheckCircle2 className="size-4 shrink-0 text-emerald-500" aria-hidden="true" />
              预校验通过，待导入 {parsedPreview.calendars.length} 条日历：
            </p>
            <ul className="space-y-1">
              {parsedPreview.calendars.map((item) => (
                <li key={item.calendarKey} className="flex flex-wrap items-center justify-between gap-2">
                  <span className="font-mono-tabular font-medium">
                    {item.calendarKey}（{item.zoneId}）
                  </span>
                  <Badge tone="neutral">{summarizeCalendarRules(item.rules)}</Badge>
                </li>
              ))}
            </ul>
          </div>
        )}

        {showPreviewError && parsedPreview && !parsedPreview.ok && (
          <p id="cal-import-json-error" role="alert" className="text-xs text-[var(--status-danger)]">
            {parsedPreview.error}
          </p>
        )}

        <div className="flex flex-wrap items-center gap-4 text-xs text-[var(--text-secondary)]">
          <label htmlFor="cal-import-overwrite" className="inline-flex items-center gap-2 cursor-pointer">
            <input
              id="cal-import-overwrite"
              type="checkbox"
              checked={overwrite}
              onChange={(e) => setOverwrite(e.target.checked)}
              className="size-4 accent-[var(--brand)]"
            />
            <span>覆盖同名已存在日历</span>
          </label>
          {canTenantAdmin && (
            <label htmlFor="cal-import-global" className="inline-flex items-center gap-2 cursor-pointer">
              <input
                id="cal-import-global"
                type="checkbox"
                checked={importGlobal}
                onChange={(e) => setImportGlobal(e.target.checked)}
                className="size-4 accent-[var(--brand)]"
              />
              <span>导入至平台公共域 (global)</span>
            </label>
          )}
        </div>

        <div className="flex items-center justify-end gap-2 border-t border-[var(--border-subtle)] pt-3">
          <Button type="button" variant="secondary" onClick={() => onOpenChange(false)} disabled={submitting}>
            取消
          </Button>
          <Button type="submit" variant="primary" disabled={submitting}>
            {submitting ? '导入中...' : '确认导入'}
          </Button>
        </div>
      </form>
    </Dialog>
  );
}
