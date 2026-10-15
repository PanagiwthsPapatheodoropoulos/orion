import React, { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Bug, Gauge, Server, CheckCircle2, ClipboardList, Check } from 'lucide-react';
import { apiRequest } from '../api/client';
import { Finding, FINDINGS_KEY, SEVERITY_STYLE, TYPE_META, fetchOpenFindings, timeAgo } from '../lib/findings';
import { inScope } from '../lib/scope';

type Filter = 'all' | 'performance' | 'silent' | 'infra';

const FILTERS: { id: Filter; label: string; icon: React.ReactNode }[] = [
  { id: 'all', label: 'All', icon: null },
  { id: 'performance', label: 'Performance', icon: <Gauge className="w-3 h-3" /> },
  { id: 'silent', label: 'Silent bugs', icon: <Bug className="w-3 h-3" /> },
  { id: 'infra', label: 'Infra', icon: <Server className="w-3 h-3" /> },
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
  onShowAll?: () => void;
  onSelect: (f: Finding) => void;
}

export const FindingsPanel: React.FC<Props> = ({ enabled, scope, prefixMatch, focusLabel, totalInProject = 0, onShowAll, onSelect }) => {
  const [filter, setFilter] = useState<Filter>('all');
  const [query, setQuery] = useState('');
  const [copied, setCopied] = useState(false);
  const { data = [], isLoading, isError } = useQuery({
    queryKey: [...FINDINGS_KEY, 'open'],
    queryFn: fetchOpenFindings,
    enabled,
    refetchInterval: 30_000,
  });

  const visible = useMemo(() => {
    const q = query.trim().toLowerCase();
    return data.filter((f) => {
      if (filter !== 'all' && TYPE_META[f.type]?.category !== filter) return false;
      if (q && !`${f.title} ${f.service} ${TYPE_META[f.type]?.label ?? f.type}`.toLowerCase().includes(q)) return false;
      return inScope(f.service, scope, !!prefixMatch);
    });
  }, [data, filter, scope, query, prefixMatch]);

  const counts = useMemo(() => {
    const c: Record<string, number> = { CRITICAL: 0, HIGH: 0, MEDIUM: 0, LOW: 0 };
    visible.forEach((f) => { c[f.severity] = (c[f.severity] ?? 0) + 1; });
    return c;
  }, [visible]);

  const wastedSeconds = useMemo(
    () => Math.round(visible.reduce((sum, f) => sum + f.totalImpactMs, 0) / 1000),
    [visible],
  );

  const copyReport = async () => {
    try {
      const r = await apiRequest<{ markdown: string }>('/findings/report?limit=25');
      await navigator.clipboard.writeText(r.markdown);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      // clipboard or network failure: nothing to recover here
    }
  };

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap gap-1">
        {FILTERS.map((x) => (
          <button
            key={x.id}
            type="button"
            onClick={() => setFilter(x.id)}
            className={`flex items-center gap-1 text-[11px] px-2 py-0.5 rounded font-mono transition cursor-pointer ${
              filter === x.id ? 'bg-primary text-white font-bold' : 'bg-background border border-border text-gray-400 hover:text-white'
            }`}
          >
            {x.icon}
            {x.label}
          </button>
        ))}
      </div>

      <div className="flex gap-2">
        <input
          value={query}
          onChange={(e) => setQuery(e.target.value)}
          placeholder="Search findings…"
          className="flex-1 min-w-0 bg-background border border-border rounded px-2 py-1 text-[11px] text-white font-mono focus:border-primary focus:outline-hidden"
        />
        <button
          type="button"
          onClick={copyReport}
          disabled={data.length === 0}
          title="Copy a markdown report with every open finding and its fixes (paste it into your editor or an AI assistant)"
          className="flex items-center gap-1 text-[11px] px-2 py-1 rounded border border-border text-gray-300 hover:text-white disabled:opacity-40 cursor-pointer"
        >
          {copied ? <Check className="w-3 h-3 text-emerald-400" /> : <ClipboardList className="w-3 h-3" />}
          {copied ? 'Copied' : 'Report'}
        </button>
      </div>

      {visible.length > 0 && (
        <div className="flex flex-wrap items-center gap-1.5 text-[10px] font-mono">
          {SEVERITIES.filter((s) => counts[s] > 0).map((s) => (
            <span key={s} className={`px-1.5 py-0.5 rounded border ${SEVERITY_STYLE[s]}`}>{counts[s]} {s}</span>
          ))}
          {wastedSeconds > 0 && <span className="text-gray-500 ml-auto">{wastedSeconds}s lost to these issues</span>}
        </div>
      )}

      {isLoading && <div className="text-xs text-gray-500 font-mono">Loading findings…</div>}
      {isError && <div className="text-xs text-red-400">Could not load findings.</div>}

      {!isLoading && !isError && visible.length === 0 && (
        <div className="p-4 border border-dashed border-border rounded-lg text-center text-xs text-gray-400 space-y-1">
          <CheckCircle2 className="w-5 h-5 text-emerald-400 mx-auto" />
          <p className="font-semibold text-gray-300">
            {focusLabel ? `No open findings for ${focusLabel}.` : 'No open findings.'}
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

      {visible.map((f) => (
        <button
          key={f.id}
          type="button"
          onClick={() => onSelect(f)}
          className="w-full text-left p-3 bg-background border border-border hover:border-primary/60 rounded-md transition cursor-pointer space-y-1.5"
        >
          <div className="flex items-center justify-between gap-2">
            <span className={`text-[10px] font-bold px-1.5 py-0.5 rounded border ${SEVERITY_STYLE[f.severity]}`}>{f.severity}</span>
            <span className="text-[10px] text-gray-500 font-mono">{TYPE_META[f.type]?.label ?? f.type}</span>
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
