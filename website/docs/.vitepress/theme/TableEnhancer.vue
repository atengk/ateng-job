<!--
  文档站表格自适应增强挂载器（无可见 DOM 渲染）：
  - 扫描当前路由下所有 Markdown 构建期包裹的 [data-vp-table-card] 表格，通过 ResizeObserver 与滚动事件动态监测横向溢出
  - 未溢出短表零工具栏噪音；仅溢出宽表显露轻量顶栏（行列徽章 + 左右快滚 + 宽屏查看弹窗）、边缘滚动阴影与桌面端粘性首列
  - 自动标记短行内代码防止被拆分折行，同时保持长命令与完整包路径优雅自动换行
  @author Ateng
  @since 2026-12-29
-->
<script setup lang="ts">
import { nextTick, onMounted, onUnmounted, watch } from 'vue';
import { useRoute } from 'vitepress';
import { openTableModal } from './tableModalStore';

/** 行内代码长度不超过该阈值时禁止断行，避免 FOR UPDATE SKIP LOCKED、版本号等短标识被腰斩，同时放行超长类名优雅折行 */
const SHORT_CODE_MAX_LEN = 24;

/** 触发溢出增强的像素容差，过滤浏览器亚像素舍入抖动 */
const OVERFLOW_TOLERANCE_PX = 4;

const route = useRoute();
let cleanupFns: Array<() => void> = [];
let resizeObserver: ResizeObserver | null = null;

/**
 * 向上查找表格所属的最近章节标题，用于无障碍标签与宽屏弹窗标题。
 */
