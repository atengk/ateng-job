<!--
  零第三方依赖原生 <dialog> Top Layer 全站图片与矢量画板全屏灯箱：
  - 使用 showModal() + closedby="any"（附 Safari 坐标兜底）实现可靠点击遮罩/Esc 关闭与焦点陷阱
  - 支持高清截图（<img>）与 Mermaid 真矢量 SVG DOM（v-html）两种模式，均支持 50%~400% 滚轮缩放与拖拽平移
  @author Ateng
  @since 2026-12-28
-->
<script setup lang="ts">
import { ref, watch } from 'vue';
import { closeLightbox, lightboxState } from './lightboxStore';

const MIN_SCALE = 0.5;
const MAX_SCALE = 4;
const STEP_SCALE = 0.25;

const dialogRef = ref<HTMLDialogElement | null>(null);
const scale = ref(1);
const translateX = ref(0);
const translateY = ref(0);
const dragging = ref(false);
let dragMoved = false;

let dragStartX = 0;
let dragStartY = 0;
let originX = 0;
let originY = 0;

function resetTransform() {
  scale.value = 1;
  translateX.value = 0;
  translateY.value = 0;
}

function clampScale(next: number): number {
  return Math.min(MAX_SCALE, Math.max(MIN_SCALE, Math.round(next * 100) / 100));
}

function zoomBy(delta: number) {
  const next = clampScale(scale.value + delta);
  scale.value = next;
  if (next <= 1) {
    translateX.value = 0;
    translateY.value = 0;
  }
}

function toggleDoubleClickZoom() {
  if (scale.value > 1.05) {
    resetTransform();
  } else {
    scale.value = 2;
  }
}

function handleWheel(event: WheelEvent) {
  event.preventDefault();
  const delta = event.deltaY < 0 ? STEP_SCALE : -STEP_SCALE;
  zoomBy(delta);
}

function handlePointerDown(event: PointerEvent) {
  if (event.button !== 0 || scale.value <= 1) return;
  dragging.value = true;
  dragMoved = false;
  dragStartX = event.clientX;
  dragStartY = event.clientY;
  originX = translateX.value;
  originY = translateY.value;
  (event.currentTarget as HTMLElement | null)?.setPointerCapture?.(event.pointerId);
}

function handlePointerMove(event: PointerEvent) {
  if (!dragging.value) return;
  const dx = event.clientX - dragStartX;
  const dy = event.clientY - dragStartY;
  if (Math.abs(dx) > 3 || Math.abs(dy) > 3) {
    dragMoved = true;
  }
  translateX.value = originX + dx;
  translateY.value = originY + dy;
}

function handlePointerUp(event: PointerEvent) {
  if (!dragging.value) return;
  dragging.value = false;
  (event.currentTarget as HTMLElement | null)?.releasePointerCapture?.(event.pointerId);
}

function handleStageSelfClick() {
  if (dragMoved) {
    dragMoved = false;
    return;
  }
  closeLightbox();
}

function handleDialogClick(event: MouseEvent) {
  const dlg = dialogRef.value;
  if (!dlg || event.target !== dlg) return;
  const rect = dlg.getBoundingClientRect();
  const inside =
    rect.top <= event.clientY &&
    event.clientY <= rect.top + rect.height &&
    rect.left <= event.clientX &&
    event.clientX <= rect.left + rect.width;
  if (!inside) {
    closeLightbox();
  }
}

function handleDialogKeydown(event: KeyboardEvent) {
  if (event.key === '+' || event.key === '=') {
    event.preventDefault();
    zoomBy(STEP_SCALE);
  } else if (event.key === '-' || event.key === '_') {
    event.preventDefault();
    zoomBy(-STEP_SCALE);
  } else if (event.key === '0') {
    event.preventDefault();
    resetTransform();
  }
}

function handleDialogClose() {
  lightboxState.open = false;
  resetTransform();
}

watch(
  () => lightboxState.open,
  (isOpen) => {
    const dlg = dialogRef.value;
    if (!dlg) return;
    if (isOpen) {
      resetTransform();
      if (!dlg.open) {
        dlg.showModal();
      }
    } else if (dlg.open) {
      dlg.close();
    }
  },
);
</script>

<template>
  <dialog
    ref="dialogRef"
    class="vp-image-lightbox"
    closedby="any"
    aria-modal="true"
    :aria-label="lightboxState.payload?.alt || '全屏画板与图片预览'"
    @close="handleDialogClose"
    @click="handleDialogClick"
    @keydown="handleDialogKeydown"
  >
    <div v-if="lightboxState.payload" class="vp-lightbox-shell">
      <header class="vp-lightbox-toolbar">
        <p class="vp-lightbox-title">{{ lightboxState.payload.caption || lightboxState.payload.alt }}</p>
        <div class="vp-lightbox-actions">
          <button type="button" class="vp-lightbox-btn" aria-label="缩小" title="缩小 (-)" @click="zoomBy(-STEP_SCALE)">
            −
          </button>
          <span class="vp-lightbox-zoom-label">{{ Math.round(scale * 100) }}%</span>
          <button type="button" class="vp-lightbox-btn" aria-label="放大" title="放大 (+)" @click="zoomBy(STEP_SCALE)">
            +
          </button>
          <button type="button" class="vp-lightbox-btn" aria-label="复原 100%" title="复原大小 (0)" @click="resetTransform">
            1:1
          </button>
          <a
            v-if="lightboxState.payload.src && lightboxState.payload.allowOpenInNewTab !== false"
            :href="lightboxState.payload.src"
            target="_blank"
            rel="noopener noreferrer"
            class="vp-lightbox-btn"
            aria-label="在新标签页打开原图"
            title="新标签打开原图"
          >
            原图 ↗
          </a>
          <button
            type="button"
            class="vp-lightbox-btn vp-lightbox-close"
            aria-label="关闭预览"
            title="关闭 (Esc)"
            @click="closeLightbox"
          >
            ✕
          </button>
        </div>
      </header>

      <div
        class="vp-lightbox-stage"
        :class="{
          'is-draggable': scale > 1,
          'is-dragging': dragging,
          'is-board-stage': Boolean(lightboxState.payload.svgHtml || lightboxState.payload.lightCanvas),
        }"
        @wheel="handleWheel"
        @dblclick="toggleDoubleClickZoom"
        @pointerdown="handlePointerDown"
        @pointermove="handlePointerMove"
        @pointerup="handlePointerUp"
        @pointercancel="handlePointerUp"
        @click.self="handleStageSelfClick"
      >
        <div
          class="vp-lightbox-media-frame"
          :class="{
            'is-light-canvas': lightboxState.payload.lightCanvas,
            'is-svg-canvas': Boolean(lightboxState.payload.svgHtml),
          }"
          :style="{
            transform: `translate3d(${translateX}px, ${translateY}px, 0) scale(${scale})`,
          }"
        >
          <div
            v-if="lightboxState.payload.svgHtml"
            class="vp-lightbox-inline-svg"
            v-html="lightboxState.payload.svgHtml"
          />
          <img
            v-else-if="lightboxState.payload.src"
            :src="lightboxState.payload.src"
            :alt="lightboxState.payload.alt"
            draggable="false"
          />
        </div>
      </div>

      <footer class="vp-lightbox-hint">
        滚轮缩放 · 双击切换 200% · 放大后可拖拽平移 · 按 Esc 或点击空白关闭
      </footer>
    </div>
  </dialog>
</template>
