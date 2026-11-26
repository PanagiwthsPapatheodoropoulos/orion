import React, { useEffect, useRef, useState } from 'react';
import { apiRequest } from '../api/client';
import { AlertTriangle, ShieldCheck, ShieldAlert, ArrowRight } from 'lucide-react';
import { Skeleton } from './ui/States';
import { useLive } from '../hooks/useLive';

interface LedgerEntry {
  seq: number;
  actionId: string;
  incidentId: string;
  fromState: string;
  toState: string;
  actor: string;
  payloadHash: string;
  prevHash: string;
  entryHash: string;
  createdAt: string;
}

interface RemediationAction {
  id: string;
  incidentId: string;
  target: string;
  actionType: string;
  params: string;
  diff: string;
  state: string;
  policyDecision: string;
  policyReasons: string;
}

interface TimelineResponse {
  incident_id: string;
  chain_valid: boolean;
  entry_count: number;
  entries: LedgerEntry[];
}

interface IncidentTimelineProps {
  incidentId: string;
  canApprove: boolean;
  onActionComplete?: () => void;
}

export const IncidentTimeline: React.FC<IncidentTimelineProps> = ({ incidentId, canApprove, onActionComplete }) => {
  const [data, setData] = useState<TimelineResponse | null>(null);
  const [actions, setActions] = useState<RemediationAction[]>([]);
  const [loading, setLoading] = useState(true);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const settled = useRef(false);   // last ledger state is final: refresh slowly
  const { connected, remediationSeq } = useLive();

  const fetchTimeline = async (silent = false) => {
    try {
      if (!silent) setLoading(true);
      const [tRes, aRes] = await Promise.all([
        apiRequest<TimelineResponse>(`/remediation/incident/${incidentId}/timeline`),
        apiRequest<RemediationAction[]>(`/remediation/incident/${incidentId}`).catch(() => [] as RemediationAction[])
      ]);
      setData(tRes);
      setActions(aRes);
      const last = tRes.entries[tRes.entries.length - 1];
      settled.current = !last || ['EXECUTED', 'FAILED', 'REJECTED', 'BLOCKED', 'SUPERSEDED'].includes(last.toState);
      setError(null);
    } catch (err: any) {
      if (!silent) setError(err?.message ?? 'Failed to load remediation ledger');   // a failed background refresh keeps what is on screen
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => { fetchTimeline(); }, [incidentId]);

  // approvals from another tab and the executor's result callback arrive as REMEDIATION_EVENT: refetch only then
  useEffect(() => { if (remediationSeq > 0) fetchTimeline(true); }, [remediationSeq]);

  // polling is only the fallback while the socket is down
  useEffect(() => {
    if (connected) return;
    const t = setInterval(() => { if (!document.hidden) fetchTimeline(true); }, 5000);
    return () => clearInterval(t);
  }, [connected, incidentId]);

  const handleApprove = async (actionId: string) => {
    try {
      setSubmitting(true);
      await apiRequest(`/remediation/${actionId}/approve`, { method: 'POST' });
      await fetchTimeline();
      onActionComplete?.();
    } catch (err: any) {
      setError(err?.message ?? 'Approval failed');
    } finally {
      setSubmitting(false);
    }
  };

  const handleReject = async (actionId: string) => {
    try {
      setSubmitting(true);
      await apiRequest(`/remediation/${actionId}/reject`, {
        method: 'POST',
        body: JSON.stringify({ reason: 'Rejected via Incident Console' }),
      });
      await fetchTimeline();
      onActionComplete?.();
    } catch (err: any) {
      setError(err?.message ?? 'Rejection failed');
    } finally {
      setSubmitting(false);
    }
  };

  if (loading) {
    return <div className="mt-4"><Skeleton rows={2} height="h-12" label="Loading remediation ledger" /></div>;
  }

  if (error || !data) {
    return (
      <div className="text-xs text-red-400 py-2 flex items-center space-x-1">
        <AlertTriangle className="w-3.5 h-3.5" />
        <span>{error ?? 'No ledger data available.'}</span>
      </div>
    );
  }

  const latestEntry = data.entries[data.entries.length - 1];
  const isPendingApproval = latestEntry && latestEntry.toState === 'PROPOSED';

  return (
    <div className="mt-4 pt-4 border-t border-gray-800">
      <div className="flex items-center justify-between mb-3">
        <h4 className="text-xs font-semibold uppercase tracking-wider text-gray-300">
          Remediation Hash Ledger (Flight Recorder)
        </h4>
        <div className="flex items-center space-x-1">
          {data.chain_valid ? (
            <span className="inline-flex items-center px-2 py-0.5 rounded text-[10px] font-medium bg-emerald-950/60 text-emerald-400 border border-emerald-800/50">
              <ShieldCheck className="w-3 h-3 mr-1" /> SHA-256 Valid
            </span>
          ) : (
            <span className="inline-flex items-center px-2 py-0.5 rounded text-[10px] font-medium bg-rose-950/60 text-rose-400 border border-rose-800/50">
              <ShieldAlert className="w-3 h-3 mr-1" /> Tampering Detected
            </span>
          )}
        </div>
      </div>

      {isPendingApproval && canApprove && (
        <div className="mb-4 p-3 rounded bg-amber-950/30 border border-amber-800/40">
          <div className="text-xs text-amber-200 font-medium mb-2">
            Action approval required by Policy Gate
          </div>
          {(() => {
            const pendingAction = actions.find(a => a.id === latestEntry.actionId);
            if (!pendingAction?.diff || pendingAction.diff === '[]') return null;
            try {
              const diffList: { field: string; before: string; after: string }[] = JSON.parse(pendingAction.diff);
              return (
                <div className="mb-3 p-2 bg-slate-950/80 rounded border border-amber-900/40 space-y-1">
                  <div className="text-[10px] uppercase font-semibold text-gray-400">Proposed Parameter Changes:</div>
                  {diffList.map((d) => (
                    <div key={d.field} className="text-[11px] font-mono flex items-center gap-2">
                      <span className="text-gray-400">{d.field}:</span>
                      <span className="text-rose-400 line-through">{d.before}</span>
                      <ArrowRight className="w-3 h-3 text-gray-500" />
                      <span className="text-emerald-400">{d.after}</span>
                    </div>
                  ))}
                </div>
              );
            } catch {
              return null;
            }
          })()}
          <div className="flex space-x-2">
            <button
              onClick={() => handleApprove(latestEntry.actionId)}
              disabled={submitting}
              className="px-3 py-1 bg-emerald-600 hover:bg-emerald-500 disabled:opacity-50 text-white rounded text-xs font-medium cursor-pointer"
            >
              Approve Action
            </button>
            <button
              onClick={() => handleReject(latestEntry.actionId)}
              disabled={submitting}
              className="px-3 py-1 bg-gray-800 hover:bg-gray-700 disabled:opacity-50 text-gray-300 rounded text-xs cursor-pointer"
            >
              Reject
            </button>
          </div>
        </div>
      )}

      <div className="space-y-2">
        {data.entries.map((e) => (
          <div key={e.seq} className="text-xs bg-gray-900/80 p-2.5 rounded border border-gray-800/80">
            <div className="flex items-center justify-between text-gray-400 text-[10px] mb-1">
              <span>#{e.seq} • {e.actor}</span>
              <span className="font-mono text-gray-500">{e.entryHash.substring(0, 10)}...</span>
            </div>
            <div className="flex items-center space-x-1.5 font-medium text-gray-200">
              <span className="text-gray-400">{e.fromState}</span>
              <ArrowRight className="w-3 h-3 text-gray-500" />
              <span className={
                e.toState === 'EXECUTED' ? 'text-emerald-400' :
                e.toState === 'FAILED' || e.toState === 'REJECTED' || e.toState === 'BLOCKED' ? 'text-rose-400' :
                e.toState === 'APPROVED' || e.toState === 'AUTO_APPROVED' ? 'text-cyan-400' : 'text-amber-400'
              }>
                {e.toState}
              </span>
            </div>
          </div>
        ))}
      </div>
    </div>
  );
};
