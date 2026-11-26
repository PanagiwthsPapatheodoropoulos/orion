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
  resolved_by?: string;
  resolved_at?: string;
  recommended_action?: { action: string; target: string; rationale?: string };
}

/** What a server push means for the UI. Bursts are coalesced here; the caller decides what to refetch. */
export type LiveEvent = "findings" | "autoresolved" | "topology" | "incidents" | "remediation" | "system" | "projects" | "resync";

const COALESCE_MS = 700;           // a burst of events becomes ONE refetch
const SILENCE_LIMIT_MS = 75_000;   // the server sends a heartbeat every 30 s: longer silence = half-open socket

export function useIncidentSocket(enabled: boolean, onEvent?: (kind: LiveEvent) => void) {
  const [incidents, setIncidents] = useState<IncidentAlert[]>([]);
  const [connected, setConnected] = useState(false);
  const [remediationSeq, setRemediationSeq] = useState(0);
  /** ids the server told us are closed: a late list refetch must not bring them back */
  const [resolvedIds, setResolvedIds] = useState<Set<string>>(new Set());
  const callbackRef = useRef(onEvent);

  useEffect(() => {
    callbackRef.current = onEvent;
  }, [onEvent]);

  useEffect(() => {
    if (!enabled) {
      setIncidents([]);   // signed out: the next user must not see this session's live incidents
      setResolvedIds(new Set());
      setConnected(false);
      return;
    }
    let ws: WebSocket | null = null;
    let reconnectTimer: ReturnType<typeof setTimeout> | undefined;
    let attempt = 0;
    let cancelled = false;
    let lastMessageAt = Date.now();
    const pending = new Map<LiveEvent, ReturnType<typeof setTimeout>>();

    // trailing throttle: one refetch per kind per burst, and a continuous stream can never starve it
    const notify = (kind: LiveEvent) => {
      if (pending.has(kind)) return;
      pending.set(kind, setTimeout(() => {
        pending.delete(kind);
        callbackRef.current?.(kind);
      }, COALESCE_MS));
    };

    const scheduleReconnect = () => {
      if (cancelled || reconnectTimer) return;
      const delay = Math.min(30_000, 1_000 * 2 ** attempt++) + Math.random() * 500;
      reconnectTimer = setTimeout(async () => {
        reconnectTimer = undefined;
        await tryRefresh();   // the access cookie that closed the socket has probably expired
        if (!cancelled) connect();
      }, delay);
    };

    // a dead socket may take minutes to fire onclose: drop it ourselves
    const drop = (socket: WebSocket) => {
      socket.onopen = null;
      socket.onclose = null;
      socket.onmessage = null;
      socket.onerror = null;
      try { socket.close(); } catch { /* already closed */ }
      if (ws === socket) {
        ws = null;
        setConnected(false);
        scheduleReconnect();
      }
    };

    const connect = () => {
      if (cancelled) return;
      const socket = new WebSocket(getWebSocketUrl());
      ws = socket;
      socket.onopen = () => {
        attempt = 0;
        lastMessageAt = Date.now();
        setConnected(true);
        notify("resync");   // events published while we were offline are gone: re-sync everything once
      };
      socket.onclose = () => {
        if (ws !== socket) return;
        ws = null;
        setConnected(false);
        scheduleReconnect();
      };
      socket.onmessage = (event) => {
        lastMessageAt = Date.now();
        try {
          const raw = JSON.parse(event.data);
          switch (raw.type) {
            case "HEARTBEAT": return;
            case "FINDING_EVENT": notify(raw.reason === "auto-resolve" ? "autoresolved" : "findings"); return;
            case "PROJECTS_EVENT": notify("projects"); return;
            case "TOPOLOGY_EVENT": notify("topology"); return;
            case "SYSTEM_EVENT": notify("system"); return;
            case "RESYNC": notify("resync"); return;   // the server's own Redis subscription was down: events may have been lost
            case "INCIDENT_RESOLVED":
              setIncidents((prev) => prev.filter((i) => i.incident_id !== raw.incident_id));
              setResolvedIds((prev) => {
                const next = new Set(prev).add(raw.incident_id);
                if (next.size > 500) next.delete(next.values().next().value as string);
                return next;
              });
              notify("incidents");
              return;
            case "REMEDIATION_EVENT":
              setRemediationSeq((n) => n + 1);
              setIncidents((prev) => prev.map((inc) => (inc.incident_id === raw.incident_id ? { ...inc, status: raw.status } : inc)));
              notify("remediation");
              return;
            default:
              if (!raw.incident_id) return;   // unknown event type: never render it as an incident
              setIncidents((prev) => [raw as IncidentAlert, ...prev.filter((i) => i.incident_id !== raw.incident_id)]);
              setResolvedIds((prev) => {   // the same id raised again (new episode): show it
                if (!prev.has(raw.incident_id)) return prev;
                const next = new Set(prev);
                next.delete(raw.incident_id);
                return next;
              });
              notify("incidents");
          }
        } catch (e) {
          console.error("Invalid WebSocket payload", e);
        }
      };
    };

    const watchdog = setInterval(() => {
      if (ws && ws.readyState === WebSocket.OPEN && Date.now() - lastMessageAt > SILENCE_LIMIT_MS) drop(ws);
    }, 15_000);

    // laptop woke up / tab came back / network returned: reconnect now instead of waiting for a backoff timer
    const wake = async () => {
      if (cancelled || document.visibilityState === "hidden") return;
      if (ws && ws.readyState === WebSocket.OPEN) { notify("resync"); return; }
      if (ws) return;   // still connecting
      clearTimeout(reconnectTimer);
      reconnectTimer = undefined;
      attempt = 0;
      await tryRefresh();
      if (!cancelled && !ws) connect();
    };
    document.addEventListener("visibilitychange", wake);
    window.addEventListener("online", wake);

    connect();
    return () => {
      cancelled = true;
      clearInterval(watchdog);
      clearTimeout(reconnectTimer);
      pending.forEach((t) => clearTimeout(t));
      document.removeEventListener("visibilitychange", wake);
      window.removeEventListener("online", wake);
      if (ws) {
        ws.onclose = null;
        ws.close();
      }
    };
  }, [enabled]);

  return { incidents, connected, remediationSeq, resolvedIds };
}
