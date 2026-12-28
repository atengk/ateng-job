<!--
  统一交互式矢量画板外壳（供 Mermaid 时序/流程图与 Draw.io 架构图共用）：
  - 点阵工程画板底纹，原地支持缩放（50%~300%）、Ctrl+滚轮缩放、拖拽平移、1:1 复原与全屏画板
  - 可选开启「查看源码 / 复制源码」切换（供 Mermaid 块使用）与「打开原图」链接（供 Draw.io SVG 使用）
  @author Ateng
  @since 2026-12-28
-->
<script setup lang="ts">
import { computed, ref } from 'vue';

const props = withDefaults(
  defineProps<{
    badge: string;
    title?: string;
    sourceCode?: string;
    rawHref?: string;
    /** true 时强制浅色点阵工程白板（适用于亮色锁定 Draw.io SVG）；false 时随页面亮/暗自适应 */
    forceLightBoard?: boolean;
  }>(),
  {
    title: '',
    sourceCode: '',
    rawHref: '',
    forceLightBoard: false,
  },
);

const emit = defineEmits<{
  (e: 'fullscreen'): void;
}>();

const MIN_SCALE = 0.5;
const MAX_SCALE = 3;
const STEP = 0.25;

const scale = ref(1);
const tx = ref(0);
const ty = ref(0);
const dragging = ref(false);
const showSource = ref(false);
const copied = ref(false);

let startX = 0;
let startY = 0;
let baseX = 0;
let baseY = 0;

const zoomPercent = computed(() => `${Math.round(scale.value * 100)}%`);

function clamp(v: number): number {
  return Math.min(MAX_SCALE, Math.max(MIN_SCALE, Math.round(v * 100) / 100));
}

function zoomBy(delta: number) {
  const next = clamp(scale.value + delta);
  scale.value = next;
  if (next <= 1) {
    tx.value = 0;
    ty.value = 0;
  }
}

function resetView() {
  scale.value = 1;
  tx.value = 0;
  ty.value = 0;
}

function handleWheel(event: WheelEvent) {
  // 仅按住 Ctrl / Meta 键滚轮时原地缩放，绝不劫持正常文档纵向滚动
  if (!event.ctrlKey && !event.metaKey) return;
  event.preventDefault();
  zoomBy(event.deltaY < 0 ? STEP : -STEP);
}

function handlePointerDown(event: PointerEvent) {
  if (event.button !== 0 || scale.value <= 1) return;
  dragging.value = true;
  startX = event.clientX;
  startY = event.clientY;
  baseX = tx.value;
  baseY = ty.value;
  (event.currentTarget as HTMLElement | null)?.setPointerCapture?.(event.pointerId);
}

function handlePointerMove(event: PointerEvent) {
  if (!dragging.value) return;
  tx.value = baseX + (event.clientX - startX);
  ty.value = baseY + (event.clientY - startY);
}

function handlePointerUp(event: PointerEvent) {
  if (!dragging.value) return;
  dragging.value = false;
  (event.currentTarget as HTMLElement | null)?.releasePointerCapture?.(event.pointerId);
}

function handleDoubleClick() {
  if (scale.value > 1.05) {
    resetView();
  } else {
    scale.value = 1.75;
  }
}

async function copySource() {
  if (!props.sourceCode || !navigator.clipboard?.writeText) return;
  try {
    await navigator.clipboard.writeText(props.sourceCode);
    copied.value = true;
    window.setTimeout(() => {
      copied.value = false;
    }, 1600);
  } catch {
    // 忽略无剪贴板权限环境
  }
}
</script>

<template>
  <div class="vp-diagram-board" :class="{ 'is-force-light': forceLightBoard }">
    <header class="vp-board-toolbar">
      <div class="vp-board-meta">
        <span class="vp-board-badge">{{ badge }}</span>
        <span v-if="title" class="vp-board-title">{{ title }}</span>
      </div>

      <div class="vp-board-controls">
        <template v-if="!showSource">
          <button type="button" class="vp-board-btn" aria-label="缩小画板" title="缩小" @click="zoomBy(-STEP)">
            −
          </button>
          <span class="vp-board-zoom">{{ zoomPercent }}</span>
          <button type="button" class="vp-board-btn" aria-label="放大画板" title="放大" @click="zoomBy(STEP)">
            +
          </button>
          <button type="button" class="vp-board-btn" aria-label="复原画板 100%" title="复原 1:1" @click="resetView">
            1:1
          </button>
        </template>

        <template v-if="sourceCode">
          <button
            type="button"
            class="vp-board-btn"
            :class="{ 'is-active': showSource }"
            :aria-pressed="showSource"
            @click="showSource = !showSource"
          >
            {{ showSource ? '画板' : '源码' }}
          </button>
          <button type="button" class="vp-board-btn" @click="copySource">
            {{ copied ? '已复制 ✓' : '复制' }}
          </button>
        </template>

        <a
          v-if="rawHref"
          :href="rawHref"
          target="_blank"
          rel="noopener noreferrer"
          class="vp-board-btn"
          title="在新标签页打开矢量原图"
        >
          原图 ↗
        </a>

        <button
          v-if="!showSource"
          type="button"
          class="vp-board-btn vp-board-btn-primary"
          aria-label="全屏查看矢量画板"
          title="全屏画板"
          @click="emit('fullscreen')"
        >
          全屏 ⤢
        </button>
      </div>
    </header>

    <div v-if="showSource && sourceCode" class="vp-board-source">
      <pre><code>{{ sourceCode }}</code></pre>
    </div>

    <div
      v-else
      class="vp-board-viewport"
      :class="{
        'is-draggable': scale > 1,
        'is-dragging': dragging,
      }"
      @wheel="handleWheel"
      @dblclick="handleDoubleClick"
      @pointerdown="handlePointerDown"
      @pointermove="handlePointerMove"
      @pointerup="handlePointerUp"
      @pointercancel="handlePointerUp"
    >
      <div
        class="vp-board-stage"
        :style="{
          transform: `translate3d(${tx}px, ${ty}px, 0) scale(${scale})`,
        }"
      >
        <slot />
      </div>
      <span class="vp-board-footnote" aria-hidden="true">
        Ctrl + 滚轮缩放 · 双击切换 175% · 放大后拖拽平移
      </span>
    </div>
  </div>
</template>
