import React from 'react';

interface Props {
  icon?: React.ReactNode;
  label: string;
  onClick: () => void;
  title?: string;
  tone?: 'neutral' | 'blue' | 'emerald' | 'primary';
  badge?: number;
}

export const HeaderButton: React.FC<Props> = ({ icon, label, onClick, title, badge }) => (
  <button
    type="button"
    onClick={onClick}
    title={title ?? label}
    aria-label={badge !== undefined ? `${label} (${badge})` : label}
    className="flex items-center gap-1.5 rounded-md border border-transparent px-2.5 py-1.5 text-xs font-medium text-slate-300 transition-colors hover:border-slate-700 hover:bg-slate-800/80 hover:text-slate-100 cursor-pointer whitespace-nowrap"
  >
    {icon && <span className="text-slate-400" aria-hidden="true">{icon}</span>}
    <span>{label}</span>
    {badge !== undefined && (
      <span className="rounded bg-slate-800 px-1.5 py-0.5 font-mono text-[10px] text-slate-300">
        {badge}
      </span>
    )}
  </button>
);