function findNearestHeading(card: HTMLElement): string {
  let cursor: Element | null = card.previousElementSibling;
  while (cursor) {
    if (/^H[1-4]$/.test(cursor.tagName)) {
      // VitePress 标题内嵌的 .header-anchor 为 "#" 或空白文本，需剥离
      const clone = cursor.cloneNode(true) as HTMLElement;
      clone.querySelectorAll('.header-anchor').forEach((el) => el.remove());
      const text = clone.textContent?.replace(/\s+/g, ' ').trim();
      if (text) return text;
    }
    cursor = cursor.previousElementSibling;
  }
  const pageTitle = document.querySelector('.vp-doc h1')?.textContent?.replace(/#/g, '').trim();
  return pageTitle || '数据表格';
}

/**
 * 标记短行内代码避免词组被拆断，并统计表格行列数。
 */
function annotateTable(card: HTMLElement, table: HTMLTableElement): { cols: number; rows: number } {
  const headerCells = table.querySelectorAll('thead tr:first-child th');
  const firstBodyCells = table.querySelectorAll('tbody tr:first-child td');
  const cols = headerCells.length || firstBodyCells.length;
  const rows = table.querySelectorAll('tbody tr').length;

  card.dataset.cols = String(cols);
  table.dataset.cols = String(cols);

  table.querySelectorAll('td code, th code').forEach((codeEl) => {
    const text = (codeEl.textContent ?? '').trim();
    if (text.length > 0 && text.length <= SHORT_CODE_MAX_LEN) {
      codeEl.setAttribute('data-nowrap', 'true');
    } else {
      codeEl.removeAttribute('data-nowrap');
    }
  });

  return { cols, rows };
}

/**
 * 评估首列是否适合粘性冻结（需至少 3 列且首列宽度不超过可视区域一半，避免窄宽下遮挡主体数据）。
 */
function shouldStickFirstColumn(table: HTMLTableElement, scroller: HTMLElement, cols: number): boolean {
  if (cols < 3) return false;
  const firstTh = table.querySelector<HTMLElement>('thead tr:first-child th:first-child');
  if (!firstTh) return false;
  const firstWidth = firstTh.getBoundingClientRect().width;
  return firstWidth > 0 && firstWidth <= Math.max(240, scroller.clientWidth * 0.44);
}

function syncCardState(
  card: HTMLElement,
  frame: HTMLElement,
  scroller: HTMLElement,
  table: HTMLTableElement,
  bar: HTMLElement | null,
  prevBtn: HTMLButtonElement | null,
  nextBtn: HTMLButtonElement | null,
  cols: number,
) {
  const maxScroll = scroller.scrollWidth - scroller.clientWidth;
  const isOverflow = maxScroll > OVERFLOW_TOLERANCE_PX;

  card.dataset.overflow = isOverflow ? 'true' : 'false';
  if (bar) {
    bar.hidden = !isOverflow;
  }

  if (!isOverflow) {
    frame.dataset.canScrollLeft = 'false';
    frame.dataset.canScrollRight = 'false';
    card.dataset.stickyFirst = 'false';
    return;
  }

  const canLeft = scroller.scrollLeft > 2;
  const canRight = scroller.scrollLeft < maxScroll - 2;
  frame.dataset.canScrollLeft = canLeft ? 'true' : 'false';
  frame.dataset.canScrollRight = canRight ? 'true' : 'false';
  card.dataset.stickyFirst = shouldStickFirstColumn(table, scroller, cols) ? 'true' : 'false';

  if (prevBtn) prevBtn.disabled = !canLeft;
  if (nextBtn) nextBtn.disabled = !canRight;
}

function teardown() {
  resizeObserver?.disconnect();
  resizeObserver = null;
  for (const fn of cleanupFns) {
    fn();
  }
  cleanupFns = [];
}

function enhanceTables() {
  teardown();
  if (typeof document === 'undefined') return;

  const cards = Array.from(document.querySelectorAll<HTMLElement>('.vp-doc [data-vp-table-card]'));
  if (cards.length === 0) return;

  const syncMap = new WeakMap<Element, () => void>();
  if (typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver((entries) => {
      for (const entry of entries) {
        syncMap.get(entry.target)?.();
      }
    });
  }

  for (const card of cards) {
    const frame = card.querySelector<HTMLElement>('.vp-table-frame');
    const scroller = card.querySelector<HTMLElement>('.vp-table-scroller');
    const table = scroller?.querySelector<HTMLTableElement>('table');
    if (!frame || !scroller || !table) continue;

    const bar = card.querySelector<HTMLElement>('.vp-table-bar');
    const metaEl = card.querySelector<HTMLElement>('[data-vp-table-meta]');
    const prevBtn = card.querySelector<HTMLButtonElement>('[data-vp-table-scroll="prev"]');
    const nextBtn = card.querySelector<HTMLButtonElement>('[data-vp-table-scroll="next"]');
    const expandBtn = card.querySelector<HTMLButtonElement>('[data-vp-table-expand]');

    const title = findNearestHeading(card);
    const { cols, rows } = annotateTable(card, table);
    scroller.setAttribute('aria-label', `${title}（${cols} 列 ${rows} 行）`);
    if (metaEl) {
      metaEl.textContent = `${cols} 列 · ${rows} 行`;
    }

    const runSync = () => syncCardState(card, frame, scroller, table, bar, prevBtn, nextBtn, cols);
    syncMap.set(scroller, runSync);
    syncMap.set(table, runSync);
    resizeObserver?.observe(scroller);
    resizeObserver?.observe(table);

    const onScroll = () => runSync();
    scroller.addEventListener('scroll', onScroll, { passive: true });
    cleanupFns.push(() => scroller.removeEventListener('scroll', onScroll));

    if (prevBtn) {
      const onPrev = () => {
        const delta = Math.max(180, Math.round(scroller.clientWidth * 0.65));
        scroller.scrollBy({ left: -delta, behavior: 'smooth' });
      };
      prevBtn.addEventListener('click', onPrev);
      cleanupFns.push(() => prevBtn.removeEventListener('click', onPrev));
    }

    if (nextBtn) {
      const onNext = () => {
        const delta = Math.max(180, Math.round(scroller.clientWidth * 0.65));
        scroller.scrollBy({ left: delta, behavior: 'smooth' });
      };
      nextBtn.addEventListener('click', onNext);
      cleanupFns.push(() => nextBtn.removeEventListener('click', onNext));
    }

    if (expandBtn) {
      const onExpand = () => {
        const cloned = table.cloneNode(true) as HTMLTableElement;
        // 清除克隆树内的 id 属性，避免与底层正文 DOM 产生重复 ID
        cloned.removeAttribute('id');
        cloned.querySelectorAll('[id]').forEach((el) => el.removeAttribute('id'));
        openTableModal({
          title,
          cols,
          rows,
          stickyFirst: cols >= 3,
          tableEl: cloned,
        });
      };
      expandBtn.addEventListener('click', onExpand);
      cleanupFns.push(() => expandBtn.removeEventListener('click', onExpand));
    }

    runSync();
  }
}

onMounted(() => {
  void nextTick(() => enhanceTables());
});

watch(
  () => route.path,
  () => {
    void nextTick(() => {
      // 等待 VitePress 内容切换完成一帧后重新测量表格尺寸
      window.requestAnimationFrame(() => enhanceTables());
    });
  },
);

onUnmounted(() => {
  teardown();
});
</script>

<template>
  <span class="vp-table-enhancer-sentinel" aria-hidden="true" />
</template>
