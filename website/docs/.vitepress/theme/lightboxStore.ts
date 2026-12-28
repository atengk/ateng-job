/**
 * VitePress 零依赖原生全屏灯箱/画板状态容器（同时支持高清图片与真矢量 SVG DOM 节点）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { reactive } from 'vue';

export interface LightboxPayload {
  /** 图片资源地址（用于 DocShot 截图与 DocDiagram SVG） */
  src?: string;
  /** 真实矢量 SVG 源码（用于 Mermaid 全屏矢量画板，非静态图片） */
  svgHtml?: string;
  alt: string;
  caption?: string;
  /** 是否在全屏舞台启用点阵浅色工程白板底（Draw.io 图适用） */
  lightCanvas?: boolean;
  /** 是否允许在新标签打开原始资源链接 */
  allowOpenInNewTab?: boolean;
}

export const lightboxState = reactive<{
  open: boolean;
  payload: LightboxPayload | null;
}>({
  open: false,
  payload: null,
});

export function openLightbox(payload: LightboxPayload): void {
  lightboxState.payload = payload;
  lightboxState.open = true;
}

export function closeLightbox(): void {
  lightboxState.open = false;
}
