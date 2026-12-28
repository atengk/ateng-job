<!--
  控制台真机截图展示组件：自动使用 VitePress withBase() 拼接部署子路径，
  支持亮/暗双主题成对截图切换与首页 Hero Showcase 模式。
  @author Ateng
  @since 2026-12-28
-->
<script setup lang="ts">
import { withBase } from 'vitepress';

defineProps<{
  src: string;
  darkSrc?: string;
  alt: string;
  caption?: string;
  hero?: boolean;
}>();
</script>

<template>
  <div v-if="hero" class="hero-showcase">
    <div :class="['hero-showcase-frame', darkSrc ? 'light-only' : '']">
      <img :src="withBase(src)" :alt="alt" loading="eager" />
    </div>
    <div v-if="darkSrc" class="hero-showcase-frame dark-only">
      <img :src="withBase(darkSrc)" :alt="alt" loading="eager" />
    </div>
    <p v-if="caption" class="doc-caption">{{ caption }}</p>
  </div>
  <figure v-else class="doc-figure">
    <div :class="['doc-shot', darkSrc ? 'light-only' : '']">
      <img :src="withBase(src)" :alt="alt" loading="lazy" />
    </div>
    <div v-if="darkSrc" class="doc-shot dark-only">
      <img :src="withBase(darkSrc)" :alt="alt" loading="lazy" />
    </div>
    <figcaption v-if="caption" class="doc-caption">{{ caption }}</figcaption>
  </figure>
</template>
