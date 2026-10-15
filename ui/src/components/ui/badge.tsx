// src/components/ui/badge.tsx
import React from 'react';

export const Badge: React.FC<{ variant?: "success" | "danger" | "warning"; children: React.ReactNode }> = ({
  variant = "success",
  children
}) => {
  const colors = {
    success: "bg-emerald-950 text-emerald-400 border-emerald-800",
    danger: "bg-rose-950 text-rose-400 border-rose-800",
    warning: "bg-amber-950 text-amber-400 border-amber-800"
  };

  return (
    <span className={`px-2 py-0.5 border text-xs font-semibold rounded-full ${colors[variant]}`}>
      {children}
    </span>
  );
};
