import React, { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { X, Copy, Check, Wrench, ClipboardList } from 'lucide-react';
import { apiRequest } from '../api/client';
import { Finding, FINDINGS_KEY, FixSuggestion, SEVERITY_STYLE, SourceContext, TYPE_META, buildFixBrief, statusLabel, timeAgo } from '../lib/findings';
import { IncidentTimeline } from './IncidentTimeline';
import { PatchPanel } from './PatchPanel';
import { TraceWaterfall } from './TraceWaterfall';
import { useEscape } from '../hooks/useEscape';
import { useUi } from './ui/Toaster';
import { copyText } from '../lib/clipboard';
import { useLive } from '../hooks/useLive';

interface Props {
  finding: Finding | null;
  onClose: () => void;
  canOperate: boolean;
  isAdmin: boolean;
}

const IN_FLIGHT = ['PROPOSED', 'APPROVED', 'AUTO_APPROVED', 'DISPATCHED'];

const CopyButton: React.FC<{ text: string; label?: string }> = ({ text, label }) => {
  const [done, setDone] = useState(false);
  const { toast } = useUi();
  return (
    <button
      type="button"
      onClick={async () => {
        if (await copyText(text)) {
          setDone(true);
          setTimeout(() => setDone(false), 1500);
        } else {
          toast('error', 'Copy is blocked by the browser.');
        }
      }}
      className="flex items-center gap-1 text-[10px] px-1.5 py-0.5 rounded border border-border bg-background text-gray-400 hover:text-white cursor-pointer"
    >
      {done ? <Check className="w-3 h-3 text-emerald-400" /> : <Copy className="w-3 h-3" />}
      {label}
    </button>
  );
};

const WAIT_PARTS: [string, string, string][] = [
  ['backendMs', 'Backend', 'bg-red-500'],
  ['networkMs', 'Network', 'bg-amber-500'],
  ['renderMs', 'UI render', 'bg-violet-500'],
  ['blockedMs', 'Main thread blocked', 'bg-pink-500'],
  ['idleMs', 'Other client time', 'bg-slate-500'],
];

const InteractionBreakdown: React.FC<{ ev: Record<string, unknown> }> = ({ ev }) => {
  const total = Math.max(1, Number(ev.durationMs) || 0);
  const parts = WAIT_PARTS.map(([k, label, cls]) => ({ label, cls, ms: Number(ev[k]) || 0 })).filter((p) => p.ms > 0);
  if (parts.length === 0) return null;
  return (
    <section className="space-y-1.5">
      <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400">What the user waited for ({Math.round(total)} ms)</h3>
      <div className="flex h-3 w-full overflow-hidden rounded bg-slate-900">
        {parts.map((p) => (
          <div key={p.label} className={p.cls} style={{ width: `${(p.ms / total) * 100}%` }} title={`${p.label}: ${Math.round(p.ms)} ms`} />
        ))}
      </div>
      <div className="flex flex-wrap gap-x-3 gap-y-1 text-[10px] font-mono text-gray-400">
        {parts.map((p) => (
          <span key={p.label}><span className={`mr-1 inline-block h-2 w-2 rounded-sm ${p.cls}`} />{p.label} {Math.round(p.ms)} ms</span>
        ))}
      </div>
    </section>
  );
};

export const FindingDrawer: React.FC<Props> = ({ finding, onClose, canOperate, isAdmin }) => {
  const qc = useQueryClient();
  const { connected } = useLive();
  const [fixMsg, setFixMsg] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [openTrace, setOpenTrace] = useState<string | null>(null);
  useEscape(!!finding, onClose);

  const detail = useQuery({
    queryKey: [...FINDINGS_KEY, 'detail', finding?.id],
    queryFn: () => apiRequest<Finding>(`/findings/${finding!.id}`),
    enabled: !!finding,
    refetchInterval: (q) => (!connected && IN_FLIGHT.includes(q.state.data?.fixActionState ?? '') ? 5_000 : false),   // REMEDIATION_EVENT pushes it while live
  });

  // same cache entry as PatchPanel: no extra request
  const src = useQuery({
    queryKey: ['finding-source', finding?.id],   // outside the 'findings' prefix: live finding events no longer re-walk the project
    queryFn: () => apiRequest<SourceContext>(`/findings/${finding!.id}/source`),
    enabled: !!finding,
    staleTime: 60_000,
  });

  const statusMut = useMutation({
    mutationFn: (status: string) =>
      apiRequest<Finding>(`/findings/${finding!.id}/status`, { method: 'POST', body: JSON.stringify({ status }) }),
    onSuccess: (_d, status) => {
      qc.invalidateQueries({ queryKey: FINDINGS_KEY });
      if (status === 'RESOLVED' || status === 'IGNORED') onClose();
    },
    onError: (e: unknown) => setError(e instanceof Error ? e.message : 'Status update failed'),
  });

  const fixMut = useMutation({
    mutationFn: (suggestionId: string) =>
      apiRequest<{ actionId: string; state: string; policyDecision: string; policyReasons: string; reused?: boolean }>(
        `/findings/${finding!.id}/fix/${suggestionId}`, { method: 'POST' }),
    onSuccess: (r) => {
      setError(null);
      setFixMsg(`${r.reused ? 'Already in flight' : 'Proposed'}: ${r.state}. ${r.policyReasons}`);
      qc.invalidateQueries({ queryKey: FINDINGS_KEY });
    },
    onError: (e: unknown) => setError(e instanceof Error ? e.message : 'Could not apply fix'),
  });

  if (!finding) return null;
  const f = detail.data ?? finding;
  const evidence = Object.entries(f.evidence ?? {}).filter(([, v]) => v !== null && v !== undefined && v !== '');

  return (
    <div className="orion-slide-in fixed right-0 top-0 h-full w-[34rem] max-w-full bg-surface border-l border-border p-6 shadow-2xl z-50 overflow-y-auto space-y-4">
      <div className="flex items-start justify-between gap-3">
        <div className="space-y-1">
          <div className="flex items-center gap-2">
            <span className={`text-[10px] font-bold px-1.5 py-0.5 rounded border ${SEVERITY_STYLE[f.severity]}`}>{f.severity}</span>
            <span className="text-[11px] text-gray-400 font-mono">{TYPE_META[f.type]?.label ?? f.type}</span>
            <span className="text-[11px] text-gray-600 font-mono">{statusLabel(f.status)}</span>
          </div>
          <h2 className="text-base font-bold text-white leading-snug">{f.title}</h2>
          <div className="text-[11px] text-gray-500 font-mono">{f.service} · {f.occurrences}× · first {timeAgo(f.firstSeen)} · last {timeAgo(f.lastSeen)}</div>
        </div>
        <button onClick={onClose} className="text-gray-400 hover:text-white cursor-pointer"><X className="w-5 h-5" /></button>
      </div>

      <p className="text-sm text-gray-300">{f.summary}</p>
      {f.status === 'AUTO_RESOLVED' && (
        <p className="text-[11px] text-sky-300 bg-sky-950/30 border border-sky-800/40 rounded px-3 py-2">
          This finding stopped appearing, so ORION moved it to Ignored. It returns to Open by itself if the problem comes back.
        </p>
      )}

      <div className="flex flex-wrap items-center gap-2">
        <CopyButton text={buildFixBrief(f, src.data)} label="Copy fix brief (paste into your editor / AI assistant)" />
        {canOperate && ['RESOLVED', 'AUTO_RESOLVED', 'IGNORED'].includes(f.status) && (
          <button onClick={() => statusMut.mutate('OPEN')} className="text-[11px] px-2 py-1 rounded bg-primary hover:bg-blue-600 text-white cursor-pointer">Re-open</button>
        )}
        {canOperate && !['RESOLVED', 'AUTO_RESOLVED', 'IGNORED'].includes(f.status) && f.status !== 'ACKNOWLEDGED' && (
          <button onClick={() => statusMut.mutate('ACKNOWLEDGED')} className="text-[11px] px-2 py-1 rounded border border-border text-gray-300 hover:text-white cursor-pointer">Acknowledge</button>
        )}
        {canOperate && !['RESOLVED', 'AUTO_RESOLVED', 'IGNORED'].includes(f.status) && (
          <>
            <button onClick={() => statusMut.mutate('RESOLVED')} className="text-[11px] px-2 py-1 rounded bg-emerald-700 hover:bg-emerald-600 text-white cursor-pointer">Mark resolved</button>
            <button onClick={() => statusMut.mutate('IGNORED')} className="text-[11px] px-2 py-1 rounded border border-border text-gray-400 hover:text-white cursor-pointer">Ignore</button>
          </>
        )}
      </div>
      {error && <p className="text-xs text-red-400">{error}</p>}

      {f.type === 'SLOW_INTERACTION' && <InteractionBreakdown ev={f.evidence ?? {}} />}

      {f.suggestions.length > 0 && (
        <section className="space-y-3">
          <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400 flex items-center gap-1.5">
            <Wrench className="w-3.5 h-3.5" /> Suggested fixes
          </h3>
          {f.suggestions.map((s: FixSuggestion) => (
            <div key={s.id} className="bg-background border border-border rounded-lg p-3 space-y-2">
              <div className="flex items-center justify-between gap-2">
                <span className="text-sm font-semibold text-white">{s.title}</span>
                <span className="text-[10px] font-mono text-gray-500">risk: {s.risk}</span>
              </div>
              <p className="text-xs text-gray-400">{s.rationale}</p>
              <ol className="list-decimal list-inside text-xs text-gray-300 space-y-0.5">
                {s.steps.map((st, i) => <li key={i}>{st}</li>)}
              </ol>
              {s.code && (
                <div className="space-y-1">
                  <div className="flex justify-end"><CopyButton text={s.code} label="Copy code" /></div>
                  <pre className="bg-black/70 border border-border rounded p-2 text-[11px] text-emerald-300 overflow-x-auto whitespace-pre-wrap">{s.code}</pre>
                </div>
              )}
              {s.automatable && canOperate && (
                <button
                  disabled={fixMut.isPending || IN_FLIGHT.includes(f.fixActionState ?? '')}
                  onClick={() => fixMut.mutate(s.id)}
                  className="w-full py-2 bg-primary hover:bg-blue-600 text-white text-xs font-semibold rounded-md disabled:opacity-50 cursor-pointer"
                >
                  {IN_FLIGHT.includes(f.fixActionState ?? '') ? `Fix in progress (${f.fixActionState})` : 'Send to Remediation Gate'}
                </button>
              )}
            </div>
          ))}
          {fixMsg && <p className="text-xs text-cyan-300">{fixMsg}</p>}
        </section>
      )}

      <PatchPanel key={f.id} finding={f} canOperate={canOperate} isAdmin={isAdmin} />

      {f.fixActionId && (
        <IncidentTimeline
          key={`${f.id}-${f.fixActionState}`}
          incidentId={`fnd-${f.id}`}
          canApprove={canOperate}
          onActionComplete={() => qc.invalidateQueries({ queryKey: FINDINGS_KEY })}
        />
      )}

      <section className="space-y-2">
        <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400 flex items-center gap-1.5">
          <ClipboardList className="w-3.5 h-3.5" /> Evidence
        </h3>
        {evidence.map(([k, v]) => {
          const text = typeof v === 'string' ? v : JSON.stringify(v, null, 2);
          const multi = text.includes('\n') || text.length > 90;
          return (
            <div key={k} className="text-xs">
              <div className="text-[10px] uppercase text-gray-500 font-mono">{k}</div>
              {multi
                ? <pre className="bg-black/60 border border-border rounded p-2 text-[11px] text-gray-300 overflow-x-auto whitespace-pre-wrap">{text}</pre>
                : <div className="text-gray-200 font-mono break-all">{text}</div>}
            </div>
          );
        })}
        {f.sampleTraceIds.length > 0 && (
          <div className="text-xs space-y-1">
            <div className="text-[10px] uppercase text-gray-500 font-mono">sample traces</div>
            {f.sampleTraceIds.map((t) => (
              <div key={t} className="space-y-1">
                <div className="flex items-center gap-2 font-mono text-gray-300 break-all">
                  {t}<CopyButton text={t} />
                  <button type="button" onClick={() => setOpenTrace(openTrace === t ? null : t)}
                    className="text-[10px] px-1.5 py-0.5 rounded border border-primary/50 text-primary cursor-pointer">
                    {openTrace === t ? 'Hide waterfall' : 'Waterfall'}
                  </button>
                </div>
                {openTrace === t && <TraceWaterfall traceId={t} />}
              </div>
            ))}
          </div>
        )}
      </section>
    </div>
  );
};
