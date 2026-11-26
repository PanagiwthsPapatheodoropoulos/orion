import React, { useMemo } from 'react';
import { useQuery } from '@tanstack/react-query';
import { apiRequest } from '../api/client';
import { ErrorState, Skeleton } from './ui/States';

interface Row { id: string; parent: string | null; service: string; name: string; startMs: number; durMs: number; error: boolean; detail: string; }

export const TraceWaterfall: React.FC<{ traceId: string }> = ({ traceId }) => {
  const q = useQuery({ queryKey: ['trace', traceId], queryFn: () => apiRequest<Row[]>(`/traces/${traceId}`), retry: 0, staleTime: Infinity });

  const { rows, total } = useMemo(() => {
    const spans = q.data ?? [];
    const byId = new Map(spans.map((s) => [s.id, s]));
    const depth = (s: Row) => {
      let d = 0;
      let p = s.parent ? byId.get(s.parent) : undefined;
      while (p && d < 30) { d++; p = p.parent ? byId.get(p.parent) : undefined; }
      return d;
    };
    return {
      rows: spans.map((s) => ({ s, d: depth(s) })),
      total: Math.max(1, ...spans.map((s) => s.startMs + s.durMs)),
    };
  }, [q.data]);

  if (q.isLoading) return <Skeleton rows={4} height="h-3" label="Loading trace" />;
  if (q.isError) return <ErrorState message={q.error instanceof Error ? q.error.message : 'Trace unavailable'} />;

  return (
    <div className="bg-black/60 border border-border rounded p-2 space-y-0.5 overflow-x-auto">
      <div className="text-[10px] text-gray-500 font-mono">{rows.length} spans, {Math.round(total)} ms total (red = failed, amber = over half of the request)</div>
      {rows.map(({ s, d }) => (
        <div key={s.id} className="flex items-center gap-2 text-[10px] font-mono" title={s.detail || s.name}>
          <div className="w-44 shrink-0 truncate text-gray-300" style={{ paddingLeft: d * 8 }}>{s.service}: {s.name}</div>
          <div className="relative flex-1 h-3 bg-slate-900 rounded min-w-[120px]">
            <div
              className={`absolute h-3 rounded ${s.error ? 'bg-red-500' : s.durMs >= total * 0.5 ? 'bg-amber-500' : 'bg-primary'}`}
              style={{ left: `${(s.startMs / total) * 100}%`, width: `${Math.max(0.8, (s.durMs / total) * 100)}%` }}
            />
          </div>
          <div className="w-14 shrink-0 text-right text-gray-400">{s.durMs} ms</div>
        </div>
      ))}
    </div>
  );
};
