import { memo } from 'react';
import { Handle, Position, type NodeProps } from '@xyflow/react';
import { Database, Layers, Server, Zap } from 'lucide-react';

export type ServiceNodeData = {
  name: string;
  /** 0 no data, 1 healthy, 2 warning, 3 failing */
  level: 0 | 1 | 2 | 3;
  /** DATABASE | CACHE | QUEUE | API */
  kind: string;
  p99Ms?: number;
  errorRate?: number;
  [key: string]: unknown;
};

const ICONS: Record<string, React.ComponentType<{ className?: string }>> = { DATABASE: Database, CACHE: Zap, QUEUE: Layers };
const KIND_LABEL: Record<string, string> = { DATABASE: 'database', CACHE: 'cache', QUEUE: 'queue' };

function Inner({ data, selected }: NodeProps) {
  const d = data as ServiceNodeData;
  const Icon = ICONS[d.kind] ?? Server;
  const meta = d.p99Ms !== undefined && d.errorRate !== undefined
    ? `${d.p99Ms} ms | ${(d.errorRate * 100).toFixed(1)}% err`
    : (KIND_LABEL[d.kind] ?? 'no recent calls');
  return (
    <div className="orion-svc" data-level={d.level} data-selected={selected || undefined} title={d.name}>
      <Handle type="target" position={Position.Left} className="orion-handle" isConnectable={false} />
      <span className="orion-svc__dot" />
      <div className="min-w-0 flex-1">
        <div className="orion-svc__name">{d.name}</div>
        <div className="orion-svc__meta">{meta}</div>
      </div>
      <Icon className="orion-svc__icon" />
      <Handle type="source" position={Position.Right} className="orion-handle" isConnectable={false} />
    </div>
  );
}

/** Re-renders only when something visible changed: the topology poll hands React Flow new objects every time. */
export const ServiceNodeView = memo(Inner, (a, b) => {
  const x = a.data as ServiceNodeData;
  const y = b.data as ServiceNodeData;
  return a.selected === b.selected && x.name === y.name && x.level === y.level && x.kind === y.kind
    && x.p99Ms === y.p99Ms && x.errorRate === y.errorRate;
});
