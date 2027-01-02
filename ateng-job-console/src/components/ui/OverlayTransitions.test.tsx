/**
 * 全站浮层与侧边抽屉双向过渡契约回归测试：
 * - 验证 Dialog（drawer / drawer-left / modal）支持 Base UI 双向状态过渡与退场期间内容快照冻结（不闪白）；
 * - 验证 RowActionMenu 基于 Base UI Menu 展开/收起且阻断点击冒泡；
 * - 验证 ToastViewport 在真实浏览器动画环境下平滑标记 data-closing 退场；
 * - 守卫 index.css 双向过渡与 prefers-reduced-motion 温和淡变规范（杜绝全局 0.01ms 硬切回退）。
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { useState } from 'react';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import indexCss from '../../index.css?raw';
import { Dialog } from './Dialog';
import { RowActionMenu } from './RowActionMenu';
import { ToastViewport, type ToastMessage } from './Toast';

afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe('浮层、侧边抽屉与弹出菜单双向动效与退场防闪白契约', () => {
  it('侧边抽屉退场过渡期间自动冻结最后打开帧的标题与正文，避免业务置空 target 导致闪白', async () => {
    // 模拟真实浏览器支持 getAnimations，使 Base UI 进入 data-ending-style 退场态并等待动画结束
    let resolveFinish!: () => void;
    const finishedPromise = new Promise<void>((resolve) => {
      resolveFinish = resolve;
    });
    const fakeAnimation = {
      finished: finishedPromise,
      effect: {
        getTiming: () => ({ duration: 230, iterations: 1 }),
        getComputedTiming: () => ({ duration: 230, iterations: 1 }),
      },
    } as unknown as Animation;

    const originalGetAnimations = Element.prototype.getAnimations;
    Element.prototype.getAnimations = vi.fn(() => [fakeAnimation]);

    try {
      function Harness() {
        const [target, setTarget] = useState<{ title: string; body: string } | null>({
          title: '任务详情：order-reconcile',
          body: 'Cron 表达式 0 0 2 * * ?',
        });
        return (
          <Dialog
            open={target !== null}
            onOpenChange={(next) => {
              if (!next) setTarget(null);
            }}
            variant="drawer"
            title={target?.title ?? ''}
            description={target ? '运行中' : undefined}
          >
            <div>{target ? target.body : '空状态'}</div>
          </Dialog>
        );
      }

      render(<Harness />);

      const popup = await screen.findByRole('dialog');
      expect(popup).toHaveAttribute('data-dialog-variant', 'drawer');
      expect(popup.className).toContain('console-drawer-surface');
      expect(screen.getByText('任务详情：order-reconcile')).toBeInTheDocument();
      expect(screen.getByText('Cron 表达式 0 0 2 * * ?')).toBeInTheDocument();

      // 点击关闭触发 target=null，此时应进入 data-ending-style 并保持原内容不闪白
      fireEvent.click(screen.getByRole('button', { name: '关闭弹窗' }));

      await waitFor(() => {
        expect(screen.getByRole('dialog')).toHaveAttribute('data-ending-style');
      });
      expect(screen.getByText('任务详情：order-reconcile')).toBeInTheDocument();
      expect(screen.getByText('Cron 表达式 0 0 2 * * ?')).toBeInTheDocument();
      expect(screen.queryByText('空状态')).not.toBeInTheDocument();

      // 动画结束后 Base UI 正式卸载 Portal
      await act(async () => {
        resolveFinish();
        await finishedPromise;
      });
      await waitFor(() => {
        expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
      });
    } finally {
      if (originalGetAnimations) {
        Element.prototype.getAnimations = originalGetAnimations;
      } else {
        delete (Element.prototype as { getAnimations?: unknown }).getAnimations;
      }
    }
  });

  it('居中模态弹窗使用独立 Viewport 居中容器，Popup 自身无位移居中类冲突且携带 console-modal-surface', async () => {
    render(
      <Dialog open onOpenChange={vi.fn()} title="确认操作">
        <p>模态正文</p>
      </Dialog>,
    );

    const popup = await screen.findByRole('dialog');
    expect(popup).toHaveAttribute('data-dialog-variant', 'modal');
    expect(popup.className).toContain('console-modal-surface');
    expect(popup.className).not.toContain('-translate-x-1/2');
    expect(popup.className).not.toContain('-translate-y-1/2');
  });

  it('RowActionMenu 基于 Base UI Menu 展开弹出层、支持菜单项触发并阻断点击向表格行冒泡', async () => {
    const onRowClick = vi.fn();
    const onEdit = vi.fn();
    const onDelete = vi.fn();

    render(
      <div onClick={onRowClick}>
        <RowActionMenu
          ariaLabel="测试行操作"
          items={[
            { key: 'edit', label: '编辑任务', onSelect: onEdit },
            { key: 'delete', label: '删除任务', danger: true, dividerBefore: true, onSelect: onDelete },
          ]}
        />
      </div>,
    );

    const trigger = screen.getByRole('button', { name: '测试行操作' });
    fireEvent.click(trigger);
    expect(onRowClick).not.toHaveBeenCalled();

    const menuPopup = await screen.findByRole('menu');
    expect(menuPopup.className).toContain('console-menu-popup');

    fireEvent.click(screen.getByRole('menuitem', { name: '编辑任务' }));
    expect(onEdit).toHaveBeenCalledTimes(1);
    expect(onRowClick).not.toHaveBeenCalled();
  });

  it('ToastViewport 在支持动画的浏览器中先标记 data-closing 播放退场过渡再卸载', () => {
    vi.useFakeTimers();
    const originalGetAnimations = Element.prototype.getAnimations;
    Element.prototype.getAnimations = vi.fn(() => []);

    try {
      const msg: ToastMessage = { id: 1, tone: 'success', text: '操作已完成' };
      const { rerender } = render(<ToastViewport items={[msg]} onDismiss={vi.fn()} />);

      const toastEl = screen.getByRole('status');
      expect(toastEl.className).toContain('console-toast-item');
      expect(toastEl).not.toHaveAttribute('data-closing');

      // 从 items 移除后先进入 data-closing="true" 播放退场动画
      rerender(<ToastViewport items={[]} onDismiss={vi.fn()} />);
      expect(screen.getByRole('status')).toHaveAttribute('data-closing', 'true');

      // 退场过渡结束后正式卸载
      act(() => {
        vi.advanceTimersByTime(220);
      });
      expect(screen.queryByRole('status')).not.toBeInTheDocument();
    } finally {
      if (originalGetAnimations) {
        Element.prototype.getAnimations = originalGetAnimations;
      } else {
        delete (Element.prototype as { getAnimations?: unknown }).getAnimations;
      }
    }
  });

  it('全局样式表完整定义双向状态过渡与减弱动态温和淡变规则，禁止全局 0.01ms 硬切回退', () => {
    expect(indexCss).toContain('.console-drawer-surface');
    expect(indexCss).toContain('.console-drawer-left-surface');
    expect(indexCss).toContain('.console-modal-surface');
    expect(indexCss).toContain('.console-command-surface');
    expect(indexCss).toContain('.console-menu-popup');
    expect(indexCss).toContain('.console-toast-item');
    expect(indexCss).toContain('[data-starting-style]');
    expect(indexCss).toContain('[data-ending-style]');
    expect(indexCss).toContain('details::details-content');
    expect(indexCss).toContain('transition-behavior: allow-discrete;');
    expect(indexCss).toContain('.console-table-scroll:focus-visible');

    // 确认不再残留旧的单向硬切 keyframes 或全局通配 0.01ms 强杀过渡规则
    expect(indexCss).not.toContain('.console-drawer-enter');
    expect(indexCss).not.toContain('.console-modal-enter');
    expect(indexCss).not.toMatch(/@media\s*\(prefers-reduced-motion:\s*reduce\)\s*\{\s*\*,/);
  });
});
