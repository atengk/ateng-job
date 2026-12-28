/**
 * VitePress 默认主题扩展入口：注册全局 DocShot / DocDiagram 组件（内置 withBase），
 * 并挂载品牌色、亮/暗双主题截图切换与图表卡片样式。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import DefaultTheme from 'vitepress/theme';
import type { Theme } from 'vitepress';
import DocShot from './DocShot.vue';
import DocDiagram from './DocDiagram.vue';
import './custom.css';

const theme: Theme = {
  extends: DefaultTheme,
  enhanceApp({ app }) {
    app.component('DocShot', DocShot);
    app.component('DocDiagram', DocDiagram);
  },
};

export default theme;
