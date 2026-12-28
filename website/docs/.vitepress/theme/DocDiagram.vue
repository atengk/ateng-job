<!--
  Draw.io 矢量架构图交互画板组件：自动使用 withBase() 拼接部署子路径，
  内嵌统一交互画板外壳，支持原地缩放/平移、1:1 复原、全屏灯箱与新标签打开无损矢量 SVG。
  @author Ateng
  @since 2026-12-28
-->
<script setup lang="ts">
import { computed } from 'vue';
import { withBase } from 'vitepress';
import DiagramCanvas from './DiagramCanvas.vue';
import { openLightbox } from './lightboxStore';

const props = defineProps<{
  src: string;
  alt: string;
  caption?: string;
}>();

const resolvedSrc = computed(() => withBase(props.src));

function openFullscreen() {
  openLightbox({
    src: resolvedSrc.value,
    alt: props.alt,
    caption: props.caption ?? props.alt,
    lightCanvas: true,
    allowOpenInNewTab: true,
  });
}
</script>

<template>
  <figure class="doc-figure">
    <DiagramCanvas
      badge="Draw.io 架构画板"
      :title="alt"
      :raw-href="resolvedSrc"
      :force-light-board="true"
      @fullscreen="openFullscreen"
    >
      <img
        :src="resolvedSrc"
        :alt="alt"
        loading="lazy"
        draggable="false"
        class="vp-drawio-svg"
      />
    </DiagramCanvas>
    <figcaption v-if="caption" class="doc-caption">{{ caption }}</figcaption>
  </figure>
</template>
