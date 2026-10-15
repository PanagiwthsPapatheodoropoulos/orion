import React, { useId, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { HelpCircle } from 'lucide-react';

const W = 288;

export const Tip: React.FC<{ text: string }> = ({ text }) => {
  const ref = useRef<HTMLSpanElement>(null);
  const id = useId();
  const [pos, setPos] = useState<{ x: number; y: number; below: boolean } | null>(null);

  const show = () => {
    const r = ref.current?.getBoundingClientRect();
    if (!r) return;
    const x = Math.min(Math.max(8, r.left + r.width / 2 - W / 2), window.innerWidth - W - 8);
    const below = r.top < 120;
    setPos({ x, y: below ? r.bottom + 6 : r.top - 6, below });
  };

  return (
    <>
      <span
        ref={ref} tabIndex={0} role="img" aria-label={text} aria-describedby={pos ? id : undefined}
        onMouseEnter={show} onMouseLeave={() => setPos(null)} onFocus={show} onBlur={() => setPos(null)}
        className="inline-flex align-middle ml-1 text-gray-500 hover:text-primary focus:text-primary outline-hidden cursor-help"
      >
        <HelpCircle className="w-3 h-3" />
      </span>
      {pos && createPortal(
        <div
          id={id} role="tooltip"
          style={{ left: pos.x, top: pos.y, width: W, transform: pos.below ? undefined : 'translateY(-100%)' }}
          className="fixed z-[60] pointer-events-none rounded-md border border-border bg-black px-3 py-2 text-[11px] leading-snug text-gray-200 shadow-xl normal-case font-sans font-normal tracking-normal"
        >
          {text}
        </div>,
        document.body,
      )}
    </>
  );
};
