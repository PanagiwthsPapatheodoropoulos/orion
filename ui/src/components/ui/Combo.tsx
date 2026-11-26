import React, { useEffect, useMemo, useRef, useState } from 'react';
import { ChevronDown } from 'lucide-react';

export interface ComboOption { value: string; hint?: string }

interface Props {
  value: string;
  onChange: (v: string) => void;
  options: ComboOption[];
  placeholder?: string;
  emptyText?: string;
}

/** Text input with a real dropdown of discovered values. Typing a custom value always works. */
export const Combo: React.FC<Props> = ({ value, onChange, options, placeholder, emptyText }) => {
  const [open, setOpen] = useState(false);
  const ref = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!open) return;
    const close = (e: MouseEvent) => { if (!ref.current?.contains(e.target as Node)) setOpen(false); };
    document.addEventListener('mousedown', close);
    return () => document.removeEventListener('mousedown', close);
  }, [open]);

  const shown = useMemo(() => {
    const q = value.trim().toLowerCase();
    if (!q || options.some((o) => o.value === value)) return options;   // a picked value still shows the whole list
    return options.filter((o) => o.value.toLowerCase().includes(q));
  }, [options, value]);

  return (
    <div ref={ref} className="relative">
      <input
        type="text"
        value={value}
        placeholder={placeholder}
        onChange={(e) => { onChange(e.target.value); setOpen(true); }}
        onFocus={() => setOpen(true)}
        onKeyDown={(e) => { if (e.key === 'Escape' && open) { e.stopPropagation(); setOpen(false); } }}
        className="w-full bg-surface border border-border rounded px-2.5 py-1.5 pr-7 text-xs text-white font-mono focus:border-primary focus:outline-hidden transition"
      />
      <button
        type="button" tabIndex={-1} aria-label="Show options"
        onClick={() => setOpen((o) => !o)}
        className="absolute right-1.5 top-1/2 -translate-y-1/2 text-gray-500 hover:text-white cursor-pointer"
      >
        <ChevronDown className={`w-3.5 h-3.5 transition-transform ${open ? 'rotate-180' : ''}`} />
      </button>
      {open && (
        <ul role="listbox" className="absolute z-20 mt-1 max-h-48 w-full overflow-y-auto rounded-md border border-border bg-black/95 shadow-xl backdrop-blur-sm">
          {shown.length === 0 ? (
            <li className="px-2.5 py-2 text-[11px] text-gray-500">{emptyText ?? 'Nothing discovered yet. Type a value.'}</li>
          ) : shown.map((o) => (
            <li
              key={`${o.value}|${o.hint ?? ''}`} role="option" aria-selected={o.value === value}
              onMouseDown={(e) => { e.preventDefault(); onChange(o.value); setOpen(false); }}
              className="flex items-center justify-between gap-2 px-2.5 py-1.5 text-xs font-mono text-gray-200 hover:bg-primary/20 cursor-pointer"
            >
              <span className="truncate">{o.value}</span>
              {o.hint && <span className="text-[10px] text-gray-500 shrink-0">{o.hint}</span>}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
};
