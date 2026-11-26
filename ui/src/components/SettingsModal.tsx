import React, { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { X, SlidersHorizontal, ShieldCheck, Save, Trash2 } from 'lucide-react';
import { apiRequest } from '../api/client';
import { UsersPanel } from './UsersPanel';
import { RuntimeSettingsPanel } from './RuntimeSettingsPanel';
import { MaintenancePanel } from './MaintenancePanel';
import { DetectionTuningPanel } from './DetectionTuningPanel';
import { ChangePasswordPanel } from './ChangePasswordPanel';
import { PostmortemPanel } from './PostmortemPanel';
import { Tip } from './ui/Tip';
import { useEscape } from '../hooks/useEscape';
import { ErrorState, Skeleton } from './ui/States';
import { HELP } from '../lib/help';

interface Thresholds { errorRateThreshold: number; p99LatencyThresholdMs: number; windowSeconds: number; }
interface Policy {
  enabled: boolean; autoApprovedActions: string[]; requireApprovalActions: string[]; blockedActions: string[];
  protectedServices: string[]; maxMemoryLimitMb: number; maxMemoryIncreasePercent: number;
}

const DEFAULT_KEY = '__default__';
const field = 'w-24 bg-surface border border-border rounded px-2 py-1 text-xs text-white font-mono focus:border-primary focus:outline-hidden disabled:opacity-60';

const Row: React.FC<{
  name: string; value: Thresholds; canEdit: boolean; busy: boolean;
  onSave: (name: string, v: Thresholds) => void; onDelete?: (name: string) => void;
}> = ({ name, value, canEdit, busy, onSave, onDelete }) => {
  const [err, setErr] = useState(String(+(value.errorRateThreshold * 100).toFixed(2)));
  const [p99, setP99] = useState(String(value.p99LatencyThresholdMs));
  const [win, setWin] = useState(String(value.windowSeconds));
  return (
    <tr className="border-t border-border/60">
      <td className="py-1.5 pr-3 font-mono text-xs text-white">
        {name === DEFAULT_KEY ? <>default (all services)<Tip text={HELP.defaultRow} /></> : name}
      </td>
      <td className="pr-2"><input className={field} disabled={!canEdit} value={err} onChange={(e) => setErr(e.target.value)} /></td>
      <td className="pr-2"><input className={field} disabled={!canEdit} value={p99} onChange={(e) => setP99(e.target.value)} /></td>
      <td className="pr-2"><input className={field} disabled={!canEdit} value={win} onChange={(e) => setWin(e.target.value)} /></td>
      <td className="text-right whitespace-nowrap">
        {canEdit && (
          <button disabled={busy} className="p-1 text-emerald-400 hover:text-emerald-300 cursor-pointer" title="Save"
            onClick={() => onSave(name, { errorRateThreshold: Number(err) / 100, p99LatencyThresholdMs: Number(p99), windowSeconds: Math.round(Number(win)) })}>
            <Save className="w-3.5 h-3.5" />
          </button>
        )}
        {canEdit && onDelete && (
          <button disabled={busy} className="p-1 text-gray-500 hover:text-red-400 cursor-pointer" title="Remove override" onClick={() => onDelete(name)}>
            <Trash2 className="w-3.5 h-3.5" />
          </button>
        )}
      </td>
    </tr>
  );
};

const Chips: React.FC<{ title: string; items: string[]; tone: string; tip?: string }> = ({ title, items, tone, tip }) => (
  <div>
    <div className="text-[10px] uppercase text-gray-500 font-mono mb-1">{title}{tip && <Tip text={tip} />}</div>
    <div className="flex flex-wrap gap-1">
      {items.length === 0 ? <span className="text-[11px] text-gray-600">none</span>
        : items.map((i) => <span key={i} className={`text-[11px] font-mono px-1.5 py-0.5 rounded border ${tone}`}>{i}</span>)}
    </div>
  </div>
);

export const SettingsModal: React.FC<{ isOpen: boolean; onClose: () => void; isAdmin: boolean; canOperate?: boolean; services: string[] }> = ({
  isOpen, onClose, isAdmin, canOperate, services,
}) => {
  const qc = useQueryClient();
  const [newService, setNewService] = useState('');
  const [error, setError] = useState<string | null>(null);

  const thresholds = useQuery({ queryKey: ['thresholds'], queryFn: () => apiRequest<Record<string, Thresholds>>('/admin/thresholds'), enabled: isOpen });
  const policy = useQuery({ queryKey: ['policy'], queryFn: () => apiRequest<Policy>('/remediation/policy'), enabled: isOpen });
  const audit = useQuery({
    queryKey: ['audit'],
    queryFn: () => apiRequest<{ principal: string; action: string; result: string; timestamp: string }[]>('/admin/audit?limit=50'),
    enabled: isOpen && isAdmin,
  });

  const save = useMutation({
    mutationFn: ({ name, v }: { name: string; v: Thresholds }) =>
      apiRequest(`/admin/thresholds/${encodeURIComponent(name)}`, { method: 'PUT', body: JSON.stringify(v) }),
    onSuccess: () => { setError(null); setNewService(''); qc.invalidateQueries({ queryKey: ['thresholds'] }); },
    onError: (e: unknown) => setError(e instanceof Error ? e.message : 'Save failed'),
  });
  const remove = useMutation({
    mutationFn: (name: string) => apiRequest(`/admin/thresholds/${encodeURIComponent(name)}`, { method: 'DELETE' }),
    onSuccess: () => { setError(null); qc.invalidateQueries({ queryKey: ['thresholds'] }); },
    onError: (e: unknown) => setError(e instanceof Error ? e.message : 'Delete failed'),
  });

  useEscape(isOpen, onClose);
  if (!isOpen) return null;
  const data = thresholds.data ?? {};
  const rows = Object.entries(data).sort(([a], [b]) => (a === DEFAULT_KEY ? -1 : b === DEFAULT_KEY ? 1 : a.localeCompare(b)));
  const busy = save.isPending || remove.isPending;
  const p = policy.data;

  return (
    <div className="orion-fade fixed inset-0 z-50 bg-black/80 flex items-center justify-center p-4"
      onMouseDown={(e) => { if (e.target === e.currentTarget) onClose(); }}>
      <div className="orion-pop bg-surface border border-border rounded-xl shadow-2xl w-full max-w-3xl max-h-[90vh] overflow-hidden flex flex-col">
        <div className="px-6 py-4 border-b border-border flex items-center justify-between">
          <div className="flex items-center gap-3">
            <div className="p-2 rounded-lg bg-primary/10 border border-primary/20 text-primary"><SlidersHorizontal className="w-5 h-5" /></div>
            <div>
              <h2 className="text-base font-bold text-white">Settings</h2>
              <p className="text-xs text-gray-400">Alert thresholds apply within ~5 s. {isAdmin ? '' : 'Read-only: ask an admin to change them.'}</p>
            </div>
          </div>
          <button onClick={onClose} className="text-gray-400 hover:text-white cursor-pointer"><X className="w-5 h-5" /></button>
        </div>

        <div className="p-6 overflow-y-auto space-y-6">
          <section className="space-y-2">
            <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400">Anomaly thresholds</h3>
            {error && <p className="text-xs text-red-400 bg-red-950/30 border border-red-800/40 rounded px-3 py-2">{error}</p>}
            {thresholds.isLoading && <Skeleton rows={3} height="h-8" label="Loading thresholds" />}
            {thresholds.isError && <ErrorState message="Could not load the thresholds." onRetry={() => thresholds.refetch()} />}
            <table className="w-full text-left">
              <thead>
                <tr className="text-[10px] uppercase text-gray-500 font-mono">
                  <th className="pb-1">Service</th>
                  <th>Error rate %<Tip text={HELP.errorRate} /></th>
                  <th>p99 ms<Tip text={HELP.p99} /></th>
                  <th>Window s<Tip text={HELP.window} /></th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {rows.map(([name, v]) => (
                  <Row key={name + JSON.stringify(v)} name={name} value={v} canEdit={isAdmin} busy={busy}
                    onSave={(n, nv) => save.mutate({ name: n, v: nv })}
                    onDelete={name === DEFAULT_KEY ? undefined : (n) => remove.mutate(n)} />
                ))}
              </tbody>
            </table>
            {isAdmin && data[DEFAULT_KEY] && (
              <div className="flex gap-2 pt-2">
                <input list="orion-services" value={newService} onChange={(e) => setNewService(e.target.value)}
                  placeholder="Add an override for a service…"
                  className="flex-1 bg-background border border-border rounded px-3 py-1.5 text-xs text-white font-mono focus:border-primary focus:outline-hidden" />
                <datalist id="orion-services">{services.filter((s) => !data[s]).map((s) => <option key={s} value={s} />)}</datalist>
                <button disabled={busy || !newService.trim()} onClick={() => save.mutate({ name: newService.trim(), v: data[DEFAULT_KEY] })}
                  className="px-3 py-1.5 bg-primary text-white rounded text-xs font-bold disabled:opacity-50 cursor-pointer">Add</button>
              </div>
            )}
            <p className="text-[11px] text-gray-500">p99 is measured in latency buckets, so use a bucket boundary for exact alerts. A value above the largest bucket is rejected because it could never fire.</p>
          </section>

          {(canOperate || isAdmin) && <MaintenancePanel services={services} isAdmin={isAdmin} />}

          <PostmortemPanel />

          {isAdmin && <RuntimeSettingsPanel />}

          {isAdmin && <DetectionTuningPanel />}

          <ChangePasswordPanel />

          {isAdmin && <UsersPanel />}

          {isAdmin && (
            <section className="space-y-2">
              <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400">Recent audit log</h3>
              <div className="max-h-48 overflow-y-auto border border-border rounded">
                <table className="w-full text-left text-[11px] font-mono">
                  <tbody>
                    {(audit.data ?? []).map((a, i) => (
                      <tr key={i} className="border-t border-border/60 first:border-t-0">
                        <td className="px-2 py-1 text-gray-500 whitespace-nowrap">{new Date(a.timestamp).toLocaleString()}</td>
                        <td className="px-2 py-1 text-white">{a.principal}</td>
                        <td className="px-2 py-1 text-gray-300">{a.action}</td>
                        <td className={`px-2 py-1 ${a.result === 'SUCCESS' ? 'text-emerald-400' : 'text-red-400'}`}>{a.result.slice(0, 40)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
                {(audit.data ?? []).length === 0 && <p className="p-3 text-xs text-gray-500">No audited actions yet.</p>}
              </div>
            </section>
          )}

          <section className="space-y-3">
            <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400 flex items-center gap-1.5">
              <ShieldCheck className="w-3.5 h-3.5" /> Remediation policy (read-only)<Tip text={HELP.policy} />
            </h3>
            {p && (
              <div className="space-y-3">
                <p className={`text-xs ${p.enabled ? 'text-emerald-300' : 'text-amber-300'}`}>
                  {p.enabled ? 'Autonomous remediation is ON for auto-approved actions.' : 'Autonomous remediation is OFF: every action needs human approval.'}
                </p>
                <Chips title="Auto-approved" tip={HELP.autoApproved} items={p.autoApprovedActions} tone="border-emerald-700 text-emerald-300" />
                <Chips title="Needs approval" tip={HELP.needsApproval} items={p.requireApprovalActions} tone="border-amber-700 text-amber-300" />
                <Chips title="Blocked" tip={HELP.blocked} items={p.blockedActions} tone="border-red-700 text-red-300" />
                <Chips title="Protected services (always human)" tip={HELP.protectedServices} items={p.protectedServices} tone="border-border text-gray-300" />
                <p className="text-[11px] text-gray-500">Memory increases are capped at {p.maxMemoryIncreasePercent}% per step and {p.maxMemoryLimitMb} MB total. Admins can change these in the panel above.</p>
              </div>
            )}
          </section>
        </div>
      </div>
    </div>
  );
};
