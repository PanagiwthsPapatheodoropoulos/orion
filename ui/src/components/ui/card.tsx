// src/components/ui/card.tsx
import React from 'react';
import { clsx } from 'clsx';
import { twMerge } from 'tailwind-merge';

export const Card: React.FC<React.HTMLAttributes<HTMLDivElement>> = ({ className, children, ...props }) => {
  return (
    <div className={twMerge(clsx("bg-surface border border-border rounded-lg p-4", className))} {...props}>
      {children}
    </div>
  );
};
