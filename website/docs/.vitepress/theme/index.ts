/**
 * VitePress 默认主题扩展入口：
 * - 注册全局 DocShot / DocDiagram 组件，并覆写默认 Mermaid 组件为交互式矢量画板 MermaidCanvas
 * - 挂载零依赖原生 <dialog> 图片/画板灯箱、宽屏表格弹窗与表格自适应增强挂载器至 layout-bottom 槽位
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { h } from 'vue';
import DefaultTheme from 'vitepress/theme';
import type { Theme } from 'vitepress';
import DocShot from './DocShot.vue';
import DocDiagram from './DocDiagram.vue';
import MermaidCanvas from './MermaidCanvas.vue';
import ImageLightbox from './ImageLightbox.vue';
import TableEnhancer from './TableEnhancer.vue';
import TableModal from './TableModal.vue';
import './custom.css';

const theme: Theme = {
  extends: DefaultTheme,
  Layout() {
    return h(DefaultTheme.Layout, null, {
      'layout-bottom': () => [h(ImageLightbox), h(TableEnhancer), h(TableModal)],
    });
  },
  enhanceApp({ app }) {
    app.component('DocShot', DocShot);
    app.component('DocDiagram', DocDiagram);
    app.component('Mermaid', MermaidCanvas);
  },
};

export default theme;
