import React from 'react';

const TONES = {
  neutral: 'border-border text-gray-200 hover:border-gray-400 hover:bg-white/5',
  blue: 'border-blue-500/40 text-blue-300 bg-blue-500/10 hover:border-blue-400 hover:bg-blue-500/20',
  emerald: 'border-emerald-500/40 text-emerald-300 bg-emerald-500/10 hover:border-emerald-400 hover:bg-emerald-500/20',
  primary: 'border-primary/40 text-primary bg-primary/10 hover:border-primary hover:bg-primary/20',
} as const;

interface Props {
  icon: React.ReactNode;
  label: string;
  onClick: () => void;
  title?: string;
  tone?: keyof typeof TONES;
}

export const HeaderButton: React.FC<Props> = ({ icon, label, onClick, title, tone = 'neutral' }) => (
  <button
    type="button"
    onClick={onClick}
    title={title ?? label}
    aria-label={label}
    className={`orion-glow flex items-center gap-1.5 rounded-lg border px-2.5 xl:px-3 py-1.5 text-xs font-bold transition-all duration-150 active:scale-95 cursor-pointer ${TONES[tone]}`}
  >
    {icon}
    <span className="hidden xl:inline">{label}</span>
  </button>
);
