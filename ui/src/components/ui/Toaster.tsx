import React, { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { AlertTriangle, CheckCircle2, Info, X } from 'lucide-react';
import { useEscape } from '../../hooks/useEscape';

export type ToastKind = 'success' | 'error' | 'info';
interface ToastItem { id: number; kind: ToastKind; text: string }

export interface ConfirmOptions {
  title: string;
  message?: string;
  confirmLabel?: string;
  /** red confirm button; focus starts on Cancel */
  danger?: boolean;
}

interface UiApi {
  toast: (kind: ToastKind, text: string) => void;
  confirm: (o: ConfirmOptions) => Promise<boolean>;
}

const UiContext = createContext<UiApi | null>(null);

// without a provider (unit tests of one component) fall back to the browser
const FALLBACK: UiApi = { toast: () => {}, confirm: async (o) => window.confirm(o.title) };

export const useUi = (): UiApi => useContext(UiContext) ?? FALLBACK;

const LOOK: Record<ToastKind, { box: string; icon: React.ReactNode }> = {
  success: { box: 'border-emerald-700/60 bg-emerald-950/85 text-emerald-100', icon: <CheckCircle2 className="w-4 h-4 text-emerald-400" /> },
  error: { box: 'border-red-700/60 bg-red-950/85 text-red-100', icon: <AlertTriangle className="w-4 h-4 text-red-400" /> },
  info: { box: 'border-sky-700/60 bg-slate-900/90 text-sky-100', icon: <Info className="w-4 h-4 text-sky-400" /> },
};

export const UiProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const [toasts, setToasts] = useState<ToastItem[]>([]);
  const [dialog, setDialog] = useState<ConfirmOptions | null>(null);
  const nextId = useRef(1);
  const timers = useRef(new Map<number, ReturnType<typeof setTimeout>>());
  const resolver = useRef<((v: boolean) => void) | null>(null);

  const dismiss = useCallback((id: number) => {
    const t = timers.current.get(id);
    if (t) clearTimeout(t);
    timers.current.delete(id);
    setToasts((list) => list.filter((x) => x.id !== id));
  }, []);

  const toast = useCallback((kind: ToastKind, text: string) => {
    const id = nextId.current++;
    setToasts((list) => [...list.slice(-3), { id, kind, text }]);   // at most 4 on screen
    timers.current.set(id, setTimeout(() => dismiss(id), kind === 'error' ? 8000 : 4500));
  }, [dismiss]);

  const settle = useCallback((value: boolean) => {
    resolver.current?.(value);
    resolver.current = null;
    setDialog(null);
  }, []);

  const confirm = useCallback((o: ConfirmOptions) => new Promise<boolean>((resolve) => {
    resolver.current?.(false);   // a newer question replaces the old one
    resolver.current = resolve;
    setDialog(o);
  }), []);

  useEscape(!!dialog, () => settle(false));
  useEffect(() => () => { timers.current.forEach((t) => clearTimeout(t)); }, []);

  const api = useMemo(() => ({ toast, confirm }), [toast, confirm]);

  return (
    <UiContext.Provider value={api}>
      {children}

      <div aria-live="polite"
        className="pointer-events-none fixed bottom-4 right-4 z-[80] flex w-80 max-w-[calc(100vw-2rem)] flex-col gap-2">
        {toasts.map((t) => (
          <div key={t.id} role={t.kind === 'error' ? 'alert' : 'status'}
            className={`orion-slide-in pointer-events-auto flex items-start gap-2 rounded-lg border px-3 py-2.5 text-xs shadow-xl backdrop-blur-sm ${LOOK[t.kind].box}`}>
            <span className="mt-0.5 shrink-0">{LOOK[t.kind].icon}</span>
            <span className="flex-1 break-words">{t.text}</span>
            <button type="button" aria-label="Dismiss" onClick={() => dismiss(t.id)}
              className="shrink-0 opacity-60 hover:opacity-100 cursor-pointer"><X className="w-3.5 h-3.5" /></button>
          </div>
        ))}
      </div>

      {dialog && (
        <div className="orion-fade fixed inset-0 z-[70] flex items-center justify-center bg-black/70 p-4"
          onMouseDown={(e) => { if (e.target === e.currentTarget) settle(false); }}>
          <div role="alertdialog" aria-modal="true" aria-labelledby="orion-confirm-title"
            className="orion-pop w-full max-w-sm space-y-3 rounded-xl border border-border bg-surface p-5 shadow-2xl">
            <h2 id="orion-confirm-title" className="text-sm font-bold text-white">{dialog.title}</h2>
            {dialog.message && <p className="text-xs leading-relaxed text-gray-400">{dialog.message}</p>}
            <div className="flex justify-end gap-2 pt-1">
              <button type="button" autoFocus={dialog.danger} onClick={() => settle(false)}
                className="cursor-pointer rounded-lg border border-border px-3 py-1.5 text-xs text-gray-300 transition hover:text-white">Cancel</button>
              <button type="button" autoFocus={!dialog.danger} onClick={() => settle(true)}
                className={`cursor-pointer rounded-lg px-3 py-1.5 text-xs font-bold text-white transition active:scale-95 ${
                  dialog.danger ? 'bg-red-600 hover:bg-red-500' : 'bg-primary hover:bg-blue-500'}`}>
                {dialog.confirmLabel ?? 'Confirm'}
              </button>
            </div>
          </div>
        </div>
      )}
    </UiContext.Provider>
  );
};
