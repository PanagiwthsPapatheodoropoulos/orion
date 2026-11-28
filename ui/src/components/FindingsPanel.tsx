import React, { useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Check, CheckCircle2 } from 'lucide-react';
import { apiRequest } from '../api/client';
import { Finding, FindingView, FINDINGS_KEY, RUNTIME_TYPES, SEVERITY_ACCENT, SEVERITY_STYLE, TYPE_META, VIEWS, fetchFindings, statusLabel, timeAgo } from '../lib/findings';
import { useLive } from '../hooks/useLive';
import { inScope } from '../lib/scope';
import { useUi } from './ui/Toaster';
import { copyText, downloadText } from '../lib/clipboard';

type Filter = 'all' | 'performance' | 'silent' | 'infra' | 'deps' | 'frontend';

const FILTERS: { id: Filter; label: string }[] = [
  { id: 'all', label: 'All' },
  { id: 'performance', label: 'Perf' },
  { id: 'silent', label: 'Bugs' },
  { id: 'infra', label: 'Infra' },
  { id: 'deps', label: 'Deps' },
  { id: 'frontend', label: 'UI' },
];

const SEVERITIES = ['CRITICAL', 'HIGH', 'MEDIUM', 'LOW'] as const;

interface Props {
  enabled: boolean;
  scope: string[] | null;
  prefixMatch?: boolean;
  /** service the sidebar is focused on (set by clicking a graph node) */
  focusLabel?: string | null;
  /** open findings of the whole project, shown in the empty state so the focus is never a dead end */
  totalInProject?: number;
  canOperate?: boolean;
  onShowAll?: () => void;
  onSelect: (f: Finding) => void;
}

