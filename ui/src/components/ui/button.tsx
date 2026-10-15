// src/components/ui/button.tsx
import React from 'react';
import { clsx } from 'clsx';
import { twMerge } from 'tailwind-merge';

interface ButtonProps extends React.ButtonHTMLAttributes<HTMLButtonElement> {
  variant?: 'primary' | 'ghost' | 'danger';
}

export const Button: React.FC<ButtonProps> = ({ className, variant = 'primary', children, ...props }) => {
  const variants = {
    primary: 'bg-primary hover:bg-blue-600 text-white',
    ghost: 'bg-transparent hover:bg-surface text-gray-300 border border-border',
    danger: 'bg-danger hover:bg-red-600 text-white',
  };
  return (
    <button
      className={twMerge(clsx('px-4 py-2 rounded-md font-semibold text-sm transition', variants[variant], className))}
      {...props}
    >
      {children}
    </button>
  );
};
