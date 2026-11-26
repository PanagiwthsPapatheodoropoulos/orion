import React, { useEffect, useState } from 'react';
import { Activity } from 'lucide-react';

/** Ages locally from the last server snapshot, so "no data for 3m" keeps moving without any request. */
export const TelemetryBadge: React.FC<{ lastSpanAt: number | null; serverNow: number; fetchedAt: number }> = ({ lastSpanAt, serverNow, fetchedAt }) => {
  const [, tick] = useState(0);
  useEffect(() => {
    const t = setInterval(() => tick((n) => n + 1), 5_000);
    return () => clearInterval(t);
  }, []);
  const age = lastSpanAt ? Math.max(0, Math.round((serverNow - lastSpanAt + (Date.now() - fetchedAt)) / 1000)) : null;
  return (
    <span
      className={`flex items-center gap-1.5 ${age == null ? 'text-gray-500' : age < 60 ? 'text-emerald-400' : 'text-amber-400'}`}
      title="Time since the last span reached ORION"
    >
      <Activity className="w-3.5 h-3.5" />
      {age == null ? 'NO TELEMETRY YET' : age < 60 ? 'TELEMETRY FLOWING' : `NO DATA ${Math.floor(age / 60)}m`}
    </span>
  );
};
