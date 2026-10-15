import React, { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Terminal, Zap, Wrench, AlertTriangle, Check } from 'lucide-react';
import { apiRequest } from '../api/client';
import {
  ApplyResult, FileEdit, Finding, FINDINGS_KEY, FixConfig, PatchProposal, SourceContext, SourceSnippet,
} from '../lib/findings';

const SnippetView: React.FC<{ s: SourceSnippet }> = ({ s }) => {
  const lines = s.code.split('\n');
  return (
    <div className="bg-black/70 border border-border rounded overflow-hidden">
      <div className="flex items-center justify-between px-2 py-1 border-b border-border text-[10px] font-mono text-gray-400">
        <span className="truncate" title={s.file}>{s.file}:{s.focusLine}</span>
        <span className={s.match === 'exact' ? 'text-emerald-400' : 'text-amber-400'}>
          {s.match === 'exact' ? 'exact location' : 'best guess'}
        </span>
      </div>
      <pre className="text-[11px] leading-snug overflow-x-auto p-2">
        {lines.map((l, i) => {
          const n = s.startLine + i;
          return (
            <div key={n} className={n === s.focusLine ? 'bg-red-900/40 text-red-100' : 'text-gray-300'}>
              <span className="inline-block w-9 pr-2 text-right text-gray-600 select-none">{n}</span>
              {l || ' '}
            </div>
          );
        })}
      </pre>
    </div>
  );
};

const EditView: React.FC<{ e: FileEdit }> = ({ e }) => {
  const removed = e.oldText ? e.oldText.split('\n') : [];
  const added = e.newText.split('\n');
  return (
    <div className="bg-black/70 border border-border rounded overflow-hidden">
      <div className="px-2 py-1 border-b border-border text-[10px] font-mono text-gray-400">
        {e.path}
        {removed.length === 0 && <span className="ml-2 text-emerald-400">new file</span>}
      </div>
      <pre className="text-[11px] leading-snug overflow-x-auto p-2">
        {removed.map((l, i) => <div key={`r${i}`} className="bg-red-950/50 text-red-200">- {l}</div>)}
        {added.map((l, i) => <div key={`a${i}`} className="bg-emerald-950/50 text-emerald-200">+ {l}</div>)}
      </pre>
    </div>
  );
};

interface Props {
  finding: Finding;
  canOperate: boolean;
  isAdmin: boolean;
}

