/**
 * 独立态访问令牌解锁页：当非嵌入控制台连接开启鉴权（如 STATIC_TOKEN）的服务端收到 401 时展示。
 *
 * <p>遵循内存优先安全模型：默认仅将 Bearer Token 驻留在内存闭包，绝不写入 localStorage 或 Cookie；
 * 仅当运维人员主动勾选“仅在当前标签页记住”时才写入 sessionStorage。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useId, useRef, useState } from 'react';
import { AlertCircle, Eye, EyeOff, KeyRound, ShieldCheck } from 'lucide-react';
import { useConsole } from '../../context/ConsoleContext';
import { BrandMark } from '../ui/BrandMark';
import { Button } from '../ui/Button';

export function StandaloneTokenUnlockPage() {
  const { unlockStandaloneToken, standaloneAuthNotice } = useConsole();
  const headingId = useId();
  const inputRef = useRef<HTMLInputElement>(null);

  const [tokenInput, setTokenInput] = useState('');
  const [showToken, setShowToken] = useState(false);
  const [rememberInTab, setRememberInTab] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(standaloneAuthNotice);

  useEffect(() => {
    if (standaloneAuthNotice) {
      setErrorMessage(standaloneAuthNotice);
    }
  }, [standaloneAuthNotice]);

  useEffect(() => {
    inputRef.current?.focus();
  }, []);

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    const trimmed = tokenInput.trim();
    if (trimmed.length === 0) {
      setErrorMessage('请输入访问令牌后再解锁控制台');
      inputRef.current?.focus();
      return;
    }

    setSubmitting(true);
    setErrorMessage(null);
    try {
      await unlockStandaloneToken(trimmed, rememberInTab);
    } catch (err) {
      const msg = err instanceof Error ? err.message : '访问令牌校验失败，请核对后重试';
      setErrorMessage(msg);
      inputRef.current?.focus();
    } finally {
      setSubmitting(false);
    }
  };

  const hasError = Boolean(errorMessage);

  return (
    <main className="flex min-h-dvh w-full items-center justify-center bg-[var(--surface-canvas)] px-4 py-10 text-[var(--text-primary)]">
      <section className="console-card w-full max-w-md rounded-2xl p-6 sm:p-7">
        <div className="flex items-center gap-3">
          <BrandMark className="size-10 shrink-0 drop-shadow-xs" />
          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <h1 id={headingId} className="text-lg font-bold tracking-tight text-[var(--text-primary)]">
                访问令牌解锁
              </h1>
              <span className="rounded bg-[var(--brand-soft)] px-1.5 py-0.5 text-[10px] font-semibold uppercase tracking-wider text-[var(--brand)]">
                AtengJob
              </span>
            </div>
            <p className="mt-0.5 text-xs text-[var(--text-secondary)]">
              当前控制面已启用 Bearer 令牌认证，请输入有效访问令牌继续管理任务。
            </p>
          </div>
        </div>

        <form
          method="post"
          noValidate
          aria-labelledby={headingId}
          onSubmit={handleSubmit}
          className="mt-6 space-y-4"
        >
          {errorMessage && (
            <div
              id="standalone-token-error"
              role="alert"
              className="flex items-start gap-2 rounded-xl border border-rose-500/40 bg-rose-500/10 px-3 py-2.5 text-xs text-rose-700 dark:text-rose-300"
            >
              <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <span>{errorMessage}</span>
            </div>
          )}

          <div className="space-y-1.5">
            <label
              htmlFor="standalone-token-input"
              className="block text-xs font-medium text-[var(--text-primary)]"
            >
              访问令牌（Bearer Token） <span aria-hidden="true" className="text-[var(--status-danger)]">*</span>
            </label>
            <p id="standalone-token-hint" className="text-[11px] leading-relaxed text-[var(--text-muted)]">
              支持直接粘贴纯令牌或带 <code>Bearer </code> 前缀的完整凭据，系统将通过 <code>/api/v1/bootstrap</code> 实时校验权限。
            </p>
            <div className="relative">
              <KeyRound
                className="pointer-events-none absolute left-3 top-1/2 size-4 -translate-y-1/2 text-[var(--text-muted)]"
                aria-hidden="true"
              />
              <input
                ref={inputRef}
                id="standalone-token-input"
                name="accessToken"
                type={showToken ? 'text' : 'password'}
                required
                value={tokenInput}
                onChange={(e) => {
                  setTokenInput(e.target.value);
                  if (errorMessage) {
                    setErrorMessage(null);
                  }
                }}
                autoComplete="current-password"
                autoCorrect="off"
                autoCapitalize="none"
                spellCheck={false}
                enterKeyHint="done"
                aria-invalid={hasError ? 'true' : 'false'}
                aria-describedby={
                  hasError ? 'standalone-token-hint standalone-token-error' : 'standalone-token-hint'
                }
                placeholder="输入控制面访问令牌"
                className="console-field-input h-10 w-full rounded-xl border border-[var(--border-strong)] bg-[var(--surface-panel)] pl-9 pr-10 font-mono-tabular text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
              />
              <button
                type="button"
                onClick={() => setShowToken((prev) => !prev)}
                aria-pressed={showToken}
                aria-label={showToken ? '隐藏访问令牌' : '显示访问令牌'}
                className="absolute right-2 top-1/2 inline-flex size-7 -translate-y-1/2 items-center justify-center rounded-md text-[var(--text-muted)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
              >
                {showToken ? (
                  <EyeOff className="size-4" aria-hidden="true" />
                ) : (
                  <Eye className="size-4" aria-hidden="true" />
                )}
              </button>
            </div>
          </div>

          <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)]/70 p-3 space-y-2">
            <div className="flex items-start gap-2.5">
              <input
                id="remember-in-tab"
                name="rememberInTab"
                type="checkbox"
                checked={rememberInTab}
                onChange={(e) => setRememberInTab(e.target.checked)}
                className="mt-0.5 size-4 shrink-0 accent-[var(--brand)] cursor-pointer"
              />
              <label
                htmlFor="remember-in-tab"
                className="text-xs font-medium text-[var(--text-primary)] cursor-pointer select-none"
              >
                仅在当前标签页记住（使用 <code>sessionStorage</code>）
              </label>
            </div>
            <p className="flex items-start gap-1.5 pl-6 text-[11px] leading-relaxed text-[var(--text-muted)]">
              <ShieldCheck className="mt-0.5 size-3.5 shrink-0 text-[var(--brand)]" aria-hidden="true" />
              <span>
                默认仅驻留当前页面内存，刷新或关闭即销毁；勾选后仅在当前标签页刷新保活，绝不写入{' '}
                <code>localStorage</code> 或 Cookie。
              </span>
            </p>
          </div>

          <Button type="submit" variant="primary" size="md" disabled={submitting} className="w-full h-10">
            {submitting ? '正在校验访问令牌...' : '解锁进入控制台'}
          </Button>
        </form>
      </section>
    </main>
  );
}
