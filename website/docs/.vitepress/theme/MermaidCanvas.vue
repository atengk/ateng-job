<!--
  自定义 Mermaid 交互式矢量画板组件（覆写 vitepress-plugin-mermaid 默认渲染器）：
  - 直接将 Markdown 中的 Mermaid 代码渲染为真矢量 DOM <svg> 置于交互画板内（非静态图片）
  - 自动跟随页面亮/暗主题注入高对比 AtengJob 天青蓝与深炭曜石双套配色
  - 支持原地缩放/平移/全屏矢量画板，并保留「源码查看 / 一键复制 Mermaid 代码」
  @author Ateng
  @since 2026-12-28
-->
<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';
import mermaid from 'mermaid';
import DiagramCanvas from './DiagramCanvas.vue';
import { openLightbox } from './lightboxStore';

const props = defineProps<{
  graph: string;
  id: string;
  class?: string;
}>();

const sourceCode = computed(() => {
  try {
    return decodeURIComponent(props.graph).trim();
  } catch {
    return props.graph;
  }
});

const diagramTitle = computed(() => {
  const firstLine = sourceCode.value.split(/\r?\n/)[0]?.trim() ?? '';
  if (firstLine.startsWith('sequenceDiagram')) return '时序交互图';
  if (firstLine.startsWith('stateDiagram')) return '状态机图';
  if (firstLine.startsWith('flowchart') || firstLine.startsWith('graph')) return '流程图';
  return '矢量原理图';
});

const svgHtml = ref('');
const renderError = ref<string | null>(null);
const isDarkTheme = ref(false);
let observer: MutationObserver | null = null;
let renderSeq = 0;

function buildThemeConfig(dark: boolean) {
  const fontFamily = 'ui-sans-serif, system-ui, -apple-system, "PingFang SC", "Microsoft YaHei", sans-serif';
  const flowchart = {
    htmlLabels: true,
    padding: 18,
    nodeSpacing: 44,
    rankSpacing: 56,
  };
  if (dark) {
    return {
      startOnLoad: false,
      securityLevel: 'strict' as const,
      theme: 'base' as const,
      flowchart,
      themeVariables: {
        darkMode: true,
        fontFamily,
        background: 'transparent',
        primaryColor: '#132238',
        primaryTextColor: '#f1f5f9',
        primaryBorderColor: '#38bdf8',
        lineColor: '#94a3b8',
        secondaryColor: '#172033',
        tertiaryColor: '#0f172a',
        actorBkg: '#111c30',
        actorBorder: '#38bdf8',
        actorTextColor: '#f8fafc',
        actorLineColor: '#475569',
        signalColor: '#cbd5e1',
        signalTextColor: '#e2e8f0',
        labelBoxBkgColor: '#162033',
        labelBoxBorderColor: '#334155',
        labelTextColor: '#e2e8f0',
        loopTextColor: '#7dd3fc',
        noteBkgColor: '#0c2742',
        noteBorderColor: '#38bdf8',
        noteTextColor: '#e0f2fe',
      },
    };
  }
  return {
    startOnLoad: false,
    securityLevel: 'strict' as const,
    theme: 'base' as const,
    flowchart,
    themeVariables: {
      darkMode: false,
      fontFamily,
      background: 'transparent',
      primaryColor: '#e0f2fe',
      primaryTextColor: '#0f172a',
      primaryBorderColor: '#0284c7',
      lineColor: '#334155',
      secondaryColor: '#f1f5f9',
      tertiaryColor: '#f8fafc',
      actorBkg: '#f0f9ff',
      actorBorder: '#0284c7',
      actorTextColor: '#0f172a',
      actorLineColor: '#94a3b8',
      signalColor: '#0f172a',
      signalTextColor: '#0f172a',
      labelBoxBkgColor: '#f8fafc',
      labelBoxBorderColor: '#cbd5e1',
      labelTextColor: '#0f172a',
      loopTextColor: '#0369a1',
      noteBkgColor: '#f0f9ff',
      noteBorderColor: '#38bdf8',
      noteTextColor: '#0c4a6e',
    },
  };
}

async function renderSvg() {
  const dark = document.documentElement.classList.contains('dark');
  isDarkTheme.value = dark;
  renderError.value = null;
  try {
    mermaid.initialize(buildThemeConfig(dark));
    const uniqueId = `${props.id}-${++renderSeq}`;
    const result = await mermaid.render(uniqueId, sourceCode.value);
    svgHtml.value = result.svg;
  } catch (err) {
    renderError.value = err instanceof Error ? err.message : String(err);
  }
}

async function handleFullscreen() {
  if (!svgHtml.value) return;
  let fullscreenSvg = svgHtml.value;
  try {
    // 独立生成专属 ID 的矢量 SVG，彻底避免与页面内嵌 SVG 发生 id/marker url(#...) 冲突
    mermaid.initialize(buildThemeConfig(isDarkTheme.value));
    const result = await mermaid.render(`${props.id}-fs-${++renderSeq}`, sourceCode.value);
    fullscreenSvg = result.svg;
  } catch {
    // 回退至已有 SVG
  }
  openLightbox({
    svgHtml: fullscreenSvg,
    alt: `Mermaid ${diagramTitle.value}`,
    caption: `Mermaid 矢量画板 · ${diagramTitle.value}（无损真矢量，支持滚轮缩放与拖拽平移）`,
    lightCanvas: !isDarkTheme.value,
    allowOpenInNewTab: false,
  });
}

onMounted(() => {
  void renderSvg();
  observer = new MutationObserver(() => {
    const nextDark = document.documentElement.classList.contains('dark');
    if (nextDark !== isDarkTheme.value) {
      void renderSvg();
    }
  });
  observer.observe(document.documentElement, { attributes: true, attributeFilter: ['class'] });
});

onUnmounted(() => {
  observer?.disconnect();
});
</script>

<template>
  <figure class="doc-figure">
    <DiagramCanvas
      badge="Mermaid 矢量画板"
      :title="diagramTitle"
      :source-code="sourceCode"
      :force-light-board="false"
      @fullscreen="handleFullscreen"
    >
      <div v-if="renderError" class="vp-board-error">
        Mermaid 渲染失败：{{ renderError }}
      </div>
      <div
        v-else-if="svgHtml"
        :class="['vp-mermaid-svg', props.class]"
        v-html="svgHtml"
      />
      <div v-else class="vp-board-loading">正在渲染矢量画板...</div>
    </DiagramCanvas>
  </figure>
</template>
