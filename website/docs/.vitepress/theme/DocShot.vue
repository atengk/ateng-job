<!--
  控制台真机截图展示组件：自动使用 VitePress withBase() 拼接部署子路径，
  支持亮/暗双主题成对截图切换、首页 Hero Showcase 模式与点击原生灯箱放大查看。
  @author Ateng
  @since 2026-12-28
-->
<script setup lang="ts">
import { withBase } from 'vitepress';
import { openLightbox } from './lightboxStore';

const props = defineProps<{
  src: string;
  darkSrc?: string;
  alt: string;
  caption?: string;
  hero?: boolean;
}>();

function preview(targetSrc: string) {
  openLightbox({
    src: withBase(targetSrc),
    alt: props.alt,
    caption: props.caption ?? props.alt,
    lightCanvas: false,
    allowOpenInNewTab: true,
  });
}
</script>

<template>
  <div v-if="hero" class="hero-showcase">
    <button
      type="button"
      :class="['hero-showcase-frame doc-zoomable', darkSrc ? 'light-only' : '']"
      :aria-label="`点击放大查看：${alt}`"
      @click="preview(src)"
    >
      <img :src="withBase(src)" :alt="alt" loading="eager" />
      <span class="doc-zoom-pill" aria-hidden="true">点击放大</span>
    </button>
    <button
      v-if="darkSrc"
      type="button"
      class="hero-showcase-frame doc-zoomable dark-only"
      :aria-label="`点击放大查看：${alt}`"
      @click="preview(darkSrc)"
    >
      <img :src="withBase(darkSrc)" :alt="alt" loading="eager" />
      <span class="doc-zoom-pill" aria-hidden="true">点击放大</span>
    </button>
    <p v-if="caption" class="doc-caption">{{ caption }}</p>
  </div>
  <figure v-else class="doc-figure">
    <button
      type="button"
      :class="['doc-shot doc-zoomable', darkSrc ? 'light-only' : '']"
      :aria-label="`点击放大查看：${alt}`"
      @click="preview(src)"
    >
      <img :src="withBase(src)" :alt="alt" loading="lazy" />
      <span class="doc-zoom-pill" aria-hidden="true">点击放大</span>
    </button>
    <button
      v-if="darkSrc"
      type="button"
      class="doc-shot doc-zoomable dark-only"
      :aria-label="`点击放大查看：${alt}`"
      @click="preview(darkSrc)"
    >
      <img :src="withBase(darkSrc)" :alt="alt" loading="lazy" />
      <span class="doc-zoom-pill" aria-hidden="true">点击放大</span>
    </button>
    <figcaption v-if="caption" class="doc-caption">{{ caption }}</figcaption>
  </figure>
</template>
