<!--
  零第三方依赖原生 <dialog> 宽屏表格预览弹窗：
  - 跟随文档站当前亮/暗主题，支持横向展开至 min(96vw, 1520px)、表头纵向吸顶与桌面端首列横向冻结
  - 遵循原生 Modal Dialog 规范：showModal() + closedby="any"（附 pointerdown/pointerup 外部点击兜底，避免划选文本拖出边界误关）
  - 通过 overscroll-behavior: contain 隔离滚动穿透，绝不篡改 html/body 滚动条
  @author Ateng
  @since 2026-12-29
-->
<script setup lang="ts">
import { nextTick, onMounted, onUnmounted, ref, watch } from 'vue';
import { closeTableModal, tableModalState } from './tableModalStore';

const dialogRef = ref<HTMLDialogElement | null>(null);
const scrollerRef = ref<HTMLDivElement | null>(null);
const tableHostRef = ref<HTMLDivElement | null>(null);
const canScrollLeft = ref(false);
const canScrollRight = ref(false);

let pressedOutside = false;
let resizeObserver: ResizeObserver | null = null;

function isOutsideDialog(event: PointerEvent, dialog: HTMLDialogElement): boolean {
  const rect = dialog.getBoundingClientRect();
  return (
    event.clientX < rect.left ||
    event.clientX > rect.right ||
    event.clientY < rect.top ||
    event.clientY > rect.bottom
  );
}

function handlePointerDown(event: PointerEvent) {
  const dlg = dialogRef.value;
  if (!dlg) return;
  pressedOutside = isOutsideDialog(event, dlg);
}

function handlePointerUp(event: PointerEvent) {
  const dlg = dialogRef.value;
  if (!dlg) return;
  // 兼容不支持 closedby="any" 的浏览器（如 Safari），同时要求按下与松开均在弹窗外，防止划选文本误关
  if (!('closedBy' in HTMLDialogElement.prototype) && pressedOutside && isOutsideDialog(event, dlg)) {
    closeTableModal();
  }
  pressedOutside = false;
}

function syncScrollShadows() {
  const scroller = scrollerRef.value;
  if (!scroller) {
    canScrollLeft.value = false;
    canScrollRight.value = false;
    return;
  }
  const maxScroll = scroller.scrollWidth - scroller.clientWidth;
  canScrollLeft.value = scroller.scrollLeft > 2;
  canScrollRight.value = maxScroll > 2 && scroller.scrollLeft < maxScroll - 2;
}

function mountClonedTable() {
  const host = tableHostRef.value;
  const payload = tableModalState.payload;
  if (!host) return;
  host.replaceChildren();
  if (payload?.tableEl) {
    host.appendChild(payload.tableEl);
  }
  if (scrollerRef.value) {
    scrollerRef.value.scrollLeft = 0;
    scrollerRef.value.scrollTop = 0;
  }
  syncScrollShadows();
}

function handleDialogClose() {
  tableModalState.open = false;
  if (tableHostRef.value) {
    tableHostRef.value.replaceChildren();
  }
}

watch(
  () => [tableModalState.open, tableModalState.payload] as const,
  async ([isOpen]) => {
    const dlg = dialogRef.value;
    if (!dlg) return;
    if (isOpen) {
      await nextTick();
      mountClonedTable();
      if (!dlg.open) {
        dlg.showModal();
      }
      await nextTick();
      syncScrollShadows();
    } else if (dlg.open) {
      dlg.close();
    }
  },
);

onMounted(() => {
  if (typeof ResizeObserver !== 'undefined' && scrollerRef.value) {
    resizeObserver = new ResizeObserver(() => {
      syncScrollShadows();
    });
    resizeObserver.observe(scrollerRef.value);
  }
});

onUnmounted(() => {
  resizeObserver?.disconnect();
  resizeObserver = null;
});
</script>

<template>
  <dialog
    ref="dialogRef"
    class="vp-table-modal"
    closedby="any"
    aria-labelledby="vp-table-modal-title"
    @close="handleDialogClose"
    @pointerdown="handlePointerDown"
    @pointerup="handlePointerUp"
  >
    <div v-if="tableModalState.payload" class="vp-table-modal-shell">
      <header class="vp-table-modal-header">
        <div class="vp-table-modal-heading">
          <span class="vp-table-bar-pill">
            {{ tableModalState.payload.cols }} 列 · {{ tableModalState.payload.rows }} 行
          </span>
          <h1 id="vp-table-modal-title" class="vp-table-modal-title">
            {{ tableModalState.payload.title }}
          </h1>
        </div>

        <button
          type="button"
          class="vp-table-modal-close"
          aria-label="关闭宽屏表格预览"
          title="关闭 (Esc)"
          autofocus
          @click="closeTableModal"
        >
          关闭 ✕
        </button>
      </header>

      <div
        class="vp-table-modal-frame"
        :data-can-scroll-left="canScrollLeft ? 'true' : 'false'"
        :data-can-scroll-right="canScrollRight ? 'true' : 'false'"
        :data-sticky-first="tableModalState.payload.stickyFirst ? 'true' : 'false'"
      >
        <div
          ref="scrollerRef"
          class="vp-table-modal-scroller vp-doc"
          tabindex="0"
          role="region"
          :aria-label="tableModalState.payload.title"
          @scroll.passive="syncScrollShadows"
        >
          <div ref="tableHostRef" class="vp-table-modal-host" />
        </div>
      </div>

      <footer class="vp-table-modal-footer">
        支持自由选中复制单元格内容 · 纵向滚动自动吸顶表头 · 按 Esc 或点击遮罩关闭
      </footer>
    </div>
  </dialog>
</template>
