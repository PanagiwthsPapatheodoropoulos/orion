import React, { useEffect, useState } from 'react';

/** Compact live connection + telemetry freshness indicator without icon clutter. */
export const TelemetryBadge: React.FC<{
  connected?: boolean;
  lastSpanAt: number | null;
  serverNow: number;
  fetchedAt: number;
}> = ({ connected = true, lastSpanAt, serverNow, fetchedAt }) => {
  const [, tick] = useState(0);
  useEffect(() => {
    const t = setInterval(() => tick((n) => n + 1), 5_000);
    return () => clearInterval(t);
  }, []);

  const age = lastSpanAt
    ? Math.max(0, Math.round((serverNow - lastSpanAt + (Date.now() - fetchedAt)) / 1000))
    : null;

  let dotCls = 'bg-slate-500';
  let textCls = 'text-slate-400';
  let label = 'Live · Awaiting data';

  if (!connected) {
    dotCls = 'bg-red-400';
    textCls = 'text-red-300';
    label = 'Disconnected';
  } else if (age !== null && age < 60) {
    dotCls = 'bg-emerald-400';
    textCls = 'text-emerald-300';
    label = 'Live · Telemetry active';
  } else if (age !== null) {
    dotCls = 'bg-amber-400';
    textCls = 'text-amber-300';
    label = `Live · Idle ${Math.floor(age / 60)}m`;
  }

  return (
    <span
      className={`inline-flex items-center gap-2 rounded-full border border-slate-800 bg-background px-2.5 py-1 text-[11px] font-medium whitespace-nowrap ${textCls}`}
      title="WebSocket stream status and time since the last trace span reached ORION"
    >
      <span className={`h-1.5 w-1.5 rounded-full ${dotCls}`} aria-hidden="true" />
      <span>{label}</span>
    </span>
  );
};
