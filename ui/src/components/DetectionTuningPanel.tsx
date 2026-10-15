import React, { useEffect, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { RotateCcw, Save } from 'lucide-react';
import { apiRequest } from '../api/client';
import { Tip } from './ui/Tip';

interface Tunable { field: string; label: string; help?: string; value: number; default: number; min: number; max: number; overridden: boolean; }

const input = 'w-28 bg-background border border-border rounded px-2 py-1 text-xs text-white font-mono focus:border-primary focus:outline-hidden';

export const DetectionTuningPanel: React.FC = () => {
  const qc = useQueryClient();
  const q = useQuery({ queryKey: ['runtime-detection'], queryFn: () => apiRequest<{ detection: Tunable[] }>('/admin/settings') });
  const rows = q.data?.detection ?? [];
  const [draft, setDraft] = useState<Record<string, string>>({});
  const [message, setMessage] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    setDraft(Object.fromEntries(rows.map((r) => [r.field, String(r.value)])));
  }, [q.data]);

  const changed = rows.filter((r) => draft[r.field] !== undefined && draft[r.field] !== String(r.value));

  const save = useMutation({
    mutationFn: (detection: Record<string, number | null>) =>
      apiRequest('/admin/settings', { method: 'PUT', body: JSON.stringify({ detection }) }),
    onSuccess: () => {
      setError(null);
      setMessage('Saved. Every replica applies it within a few seconds.');
      qc.invalidateQueries({ queryKey: ['runtime-detection'] });
    },
    onError: (e: unknown) => { setMessage(null); setError(e instanceof Error ? e.message : 'Save failed'); },
  });

  const submit = () => {
    const body: Record<string, number | null> = {};
    for (const r of changed) {
      const n = Number(draft[r.field]);
      if (!Number.isInteger(n) || n < r.min || n > r.max) {
        setError(`${r.label}: enter a whole number between ${r.min} and ${r.max}.`);
        return;
      }
      body[r.field] = n;
    }
    save.mutate(body);
  };

  if (rows.length === 0) return null;
  return (
    <section className="space-y-2">
      <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400">Detection tuning (live, no restart)</h3>
      {error && <p className="text-xs text-red-400 bg-red-950/30 border border-red-800/40 rounded px-3 py-2">{error}</p>}
      {message && <p className="text-xs text-emerald-300">{message}</p>}
      <table className="w-full text-left">
        <tbody>
          {rows.map((r) => (
            <tr key={r.field} className="border-t border-border/60">
              <td className="py-1.5 pr-3 text-xs text-gray-200">
                {r.label}{r.help && <Tip text={r.help} />}
                <span className="ml-2 text-[10px] text-gray-500 font-mono">default {r.default}{r.overridden ? ' (overridden)' : ''}</span>
              </td>
              <td className="pr-2">
                <input className={input} value={draft[r.field] ?? ''} onChange={(e) => setDraft((d) => ({ ...d, [r.field]: e.target.value }))} />
              </td>
              <td className="text-right">
                {r.overridden && (
                  <button className="p-1 text-gray-500 hover:text-white cursor-pointer" title="Back to the env default"
                    disabled={save.isPending} onClick={() => save.mutate({ [r.field]: null })}>
                    <RotateCcw className="w-3.5 h-3.5" />
                  </button>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      <button disabled={save.isPending || changed.length === 0} onClick={submit}
        className="px-3 py-1 bg-primary text-white rounded text-xs font-bold disabled:opacity-50 cursor-pointer flex items-center gap-1">
        <Save className="w-3.5 h-3.5" /> Save {changed.length > 0 ? `(${changed.length})` : ''}
      </button>
    </section>
  );
};
