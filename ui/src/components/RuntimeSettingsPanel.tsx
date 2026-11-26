import React, { useEffect, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Save } from 'lucide-react';
import { apiRequest } from '../api/client';
import { Tip } from './ui/Tip';
import { HELP } from '../lib/help';

interface RuntimeSettings {
  policy: { enabled: boolean; protectedServices: string[]; maxMemoryLimitMb: number; maxMemoryIncreasePercent: number; maxAutoPerHour: number };
  notify: { webhookConfigured: boolean; webhookHost: string; minSeverity: string };
}

const SEVERITIES = ['LOW', 'MEDIUM', 'HIGH', 'CRITICAL'];
const field = 'bg-background border border-border rounded px-2 py-1 text-xs text-white font-mono focus:border-primary focus:outline-hidden';
const btn = 'px-3 py-1 rounded text-xs font-bold disabled:opacity-50 cursor-pointer';

export const RuntimeSettingsPanel: React.FC = () => {
  const qc = useQueryClient();
  const settings = useQuery({ queryKey: ['runtime-settings'], queryFn: () => apiRequest<RuntimeSettings>('/admin/settings') });
  const d = settings.data;

  const [enabled, setEnabled] = useState(false);
  const [protectedServices, setProtectedServices] = useState('');
  const [maxMb, setMaxMb] = useState('');
  const [maxPct, setMaxPct] = useState('');
  const [maxAuto, setMaxAuto] = useState('');
  const [minSeverity, setMinSeverity] = useState('HIGH');
  const [webhook, setWebhook] = useState('');
  const [message, setMessage] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!d) return;
    setEnabled(d.policy.enabled);
    setProtectedServices(d.policy.protectedServices.join(', '));
    setMaxMb(String(d.policy.maxMemoryLimitMb));
    setMaxPct(String(d.policy.maxMemoryIncreasePercent));
    setMaxAuto(String(d.policy.maxAutoPerHour));
    setMinSeverity(d.notify.minSeverity);
  }, [d]);

  /** webhookUrl: undefined = leave as is, '' = disable, null = back to the env default, text = set. */
  const save = useMutation({
    mutationFn: (webhookUrl: string | null | undefined) => apiRequest<RuntimeSettings>('/admin/settings', {
      method: 'PUT',
      body: JSON.stringify({
        policy: {
          enabled,
          protectedServices: protectedServices.split(',').map((s) => s.trim()).filter(Boolean),
          maxMemoryLimitMb: Number(maxMb),
          maxMemoryIncreasePercent: Number(maxPct),
          maxAutoPerHour: Number(maxAuto),
        },
        notify: { minSeverity, ...(webhookUrl !== undefined ? { webhookUrl } : {}) },
      }),
    }),
    onSuccess: () => {
      setError(null);
      setWebhook('');
      setMessage('Saved. Every replica picks it up within a few seconds.');
      qc.invalidateQueries({ queryKey: ['runtime-settings'] });
      qc.invalidateQueries({ queryKey: ['policy'] });
    },
    onError: (e: unknown) => { setMessage(null); setError(e instanceof Error ? e.message : 'Save failed'); },
  });

  const testHook = useMutation({
    mutationFn: () => apiRequest('/admin/settings/notify/test', { method: 'POST' }),
    onSuccess: () => { setError(null); setMessage('Test notification sent.'); },
    onError: (e: unknown) => { setMessage(null); setError(e instanceof Error ? e.message : 'Test failed'); },
  });

  const submit = (webhookUrl?: string | null) => {
    if (!Number.isInteger(Number(maxMb)) || !Number.isInteger(Number(maxPct)) || !Number.isInteger(Number(maxAuto))) {
      setError('Memory values must be whole numbers.');
      return;
    }
    save.mutate(webhookUrl);
  };

  return (
    <section className="space-y-3">
      <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400">Remediation policy and notifications (live, no restart)</h3>
      {error && <p className="text-xs text-red-400 bg-red-950/30 border border-red-800/40 rounded px-3 py-2">{error}</p>}
      {message && <p className="text-xs text-emerald-300">{message}</p>}

      <div className="flex items-center">
        <label className="flex items-center gap-2 text-xs text-gray-200">
          <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} />
          Autonomous remediation: auto-approved actions run without a human
        </label>
        <Tip text={HELP.autonomous} />
      </div>
      {enabled && !protectedServices.trim() && (
        <p className="orion-rise text-[11px] text-amber-300 bg-amber-950/30 border border-amber-800/40 rounded px-3 py-2">
          Autonomous mode is on and no service is protected, so every auto-approved action can run on any service without a human. Add your critical services below.
        </p>
      )}

      <div className="grid grid-cols-2 gap-3">
        <label className="block text-[11px] text-gray-400 space-y-1">
          Max memory limit (MB)<Tip text={HELP.maxMemory} />
          <input className={`${field} w-full`} value={maxMb} onChange={(e) => setMaxMb(e.target.value)} />
        </label>
        <label className="block text-[11px] text-gray-400 space-y-1">
          Max increase per step (%)<Tip text={HELP.maxIncrease} />
          <input className={`${field} w-full`} value={maxPct} onChange={(e) => setMaxPct(e.target.value)} />
        </label>
        <label className="block text-[11px] text-gray-400 space-y-1">
          Max auto-remediations per hour (0 = unlimited)<Tip text={HELP.maxAuto} />
          <input className={`${field} w-full`} value={maxAuto} onChange={(e) => setMaxAuto(e.target.value)} />
        </label>
      </div>

      <label className="block text-[11px] text-gray-400 space-y-1">
        Protected services (comma separated, always need a human)<Tip text={HELP.protectedServices} />
        <input className={`${field} w-full`} value={protectedServices} onChange={(e) => setProtectedServices(e.target.value)} />
      </label>

      <div className="grid grid-cols-2 gap-3">
        <label className="block text-[11px] text-gray-400 space-y-1">
          Notify from severity<Tip text={HELP.minSeverity} />
          <select className={`${field} w-full`} value={minSeverity} onChange={(e) => setMinSeverity(e.target.value)}>
            {SEVERITIES.map((s) => <option key={s} value={s}>{s}</option>)}
          </select>
        </label>
        <label className="block text-[11px] text-gray-400 space-y-1">
          Webhook URL<Tip text={HELP.webhook} /> {d?.notify.webhookConfigured ? `(active: ${d.notify.webhookHost})` : '(none set)'}
          <input className={`${field} w-full`} autoComplete="off" placeholder="Leave empty to keep the current one"
            value={webhook} onChange={(e) => setWebhook(e.target.value)} />
        </label>
      </div>

      <div className="flex flex-wrap gap-2">
        <button disabled={save.isPending} onClick={() => submit(webhook.trim() ? webhook.trim() : undefined)}
          className={`${btn} bg-primary text-white flex items-center gap-1`}><Save className="w-3.5 h-3.5" /> Save</button>
        <button disabled={save.isPending} onClick={() => submit('')} className={`${btn} border border-border text-gray-300`}>Disable webhook</button>
        <button disabled={save.isPending} onClick={() => submit(null)} className={`${btn} border border-border text-gray-300`}>Reset webhook to env default</button>
        <button disabled={testHook.isPending || !d?.notify.webhookConfigured} onClick={() => testHook.mutate()} className={`${btn} border border-border text-gray-300`}>Send test notification</button>
      </div>
      <p className="text-[11px] text-gray-500">Hard blocks (for example DELETE_VOLUME) and the action lists stay environment-only on purpose.</p>
    </section>
  );
};
