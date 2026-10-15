import { useEffect, useRef, useState } from "react";
import { getWebSocketUrl, tryRefresh } from "../api/client";

export interface IncidentAlert {
  incident_id: string;
  root_cause_service: string;
  trigger_service?: string;
  confidence: number;
  summary: string;
  impacted_services: string[];
  created_at: string;
  status?: string;
  recommended_action?: { action: string; target: string; rationale?: string };
}

/** onFindingActivity fires for FINDING_EVENT and REMEDIATION_EVENT so the UI can refresh findings and fix states. */
export function useIncidentSocket(enabled: boolean, onFindingActivity?: () => void) {
  const [incidents, setIncidents] = useState<IncidentAlert[]>([]);
  const [connected, setConnected] = useState(false);
  const callbackRef = useRef(onFindingActivity);

  useEffect(() => {
    callbackRef.current = onFindingActivity;
  }, [onFindingActivity]);

  useEffect(() => {
    if (!enabled) return;
    let ws: WebSocket | null = null;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let attempt = 0;
    let cancelled = false;

    const connect = () => {
      ws = new WebSocket(getWebSocketUrl());
      ws.onopen = () => {
        attempt = 0;
        setConnected(true);
        callbackRef.current?.();   // events published while we were offline are gone: re-sync
      };
      ws.onclose = () => {
        setConnected(false);
        if (cancelled) return;
        const delay = Math.min(30_000, 1_000 * 2 ** attempt++) + Math.random() * 500;
        timer = setTimeout(async () => {
          await tryRefresh();   // the access cookie that closed the socket has expired
          if (!cancelled) connect();
        }, delay);
      };
      ws.onmessage = (event) => {
        try {
          const raw = JSON.parse(event.data);
          if (raw.type === "FINDING_EVENT") {
            callbackRef.current?.();
            return;
          }
          if (raw.type === "INCIDENT_RESOLVED") {
            setIncidents((prev) => prev.filter((i) => i.incident_id !== raw.incident_id));
            callbackRef.current?.();
            return;
          }
          if (raw.type === "REMEDIATION_EVENT") {
            callbackRef.current?.();
            setIncidents((prev) =>
              prev.map((inc) =>
                inc.incident_id === raw.incident_id ? { ...inc, status: raw.status } : inc,
              ),
            );
            return;
          }
          if (!raw.incident_id) return; // unknown event type: never render it as an incident
          const alert: IncidentAlert = raw;
          setIncidents((prev) => [alert, ...prev.filter((i) => i.incident_id !== alert.incident_id)]);
        } catch (e) {
          console.error("Invalid WebSocket payload", e);
        }
      };
    };

    connect();
    return () => {
      cancelled = true;
      clearTimeout(timer);
      ws?.close();
    };
  }, [enabled]);

  return { incidents, connected };
}
