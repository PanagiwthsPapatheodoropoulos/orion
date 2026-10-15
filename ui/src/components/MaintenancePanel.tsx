import React, { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { BellOff, Trash2 } from 'lucide-react';
import { apiRequest } from '../api/client';

interface Mute { service: string; secondsLeft: number; reason: string; }

const field = 'bg-background border border-border rounded px-2 py-1 text-xs text-white font-mono focus:border-primary focus:outline-hidden';

export const MaintenancePanel: React.FC<{ services: string[]; isAdmin: boolean }> = ({ services, isAdmin }) => {
  const qc = useQueryClient();
  const [service, setService] = useState('');
  const [minutes, setMinutes] = useState('60');
  const [reason, setReason] = useState('');
  const [error, setError] = useState<string | null>(null);

  const mutes = useQuery({ queryKey: ['mutes'], queryFn: () => apiRequest<Mute[]>('/mutes'), refetchInterval: 15_000 });
  const fail = (e: unknown) => setError(e instanceof Error ? e.message : 'Request failed');
  const done = () => { setError(null); qc.invalidateQueries({ queryKey: ['mutes'] }); };

  const add = useMutation({
    mutationFn: () => apiRequest('/mutes', {
      method: 'POST',
      body: JSON.stringify({ service: service.trim(), minutes: Number(minutes), reason: reason.trim() }),
    }),
    onSuccess: () => { setService(''); setReason(''); done(); },
    onError: fail,
  });
  const remove = useMutation({
    mutationFn: (s: string) => apiRequest(`/mutes?service=${encodeURIComponent(s)}`, { method: 'DELETE' }),
    onSuccess: done,
    onError: fail,
  });

  const list = mutes.data ?? [];
  return (
    <section className="space-y-2">
      <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400 flex items-center gap-1.5">
        <BellOff className="w-3.5 h-3.5" /> Maintenance windows
      </h3>
      <p className="text-[11px] text-gray-500">Anomaly alerts and webhook notifications for a muted service are silenced until the timer ends. Findings are still recorded.</p>
      {error && <p className="text-xs text-red-400 bg-red-950/30 border border-red-800/40 rounded px-3 py-2">{error}</p>}
      {list.length === 0 && <p className="text-xs text-gray-500">No active windows.</p>}
      {list.map((m) => (
        <div key={m.service} className="flex items-center justify-between gap-3 text-xs font-mono border border-border rounded px-3 py-1.5">
          <span className="text-white">{m.service === '*' ? 'ALL SERVICES' : m.service}</span>
          <span className="flex-1 text-gray-500 truncate">{m.reason}</span>
          <span className="text-amber-300 whitespace-nowrap">{Math.max(1, Math.ceil(m.secondsLeft / 60))} min left</span>
          <button className="p-1 text-gray-500 hover:text-red-400 cursor-pointer" title="End window now" onClick={() => remove.mutate(m.service)}>
            <Trash2 className="w-3.5 h-3.5" />
          </button>
        </div>
      ))}
      <div className="flex flex-wrap gap-2 pt-1">
        <input list="orion-mute-services" className={field} placeholder="service" value={service} onChange={(e) => setService(e.target.value)} />
        <datalist id="orion-mute-services">
          {(isAdmin ? ['*', ...services] : services).map((s) => <option key={s} value={s} />)}
        </datalist>
        <input className={`${field} w-20`} title="minutes (max 1440)" value={minutes} onChange={(e) => setMinutes(e.target.value)} />
        <input className={field} placeholder="reason (optional)" value={reason} onChange={(e) => setReason(e.target.value)} />
        <button disabled={add.isPending || !service.trim()} onClick={() => add.mutate()}
          className="px-3 py-1 bg-primary text-white rounded text-xs font-bold disabled:opacity-50 cursor-pointer">Mute</button>
      </div>
    </section>
  );
};
