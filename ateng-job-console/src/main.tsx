/**
 * React 19 控制台渲染入口。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import './index.css';
import { App } from './App';

const rootEl = document.getElementById('root');
if (!rootEl) {
  throw new Error('缺少 #root 挂载节点');
}

createRoot(rootEl).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
