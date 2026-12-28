/**
 * AtengJob 品牌矢量徽标组件（双星漩涡 · Sync Vortex：双彗星闭环与脉冲星核），
 * 使用 useId() 隔离 SVG 渐变定义 ID，支持页面多实例零冲突高清渲染。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useId } from 'react';

export interface BrandMarkProps {
  className?: string;
}

export function BrandMark({ className = 'size-8' }: BrandMarkProps) {
  const uid = useId().replace(/:/g, '');
  const comet1Id = `vortex-c1-${uid}`;
  const comet2Id = `vortex-c2-${uid}`;
  const coreId = `vortex-core-${uid}`;

  return (
    <svg
      xmlns="http://www.w3.org/2000/svg"
      viewBox="0 0 128 128"
      fill="none"
      aria-hidden="true"
      className={className}
    >
      <defs>
        <linearGradient id={comet1Id} x1="20" y1="80" x2="110" y2="24" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#0d9488" />
          <stop offset="50%" stopColor="#2dd4bf" />
          <stop offset="100%" stopColor="#38bdf8" />
        </linearGradient>
        <linearGradient id={comet2Id} x1="20" y1="80" x2="110" y2="24" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#4f46e5" />
          <stop offset="55%" stopColor="#0ea5e9" />
          <stop offset="100%" stopColor="#22d3ee" />
        </linearGradient>
        <linearGradient id={coreId} x1="52" y1="52" x2="76" y2="76" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#fef08a" />
          <stop offset="55%" stopColor="#f59e0b" />
          <stop offset="100%" stopColor="#f97316" />
        </linearGradient>
      </defs>
      <path
        d="M 22 72 C 16 42, 38 16, 70 16 C 90 16, 106 27, 112 43 C 103 34, 88 29, 73 30 C 50 31.5, 34 48, 36 70 C 36.6 76.5, 33 82, 27.5 81.5 C 24 81, 22.8 76.5, 22 72 Z"
        fill={`url(#${comet1Id})`}
      />
      <path
        d="M 27 65 C 24 44, 42 23, 69 22 C 83 21.5, 95 26, 103 33 C 92 27.5, 81 26, 70 26.8 C 48 28.5, 33 45, 33 65 C 33 69, 27.6 69, 27 65 Z"
        fill="#ffffff"
        fillOpacity="0.24"
      />
      <g transform="rotate(180 64 64)">
        <path
          d="M 22 72 C 16 42, 38 16, 70 16 C 90 16, 106 27, 112 43 C 103 34, 88 29, 73 30 C 50 31.5, 34 48, 36 70 C 36.6 76.5, 33 82, 27.5 81.5 C 24 81, 22.8 76.5, 22 72 Z"
          fill={`url(#${comet2Id})`}
        />
        <path
          d="M 27 65 C 24 44, 42 23, 69 22 C 83 21.5, 95 26, 103 33 C 92 27.5, 81 26, 70 26.8 C 48 28.5, 33 45, 33 65 C 33 69, 27.6 69, 27 65 Z"
          fill="#ffffff"
          fillOpacity="0.2"
        />
      </g>
      <circle cx="29" cy="73" r="5" fill="#2dd4bf" />
      <circle cx="29" cy="73" r="2" fill="#ffffff" />
      <circle cx="99" cy="55" r="5" fill="#38bdf8" />
      <circle cx="99" cy="55" r="2" fill="#ffffff" />
      <path d="M 64 46 L 74 64 L 64 82 L 54 64 Z" fill={`url(#${coreId})`} />
      <path d="M 64 46 L 74 64 L 64 64 Z" fill="#ffffff" fillOpacity="0.35" />
    </svg>
  );
}