export const FindingsPanel: React.FC<Props> = ({ enabled, scope, prefixMatch, focusLabel, totalInProject = 0, canOperate, onShowAll, onSelect }) => {
  const [filter, setFilter] = useState<Filter>('all');
  const [view, setView] = useState<FindingView>('open');
  const [query, setQuery] = useState('');
  const [copied, setCopied] = useState(false);
  const [copiedAll, setCopiedAll] = useState(false);
  const [copyingAll, setCopyingAll] = useState(false);
  const { toast, confirm } = useUi();
  const qc = useQueryClient();
  const { connected } = useLive();
  const { data = [], isLoading, isError } = useQuery({
    queryKey: [...FINDINGS_KEY, view],
    queryFn: () => fetchFindings(view),
    enabled,
    refetchInterval: connected ? false : 30_000,   // pushed by the server while the socket is live
  });

  const scoped = useMemo(
    () => data.filter((f) => inScope(f.service, scope, !!prefixMatch)),
    [data, scope, prefixMatch]);

  const tabCounts = useMemo(() => {
    const c: Record<Filter, { total: number; urgent: number }> = {
      all: { total: 0, urgent: 0 }, performance: { total: 0, urgent: 0 },
      silent: { total: 0, urgent: 0 }, infra: { total: 0, urgent: 0 },
      deps: { total: 0, urgent: 0 }, frontend: { total: 0, urgent: 0 },
    };
    for (const f of scoped) {
      const cat = (TYPE_META[f.type]?.category ?? 'silent') as Filter;
      const urgent = f.severity === 'CRITICAL' || f.severity === 'HIGH' ? 1 : 0;
      c.all.total++; c.all.urgent += urgent;
      c[cat].total++; c[cat].urgent += urgent;
    }
    return c;
  }, [scoped]);

  const visible = useMemo(() => {
    const q = query.trim().toLowerCase();
    return scoped.filter((f) => {
      if (filter !== 'all' && TYPE_META[f.type]?.category !== filter) return false;
      return !q || `${f.title} ${f.service} ${TYPE_META[f.type]?.label ?? f.type}`.toLowerCase().includes(q);
    });
  }, [scoped, filter, query]);

  const counts = useMemo(() => {
    const c: Record<string, number> = { CRITICAL: 0, HIGH: 0, MEDIUM: 0, LOW: 0 };
    visible.forEach((f) => { c[f.severity] = (c[f.severity] ?? 0) + 1; });
    return c;
  }, [visible]);

  const wastedSeconds = useMemo(
    () => Math.round(visible.reduce((sum, f) => sum + f.totalImpactMs, 0) / 1000),
    [visible],
  );

  const runtimeIds = useMemo(
    () => visible.filter((f) => f.source === 'INFRA' && RUNTIME_TYPES.includes(f.type)).map((f) => f.id),
    [visible],
  );

  const startFresh = async () => {
    if (!(await confirm({
      title: `Close ${runtimeIds.length} container finding${runtimeIds.length === 1 ? '' : 's'}?`,
      message: 'They move to Ignored (as "auto-ignored"). A problem that still exists is raised again by the next scan, so nothing real is hidden.',
      confirmLabel: 'Close them',
    }))) return;
    try {
      const r = await apiRequest<{ closed: number }>('/findings/reset-runtime', { method: 'POST', body: JSON.stringify({ ids: runtimeIds }) });
      toast('success', `${r.closed} finding(s) moved to Ignored`);
      qc.invalidateQueries({ queryKey: FINDINGS_KEY });
    } catch (e) {
      toast('error', e instanceof Error ? e.message : 'Could not close the findings');
    }
  };

  const copyReport = async () => {
    try {
      const r = await apiRequest<{ markdown: string }>('/findings/report?limit=25');
      if (await copyText(r.markdown)) {
        setCopied(true);
        setTimeout(() => setCopied(false), 2000);
      } else {
        toast('error', 'Copy is blocked by the browser.');
      }
    } catch (e) {
      toast('error', e instanceof Error ? e.message : 'Could not build the report');
    }
  };

  /** Everything (findings, incidents, topology, thresholds, dependency vulnerabilities) as one markdown for an AI assistant. */
  const copyAll = async () => {
    setCopyingAll(true);
    try {
      const q = new URLSearchParams({ prefix: String(!!prefixMatch) });
      if (scope && scope.length > 0) q.set('services', scope.join(','));
      const r = await apiRequest<{ markdown: string; findings: number; truncated: boolean }>(`/findings/report/full?${q}`);
      const kb = Math.round(r.markdown.length / 1000);
      if (await copyText(r.markdown)) {
        setCopiedAll(true);
        setTimeout(() => setCopiedAll(false), 2500);
        toast('success', `Copied ${r.findings} finding(s), ${kb} KB${r.truncated ? ' (cut at the size limit)' : ''}. Paste it into your AI assistant.`);
      } else {
        downloadText('orion-full-report.md', r.markdown);
        toast('info', `The browser blocked the clipboard, so the report (${kb} KB) was downloaded instead.`);
      }
    } catch (e) {
      toast('error', e instanceof Error ? e.message : 'Could not build the full report');
    } finally {
      setCopyingAll(false);
    }
  };

  return (
    <div className="space-y-3">
      <div className="flex gap-1 text-[11px] font-medium">
        {VIEWS.map((v) => (
          <button key={v.id} type="button" onClick={() => setView(v.id)}
            className={`px-2.5 py-1 rounded-md transition-colors cursor-pointer ${
              view === v.id
                ? 'bg-slate-800 text-slate-100 border border-slate-700'
                : 'border border-transparent text-slate-400 hover:text-slate-100 hover:bg-slate-800/50'
            }`}>
            {v.label}
          </button>
        ))}
      </div>
      {view === 'ignored' && (
        <p className="text-[10px] text-gray-500">Findings you ignored, plus findings that stopped appearing for a while (marked "auto-ignored"). An auto-ignored finding returns to Open by itself if the problem comes back. Everything is kept until the retention period ends.</p>
      )}
      {view === 'resolved' && (
        <p className="text-[10px] text-gray-500">Findings you marked as resolved. They reopen if the problem returns.</p>
      )}

      <div role="tablist" aria-label="Finding categories" className="grid grid-cols-6 border-b border-border">
        {FILTERS.map((x) => {
          const c = tabCounts[x.id];
          const active = filter === x.id;
          return (
            <button
              key={x.id} type="button" role="tab" aria-selected={active} onClick={() => setFilter(x.id)}
              className={`flex flex-col items-center gap-0.5 py-1.5 text-[11px] font-medium border-b-2 -mb-px transition-colors cursor-pointer ${
                active ? 'border-blue-400 text-slate-100' : 'border-transparent text-slate-400 hover:text-slate-200'}`}
            >
              <span>{x.label}</span>
              <span className="flex items-center gap-1 font-mono text-[10px]">
                <span>{c.total}</span>
                {c.urgent > 0 && <span className="h-1.5 w-1.5 rounded-full bg-red-500" title={`${c.urgent} high/critical`} aria-hidden="true" />}
              </span>
            </button>
          );
        })}
      </div>

      <div className="flex gap-1.5">
        <input
          value={query}
          onChange={(e) => setQuery(e.target.value)}
          placeholder="Filter findings…"
          aria-label="Filter findings"
          className="flex-1 min-w-0 bg-background border border-slate-700 rounded-md px-2.5 py-1 text-[11px] text-slate-100 placeholder:text-slate-500 focus:border-blue-400 focus:outline-hidden"
        />
        <button
          type="button"
          onClick={copyReport}
          disabled={data.length === 0}
          title="Copy a markdown report with every open finding and its fixes (paste it into your editor or an AI assistant)"
          className="flex items-center gap-1 text-[11px] px-2.5 py-1 rounded-md border border-slate-700 bg-background text-slate-300 hover:text-white hover:border-slate-600 disabled:opacity-40 cursor-pointer whitespace-nowrap"
        >
          {copied && <Check className="w-3 h-3 text-emerald-400" aria-hidden="true" />}
          {copied ? 'Copied' : 'Report'}
        </button>
        <button
          type="button"
          onClick={copyAll}
          disabled={copyingAll}
          title="Copy EVERYTHING for an AI assistant: all findings with evidence and fixes, incidents, topology, thresholds and vulnerable dependencies"
          className="flex items-center gap-1 text-[11px] px-2.5 py-1 rounded-md border border-slate-700 bg-background text-slate-200 hover:text-white hover:border-slate-500 disabled:opacity-40 cursor-pointer whitespace-nowrap"
        >
          {copiedAll && <Check className="w-3 h-3 text-emerald-400" aria-hidden="true" />}
          {copyingAll ? 'Building…' : copiedAll ? 'Copied' : 'Copy for AI'}
        </button>
      </div>

      {canOperate && view === 'open' && runtimeIds.length > 0 && (
        <button type="button" onClick={startFresh}
          title="Close the container findings (crash loops, log errors, memory...) left over from an earlier session. A problem that still exists is raised again by the next scan."
          className="w-full text-[11px] py-1 rounded border border-border text-gray-300 hover:text-white cursor-pointer">
          Start fresh: close {runtimeIds.length} container finding{runtimeIds.length === 1 ? '' : 's'}
        </button>
      )}

      {visible.length > 0 && (
        <div className="flex flex-wrap items-center gap-1.5 text-[10px] font-mono">
          {SEVERITIES.filter((s) => counts[s] > 0).map((s) => (
            <span key={s} className={`px-1.5 py-0.5 rounded border ${SEVERITY_STYLE[s]}`}>{counts[s]} {s}</span>
          ))}
          {wastedSeconds > 0 && <span className="text-gray-500 ml-auto">{wastedSeconds}s lost to these issues</span>}
        </div>
      )}

      {isLoading && (
        <div className="space-y-2" aria-label="Loading findings">
          {[0, 1, 2].map((i) => <div key={i} className="orion-skeleton h-16" />)}
        </div>
      )}
      {isError && <div className="text-xs text-red-400">Could not load findings.</div>}

      {!isLoading && !isError && visible.length === 0 && (
        <div className="p-4 border border-dashed border-border rounded-lg text-center text-xs text-gray-400 space-y-1">
          <CheckCircle2 className="w-5 h-5 text-emerald-400 mx-auto" />
          <p className="font-semibold text-gray-300">
            {view !== 'open' ? 'Nothing here yet.' : focusLabel ? `No open findings for ${focusLabel}.` : 'No open findings.'}
          </p>
          {focusLabel && totalInProject > 0 ? (
            <button type="button" onClick={onShowAll} className="text-[11px] text-primary hover:underline cursor-pointer">
              Show all {totalInProject} finding{totalInProject === 1 ? '' : 's'} in this project
            </button>
          ) : (
            <p className="text-[10px] text-gray-500">Connect an app, send some traffic, and findings appear within ~20 seconds.</p>
          )}
        </div>
      )}

      {visible.map((f, i) => (
        <button
          key={f.id}
          type="button"
          onClick={() => onSelect(f)}
          style={{ animationDelay: `${Math.min(i, 10) * 25}ms` }}
          className={`orion-rise orion-lift w-full text-left p-3 bg-background border border-border border-l-2 ${SEVERITY_ACCENT[f.severity]} hover:border-primary/60 rounded-md cursor-pointer space-y-1.5`}
        >
          <div className="flex items-center justify-between gap-2">
            <span className={`text-[10px] font-bold px-1.5 py-0.5 rounded border ${SEVERITY_STYLE[f.severity]}`}>{f.severity}</span>
            <span className="text-[10px] text-gray-500 font-mono">
              {TYPE_META[f.type]?.label ?? f.type}{view !== 'open' ? ` - ${statusLabel(f.status)}` : ''}
            </span>
          </div>
          <p className="text-xs text-gray-200 line-clamp-2">{f.title}</p>
          <div className="flex items-center justify-between text-[10px] text-gray-500 font-mono">
            <span className="truncate max-w-[130px]" title={f.service}>{f.service}</span>
            <span>{f.occurrences}× · {timeAgo(f.lastSeen)}</span>
          </div>
          {f.fixActionState && (
            <div className="text-[10px] font-mono text-cyan-400">fix: {f.fixActionState}</div>
          )}
        </button>
      ))}
    </div>
  );
};
