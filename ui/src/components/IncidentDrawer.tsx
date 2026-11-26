import React, { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { IncidentAlert } from '../hooks/useIncidentSocket';
import { apiRequest } from '../api/client';
import { AlertCircle, Play, CheckCircle, X, Check } from 'lucide-react';
import { IncidentTimeline } from './IncidentTimeline';
import { useEscape } from '../hooks/useEscape';
import { Finding, FINDINGS_KEY, SEVERITY_STYLE, TYPE_META, fetchOpenFindings } from '../lib/findings';

interface IncidentDrawerProps {
  incident: IncidentAlert | null;
  onClose: () => void;
  canRemediate: boolean;
  onOpenFinding: (f: Finding) => void;
  onResolved: (incidentId: string) => void;
}

export const IncidentDrawer: React.FC<IncidentDrawerProps> = ({ incident, onClose, canRemediate, onOpenFinding, onResolved }) => {
  const qc = useQueryClient();
  const [status, setStatus] = useState<'idle' | 'running' | 'done' | 'error'>('idle');
  const [resolveError, setResolveError] = useState<string | null>(null);
  const [remediateError, setRemediateError] = useState<string | null>(null);

  // same cache entry as the Findings tab: no extra request
  const openFindings = useQuery({
    queryKey: [...FINDINGS_KEY, 'open'],
    queryFn: fetchOpenFindings,
    enabled: !!incident,
  });

  useEscape(!!incident, onClose);
  if (!incident) return null;

  // an external root cause has no findings of its own: the failing code lives in the services that call it
  const involved = new Set(
    [incident.root_cause_service, incident.trigger_service, ...(incident.impacted_services ?? [])]
      .filter((s): s is string => !!s).map((s) => s.toLowerCase()));
  const relatedFindings = (openFindings.data ?? []).filter((f) => involved.has(f.service.toLowerCase())).slice(0, 8);

  const handleRemediate = async () => {
    setStatus('running');
    try {
      await apiRequest(`/incidents/${incident.incident_id}/remediate`, { method: 'POST' });
      setStatus('done');
    } catch (e) {
      setRemediateError(e instanceof Error ? e.message : 'Failed to propose remediation.');
      setStatus('error');
    }
  };

  const handleResolve = async () => {
    setResolveError(null);
    try {
      await apiRequest(`/incidents/${incident.incident_id}/resolve`, { method: 'POST' });
      qc.invalidateQueries({ queryKey: ['incidents'] });
      onResolved(incident.incident_id);
      onClose();
    } catch (e) {
      setResolveError(e instanceof Error ? e.message : 'Could not resolve incident');
    }
  };

  const isResolved = incident.status === 'RESOLVED';
  const remediable = canRemediate && !isResolved && incident.recommended_action?.action !== 'NO_ACTION';

  return (
    <div className="orion-slide-in fixed right-0 top-0 h-full w-96 bg-surface border-l border-border p-6 shadow-2xl z-50 overflow-y-auto">
      <div className="flex justify-between items-center mb-6">
        <h2 className="text-xl font-bold flex items-center gap-2 text-danger">
          <AlertCircle className="w-6 h-6" /> Incident Details
        </h2>
        <button onClick={onClose} className="text-gray-400 hover:text-white cursor-pointer"><X className="w-5 h-5" /></button>
      </div>

      <div className="space-y-4">
        <div><label className="text-xs text-gray-400">INCIDENT ID</label><div className="font-mono text-sm">{incident.incident_id}</div></div>
        <div><label className="text-xs text-gray-400">ROOT CAUSE SERVICE</label><div className="text-lg font-bold text-danger">{incident.root_cause_service}</div></div>
        <div><label className="text-xs text-gray-400">CONFIDENCE SCORE</label><div className="text-sm font-semibold text-warning">{(Number(incident.confidence) * 100).toFixed(1)}%</div></div>
        <div>
          <label className="text-xs text-gray-400">IMPACTED SERVICES</label>
          <div className="flex flex-wrap gap-1 mt-1">
            {incident.impacted_services.map((svc) => (
              <span key={svc} className="px-2 py-0.5 bg-gray-800 rounded text-xs">{svc}</span>
            ))}
          </div>
        </div>
        <div><label className="text-xs text-gray-400">SUMMARY</label><p className="text-sm text-gray-300 mt-1">{incident.summary}</p></div>

        {relatedFindings.length > 0 && (
          <div>
            <label className="text-xs text-gray-400">FINDINGS IN THE AFFECTED SERVICES (most urgent first)</label>
            <div className="space-y-1 mt-1">
              {relatedFindings.map((f) => (
                <button key={f.id} type="button" onClick={() => onOpenFinding(f)}
                  className="w-full text-left p-2 bg-background border border-border hover:border-primary/60 rounded text-xs cursor-pointer flex items-start gap-2">
                  <span className={`shrink-0 text-[9px] font-bold px-1 py-0.5 rounded border ${SEVERITY_STYLE[f.severity]}`}>{f.severity}</span>
                  <span className="text-gray-200">[{f.service}] {TYPE_META[f.type]?.label}: {f.title}</span>
                </button>
              ))}
            </div>
          </div>
        )}

        {remediable ? (
          <div className="pt-4">
            <button
              onClick={handleRemediate}
              disabled={status === 'running' || status === 'done'}
              className="w-full py-2.5 bg-primary hover:bg-blue-600 text-white font-semibold rounded-md flex items-center justify-center gap-2 transition disabled:opacity-50 cursor-pointer"
            >
              {status === 'done'
                ? <><CheckCircle className="w-4 h-4" /> Remediation Proposed to Gate</>
                : <><Play className="w-4 h-4" /> Propose Recommended Remediation</>}
            </button>
            {status === 'error' && <p className="text-danger text-xs mt-2">{remediateError}</p>}
          </div>
        ) : (
          <p className="text-xs text-gray-400 pt-4">
            {incident.recommended_action?.rationale ?? 'No automated action available for your role or this incident.'}
          </p>
        )}

        {canRemediate && !isResolved && (
          <div>
            <button onClick={handleResolve}
              className="w-full py-2 border border-emerald-700 text-emerald-300 hover:bg-emerald-950/40 text-sm font-semibold rounded-md flex items-center justify-center gap-2 cursor-pointer">
              <Check className="w-4 h-4" /> Mark incident resolved
            </button>
            {resolveError && <p className="text-danger text-xs mt-2">{resolveError}</p>}
          </div>
        )}

        <IncidentTimeline incidentId={incident.incident_id} canApprove={canRemediate} onActionComplete={() => setStatus('idle')} />
      </div>
    </div>
  );
};