export const PatchPanel: React.FC<Props> = ({ finding, canOperate, isAdmin }) => {
  const qc = useQueryClient();
  const [proposal, setProposal] = useState<PatchProposal | null>(null);
  const [applied, setApplied] = useState<ApplyResult | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const isInfra = finding.source === 'INFRA' && finding.type !== 'LOG_ERROR';

  const cfg = useQuery({
    queryKey: ['fixes-config'],
    queryFn: () => apiRequest<FixConfig>('/fixes/config'),
    staleTime: 60_000,
    enabled: !isInfra,
  });
  const source = useQuery({
    queryKey: [...FINDINGS_KEY, 'source', finding.id],
    queryFn: () => apiRequest<SourceContext>(`/findings/${finding.id}/source`),
    enabled: !isInfra,
  });

  const fail = (fallback: string) => (e: unknown) => setError(e instanceof Error ? e.message : fallback);

  const generate = useMutation({
    mutationFn: (mode: 'auto' | 'ai') =>
      apiRequest<PatchProposal>(`/findings/${finding.id}/patch`, { method: 'POST', body: JSON.stringify({ mode }) }),
    onSuccess: (p) => { setProposal(p); setApplied(null); setError(null); setMsg(null); },
    onError: fail('Could not generate a patch'),
  });

  const apply = useMutation({
    mutationFn: (id: string) => apiRequest<ApplyResult>(`/fixes/${id}/apply`, { method: 'POST' }),
    onSuccess: (r) => {
      setApplied(r);
      setError(null);
      setMsg('Applied. A backup was saved in the project. Rebuild or restart the service and send some traffic: this finding closes itself once it stops appearing.');
      qc.invalidateQueries({ queryKey: FINDINGS_KEY });
    },
    onError: fail('Could not apply the patch'),
  });

  const revert = useMutation({
    mutationFn: (id: string) => apiRequest<{ restored: string[] }>(`/fixes/${id}/revert`, { method: 'POST' }),
    onSuccess: (r) => { setApplied(null); setError(null); setMsg(`Reverted: ${r.restored.join(', ')}`); },
    onError: fail('Could not revert the patch'),
  });

  if (isInfra) return null;
  const ctx = source.data;
  const busy = generate.isPending || apply.isPending || revert.isPending;

  return (
    <section className="space-y-3">
      <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400 flex items-center gap-1.5">
        <Terminal className="w-3.5 h-3.5" /> Code and one-click fix
      </h3>

      {source.isLoading && <p className="text-xs text-gray-500 font-mono">Looking for the code in your connected project…</p>}
      {ctx && !ctx.projectFound && <p className="text-xs text-gray-500">{ctx.note}</p>}
      {ctx?.projectFound && <p className="text-[11px] text-gray-500">{ctx.note}</p>}
      {ctx?.snippets.map((s) => <SnippetView key={`${s.file}:${s.startLine}`} s={s} />)}

      {ctx?.projectFound && canOperate && (
        <div className="flex flex-wrap gap-2">
          <button
            type="button"
            disabled={busy}
            onClick={() => generate.mutate('auto')}
            className="flex items-center gap-1.5 text-[11px] px-2.5 py-1.5 rounded border border-border text-gray-200 hover:text-white disabled:opacity-50 cursor-pointer"
            title="Deterministic patch (for example a database index). Nothing leaves your machine."
          >
            <Wrench className="w-3.5 h-3.5" /> Generate patch
          </button>
          <button
            type="button"
            disabled={busy || !cfg.data?.aiEnabled || ctx.snippets.length === 0}
            onClick={() => {
              if (window.confirm('This sends the code snippet shown above and the finding evidence to the AI provider. Continue?')) {
                generate.mutate('ai');
              }
            }}
            className="flex items-center gap-1.5 text-[11px] px-2.5 py-1.5 rounded border border-primary/50 text-primary hover:border-primary disabled:opacity-40 cursor-pointer"
          >
            <Zap className="w-3.5 h-3.5" /> {generate.isPending ? 'Working…' : 'Generate with AI'}
          </button>
        </div>
      )}
      {cfg.data && !cfg.data.aiEnabled && ctx?.projectFound && (
        <p className="text-[10px] text-gray-500">
          AI patches are off. Set ANTHROPIC_API_KEY in .env and recreate ingestion-core to enable them.
        </p>
      )}

      {proposal && (
        <div className="border border-primary/40 rounded-lg p-3 space-y-2 bg-background">
          <div className="flex items-center justify-between gap-2">
            <span className="text-sm font-semibold text-white">{proposal.title}</span>
            <span className="text-[10px] font-mono text-gray-500">{proposal.source}</span>
          </div>
          <p className="text-xs text-gray-400 whitespace-pre-wrap">{proposal.rationale}</p>
          {proposal.warnings.map((w, i) => (
            <p key={i} className="text-[11px] text-amber-300 flex items-start gap-1">
              <AlertTriangle className="w-3 h-3 mt-0.5 shrink-0" />{w}
            </p>
          ))}
          {proposal.edits.length === 0 && (
            <p className="text-xs text-amber-300">No safe automatic edit was produced. Follow the rationale manually.</p>
          )}
          {proposal.edits.map((e, i) => <EditView key={i} e={e} />)}

          {isAdmin && cfg.data?.applyEnabled && proposal.edits.length > 0 && !applied && (
            <button
              type="button"
              disabled={busy}
              onClick={() => {
                if (window.confirm(`Apply ${proposal.edits.length} edit(s) to your project? A backup is created and you can revert.`)) {
                  apply.mutate(proposal.id);
                }
              }}
              className="w-full py-2 bg-emerald-700 hover:bg-emerald-600 text-white text-xs font-semibold rounded-md disabled:opacity-50 cursor-pointer flex items-center justify-center gap-1.5"
            >
              <Check className="w-3.5 h-3.5" /> Apply to project
            </button>
          )}
          {applied && isAdmin && (
            <button
              type="button"
              disabled={busy}
              onClick={() => revert.mutate(proposal.id)}
              className="w-full py-2 border border-border text-gray-300 hover:text-white text-xs font-semibold rounded-md disabled:opacity-50 cursor-pointer"
            >
              Revert this patch
            </button>
          )}
          {!isAdmin && proposal.edits.length > 0 && (
            <p className="text-[10px] text-gray-500">Only an admin can apply patches to the project.</p>
          )}
        </div>
      )}

      {msg && <p className="text-xs text-cyan-300">{msg}</p>}
      {error && <p className="text-xs text-red-400">{error}</p>}
    </section>
  );
};
