import React, { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Terminal, Zap, Wrench, AlertTriangle, Check, Copy, ShieldCheck, ShieldAlert } from 'lucide-react';
import { apiRequest } from '../api/client';
import { useUi } from './ui/Toaster';
import { copyText } from '../lib/clipboard';
import {
  ApplyResult, FileEdit, Finding, FINDINGS_KEY, FixConfig, PatchProposal, SourceContext, SourceSnippet,
} from '../lib/findings';

const SnippetView: React.FC<{ s: SourceSnippet }> = ({ s }) => {
  const lines = s.code.split('\n');
  return (
    <div className="bg-black/70 border border-border rounded overflow-hidden">
      <div className="flex items-center justify-between px-2 py-1 border-b border-border text-[10px] font-mono text-gray-400">
        <span className="truncate" title={s.file}>{s.file}:{s.focusLine}</span>
        <span className={s.match === 'exact' || s.match === 'config' ? 'text-emerald-400' : s.match === 'traced' ? 'text-sky-400' : 'text-amber-400'}>
          {s.match === 'exact' ? 'exact location' : s.match === 'config' ? 'compose definition' : s.match === 'traced' ? 'traced from the request' : 'best guess'}
        </span>
      </div>
      {s.why && <p className="border-b border-border px-2 py-1.5 text-[11px] leading-snug text-sky-200">{s.why}</p>}
      <pre className="text-[11px] leading-snug overflow-x-auto p-2">
        {lines.map((l, i) => {
          const n = s.startLine + i;
          return (
            <div key={n} className={n === s.focusLine ? 'bg-red-900/40 text-red-100' : n === s.loopLine ? 'bg-amber-900/30 text-amber-100' : 'text-gray-300'}>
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

const editsToDiff = (edits: FileEdit[]) => edits.map((e) =>
  `--- ${e.path}\n+++ ${e.path}\n`
  + (e.oldText ? e.oldText.split('\n').map((l) => `- ${l}`).join('\n') + '\n' : '')
  + e.newText.split('\n').map((l) => `+ ${l}`).join('\n')).join('\n\n');

interface Props {
  finding: Finding;
  canOperate: boolean;
  isAdmin: boolean;
}

export const PatchPanel: React.FC<Props> = ({ finding, canOperate, isAdmin }) => {
  const qc = useQueryClient();
  const { confirm, toast } = useUi();
  const [proposal, setProposal] = useState<PatchProposal | null>(null);
  const [applied, setApplied] = useState<ApplyResult | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const cfg = useQuery({
    queryKey: ['fixes-config'],
    queryFn: () => apiRequest<FixConfig>('/fixes/config'),
    staleTime: 60_000,
  });
  const source = useQuery({
    queryKey: ['finding-source', finding.id],
    queryFn: () => apiRequest<SourceContext>(`/findings/${finding.id}/source`),
    staleTime: 60_000,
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
      qc.invalidateQueries({ queryKey: ['finding-source'] });   // the code changed: re-read it
    },
    onError: fail('Could not apply the patch'),
  });

  const revert = useMutation({
    mutationFn: (id: string) => apiRequest<{ restored: string[] }>(`/fixes/${id}/revert`, { method: 'POST' }),
    onSuccess: (r) => {
      setApplied(null); setError(null); setMsg(`Reverted: ${r.restored.join(', ')}`);
      qc.invalidateQueries({ queryKey: ['finding-source'] });
    },
    onError: fail('Could not revert the patch'),
  });

  const ctx = source.data;
  // a compose definition is shown, but there is nothing for the patch / AI buttons to edit
  const patchable = ctx?.projectFound === true && ctx.snippets[0]?.match !== 'config';
  const busy = generate.isPending || apply.isPending || revert.isPending;

  return (
    <section className="space-y-3">
      <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400 flex items-center gap-1.5">
        <Terminal className="w-3.5 h-3.5" /> Root cause in your code, and one-click fix
      </h3>

      {source.isLoading && <p className="text-xs text-gray-500 font-mono">Looking for the code in your connected project…</p>}
      {ctx && !ctx.projectFound && <p className="text-xs text-gray-500">{ctx.note}</p>}
      {ctx?.projectFound && <p className="text-[11px] text-gray-500">{ctx.note}</p>}
      {ctx?.snippets[0]?.callPath && ctx.snippets[0].callPath.length > 1 && (
        <ol className="orion-rise space-y-0.5 rounded border border-border bg-background p-2 text-[10px] font-mono text-gray-300">
          <li className="uppercase text-gray-500">How the request reaches it</li>
          {ctx.snippets[0].callPath.map((step, i) => (
            <li key={i} style={{ paddingLeft: i * 10 }} className="truncate" title={step}>{i > 0 ? '-> ' : ''}{step}</li>
          ))}
        </ol>
      )}
      {ctx?.snippets.map((s) => <SnippetView key={`${s.file}:${s.startLine}`} s={s} />)}

      {ctx?.projectFound && ctx.snippets[0]?.match !== 'config' && canOperate && (
        <div className="flex flex-wrap gap-2">
          {ctx.deterministicAvailable && (
            <button
              type="button"
              disabled={busy}
              onClick={() => generate.mutate('auto')}
              className="flex items-center gap-1.5 text-[11px] px-2.5 py-1.5 rounded border border-border text-gray-200 hover:text-white disabled:opacity-50 cursor-pointer"
              title="Deterministic patch (for example a database index). Nothing leaves your machine."
            >
              <Wrench className="w-3.5 h-3.5" /> Generate patch
            </button>
          )}
          <button
            type="button"
            disabled={busy || !cfg.data?.aiEnabled || ctx.snippets.length === 0}
            onClick={async () => {
              if (await confirm({
                title: 'Send your code to the AI provider?',
                message: `The complete files on this request path (up to the configured size limit), plus the finding evidence, are sent to ${cfg.data?.aiProvider ?? 'the AI provider'} (${cfg.data?.aiModel ?? 'model'}). Inline credential literals are redacted, and files with private keys are skipped. You get a suggestion only: ORION never changes your code for it, and AI can be wrong.`,
                confirmLabel: 'Send',
              })) generate.mutate('ai');
            }}
            className="flex items-center gap-1.5 text-[11px] px-2.5 py-1.5 rounded border border-primary/50 text-primary hover:border-primary disabled:opacity-40 cursor-pointer"
          >
            <Zap className="w-3.5 h-3.5" /> {generate.isPending ? 'Working…' : 'Ask AI for a suggestion'}
          </button>
        </div>
      )}
      {cfg.data && !cfg.data.aiEnabled && patchable && (
        <p className="text-[10px] text-gray-500">
          AI suggestions are off. Set GEMINI_API_KEY or GROQ_API_KEY in .env and recreate ingestion-core.
        </p>
      )}
      {cfg.data?.aiEnabled && patchable && (
        <p className="text-[10px] text-gray-500">
          AI: {cfg.data.aiProvider} / {cfg.data.aiModel}.{cfg.data.aiVerify ? ' Every suggestion is re-checked against the whole files by a second pass.' : ''} Suggestions only: you apply them yourself.
        </p>
      )}

      {proposal && (
        <div className="border border-primary/40 rounded-lg p-3 space-y-2 bg-background">
          <div className="flex items-center justify-between gap-2">
            <span className="text-sm font-semibold text-white">{proposal.title}</span>
            <span className="text-[10px] font-mono text-gray-500">{proposal.source === 'AI' ? 'AI SUGGESTION' : proposal.source}</span>
          </div>
          {proposal.source === 'AI' && (
            <p className="text-[11px] text-amber-200 bg-amber-950/30 border border-amber-800/40 rounded px-2 py-1.5">
              AI-generated suggestion. It can be wrong. ORION will not change your code: read it, test it, then apply it yourself in your editor.
            </p>
          )}
          {proposal.verification && (
            <div className={`text-[11px] rounded border p-2 space-y-1 ${proposal.verification.verdict === 'CONFIRMED'
              ? 'border-emerald-700/60 bg-emerald-950/30 text-emerald-200' : 'border-amber-700/60 bg-amber-950/30 text-amber-200'}`}>
              <div className="flex items-center gap-1.5 font-semibold">
                {proposal.verification.verdict === 'CONFIRMED' ? <ShieldCheck className="w-3.5 h-3.5" /> : <ShieldAlert className="w-3.5 h-3.5" />}
                Review pass: {proposal.verification.verdict.toLowerCase()}
                {proposal.verification.verdict !== 'UNVERIFIED' && ` (${Math.round(proposal.verification.confidence * 100)}% sure)`}
              </div>
              {proposal.verification.notes.map((n, i) => <p key={i}>{n}</p>)}
              {proposal.verification.filesChecked.length > 0 && (
                <p className="text-[10px] text-gray-500">Checked against: {proposal.verification.filesChecked.join(', ')}</p>
              )}
            </div>
          )}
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
          {proposal.source === 'AI' && proposal.edits.length > 0 && (
            <button type="button"
              onClick={async () => {
                if (await copyText(editsToDiff(proposal.edits))) toast('success', 'Suggestion copied. Review it and apply it in your editor.');
                else toast('error', 'Copy is blocked by the browser.');
              }}
              className="w-full py-2 border border-primary/50 text-primary hover:border-primary text-xs font-semibold rounded-md cursor-pointer flex items-center justify-center gap-1.5">
              <Copy className="w-3.5 h-3.5" /> Copy suggestion (you apply it)
            </button>
          )}

          {isAdmin && cfg.data?.applyEnabled && proposal.source !== 'AI' && !proposal.suggestionOnly && proposal.edits.length > 0 && !applied && (
            <button
              type="button"
              disabled={busy}
              onClick={async () => {
                if (await confirm({
                  title: `Apply ${proposal.edits.length} edit${proposal.edits.length === 1 ? '' : 's'} to your project?`,
                  message: 'A backup is created first, and you can revert the patch afterwards.',
                  confirmLabel: 'Apply',
                })) apply.mutate(proposal.id);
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
          {!isAdmin && proposal.source !== 'AI' && proposal.edits.length > 0 && (
            <p className="text-[10px] text-gray-500">Only an admin can apply patches to the project.</p>
          )}
        </div>
      )}

      {msg && <p className="text-xs text-cyan-300">{msg}</p>}
      {error && <p className="text-xs text-red-400">{error}</p>}
    </section>
  );
};
