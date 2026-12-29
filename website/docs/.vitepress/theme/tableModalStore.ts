/**
 * VitePress 零依赖宽屏表格弹窗状态容器，承载溢出宽表的克隆节点、章节标题与行列统计。
 *
 * @author Ateng
 * @since 2026-12-29
 */
import { reactive, markRaw } from 'vue';

export interface TableModalPayload {
  /** 从文档提取的所属章节标题 */
  title: string;
  /** 列数与数据行数统计，用于弹窗顶栏徽章展示 */
  cols: number;
  rows: number;
  /** 是否在宽屏弹窗中启用桌面端粘性首列（通常列数 >= 3 且首列为标识列时开启） */
  stickyFirst: boolean;
  /** 已克隆且剥离重复 ID 的只读表格节点 */
  tableEl: HTMLTableElement;
}

export const tableModalState = reactive<{
  open: boolean;
  payload: TableModalPayload | null;
}>({
  open: false,
  payload: null,
});

/**
 * 打开宽屏表格预览弹窗。
 *
 * @param payload 目标表格元数据与克隆节点
 */
export function openTableModal(payload: TableModalPayload): void {
  tableModalState.payload = {
    ...payload,
    tableEl: markRaw(payload.tableEl),
  };
  tableModalState.open = true;
}

/**
 * 关闭宽屏表格预览弹窗。
 */
export function closeTableModal(): void {
  tableModalState.open = false;
}
