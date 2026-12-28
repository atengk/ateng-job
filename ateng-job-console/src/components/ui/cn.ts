/**
 * 极简 CSS 类名合并辅助函数（零第三方工具包）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
export function cn(...inputs: Array<string | false | null | undefined>): string {
  return inputs.filter(Boolean).join(' ');
}
