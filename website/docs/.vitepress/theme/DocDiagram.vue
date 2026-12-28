<!--
  Draw.io 矢量架构图展示组件：自动使用 withBase() 拼接部署子路径，
  在亮/暗双主题下均保持高对比白底卡片与横向滚动兜底。
  @author Ateng
  @since 2026-12-28
-->
<script setup lang="ts">
import { withBase } from 'vitepress';

defineProps<{
  src: string;
  alt: string;
  caption?: string;
}>();
</script>

<template>
  <figure class="doc-figure">
    <div class="doc-diagram">
      <img :src="withBase(src)" :alt="alt" loading="lazy" />
    </div>
    <figcaption v-if="caption" class="doc-caption">{{ caption }}</figcaption>
  </figure>
</template>
