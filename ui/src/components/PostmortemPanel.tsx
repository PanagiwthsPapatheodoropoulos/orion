import React, { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { BarChart3 } from 'lucide-react';
import { apiRequest } from '../api/client';

interface RootCause { root_cause_service: string; incident_count: number; avg_confidence: number; }
interface Resolved { incident_id: string; created_at?: string; resolved_at?: string; resolved_by?: string; }

const RANGES = [7, 30, 90];
const fmt = (m: number) => (m < 60 ? `${m.toFixed(1)} min` : `${(m / 60).toFixed(1)} h`);

export const PostmortemPanel: React.FC = () => {
  const [days, setDays] = useState(30);
  const top = useQuery({
    queryKey: ['report-postmortem', days],
    queryFn: () => apiRequest<RootCause[]>(`/reports/postmortem?days=${days}&limit=10`),
    staleTime: 60_000,
    retry: 0,
  });
  const resolved = useQuery({
    queryKey: ['report-resolved'],
    queryFn: () => apiRequest<Resolved[]>('/incidents?status=RESOLVED&limit=200'),
    staleTime: 60_000,
  });

  const stats = useMemo(() => {
    const cutoff = Date.now() - days * 86_400_000;
    const rows = (resolved.data ?? []).filter(
      (r) => r.created_at && r.resolved_at && new Date(r.resolved_at).getTime() >= cutoff);
    const mins = rows
      .map((r) => (new Date(r.resolved_at!).getTime() - new Date(r.created_at!).getTime()) / 60_000)
      .filter((m) => m >= 0)
      .sort((a, b) => a - b);
    return {
      count: rows.length,
      avg: mins.length ? mins.reduce((a, b) => a + b, 0) / mins.length : 0,
      median: mins.length ? mins[Math.floor(mins.length / 2)] : 0,
      auto: rows.filter((r) => r.resolved_by === 'SYSTEM').length,
    };
  }, [resolved.data, days]);

  return (
    <section className="space-y-2">
      <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400 flex items-center gap-1.5">
        <BarChart3 className="w-3.5 h-3.5" /> Reliability report
      </h3>
      <div className="flex gap-1">
        {RANGES.map((r) => (
          <button key={r} type="button" onClick={() => setDays(r)}
            className={`text-[11px] px-2 py-0.5 rounded font-mono cursor-pointer ${days === r ? 'bg-primary text-white font-bold' : 'bg-background border border-border text-gray-400 hover:text-white'}`}>
            {r}d
          </button>
        ))}
      </div>
      <div className="grid grid-cols-4 gap-2 text-center">
        {[['Resolved', String(stats.count)], ['MTTR (avg)', stats.count ? fmt(stats.avg) : '-'],
          ['MTTR (median)', stats.count ? fmt(stats.median) : '-'], ['Auto-resolved', String(stats.auto)]].map(([k, v]) => (
          <div key={k} className="border border-border rounded p-2">
            <div className="text-[10px] uppercase text-gray-500 font-mono">{k}</div>
            <div className="text-sm font-bold text-white">{v}</div>
          </div>
        ))}
      </div>
      <p className="text-[10px] text-gray-500">MTTR uses the latest 200 resolved incidents.</p>
      {top.isError && <p className="text-xs text-gray-500">Root-cause history is unavailable (RCA worker or lakehouse not reachable).</p>}
      {(top.data ?? []).length > 0 && (
        <table className="w-full text-left text-[11px] font-mono">
          <thead><tr className="text-[10px] uppercase text-gray-500"><th className="pb-1">Top root causes</th><th>Incidents</th><th>Avg confidence</th></tr></thead>
          <tbody>
            {top.data!.map((r) => (
              <tr key={r.root_cause_service} className="border-t border-border/60">
                <td className="py-1 text-white">{r.root_cause_service}</td>
                <td className="text-gray-300">{r.incident_count}</td>
                <td className="text-gray-300">{Math.round(r.avg_confidence * 100)}%</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
};
