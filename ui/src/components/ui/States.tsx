import React from 'react';
import { AlertTriangle } from 'lucide-react';

export const Skeleton: React.FC<{ rows?: number; height?: string; label?: string }> = ({
  rows = 3, height = 'h-14', label = 'Loading',
}) => (
  <div className="space-y-2" role="status" aria-label={label}>
    {Array.from({ length: rows }, (_, i) => <div key={i} className={`orion-skeleton ${height}`} />)}
  </div>
);

export const EmptyState: React.FC<{
  icon?: React.ReactNode; title: string; hint?: string; action?: { label: string; onClick: () => void };
}> = ({ icon, title, hint, action }) => (
  <div className="orion-fade space-y-1.5 rounded-xl border border-dashed border-border p-5 text-center text-xs text-gray-400">
    {icon && <div className="flex justify-center">{icon}</div>}
    <p className="font-semibold text-gray-300">{title}</p>
    {hint && <p className="text-[10px] text-gray-500">{hint}</p>}
    {action && (
      <button type="button" onClick={action.onClick} className="mt-1 cursor-pointer text-[11px] text-primary hover:underline">
        {action.label}
      </button>
    )}
  </div>
);

export const ErrorState: React.FC<{ message: string; onRetry?: () => void }> = ({ message, onRetry }) => (
  <div role="alert" className="orion-fade flex items-start gap-2 rounded-lg border border-red-800/50 bg-red-950/30 p-3 text-xs text-red-300">
    <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" />
    <div className="flex-1 space-y-1">
      <p>{message}</p>
      {onRetry && (
        <button type="button" onClick={onRetry} className="cursor-pointer text-[11px] text-red-200 underline hover:text-white">Try again</button>
      )}
    </div>
  </div>
);
