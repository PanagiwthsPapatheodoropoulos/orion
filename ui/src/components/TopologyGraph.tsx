import React from 'react';
import { ReactFlow, Background, Controls } from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import { Radio, Terminal } from 'lucide-react';

interface FlowEdge {
  id: string;
  source: string;
  target: string;
  errorRate?: number;
  animated?: boolean;
}

interface TopologyGraphProps {
  nodes: { id: string; data: { label: string }; position: { x: number; y: number } }[];
  edges: FlowEdge[];
  onNodeClick: (nodeId: string) => void;
  /** worst open finding severity per service */
  severity?: Record<string, string>;
}

function computeNodeColor(nodeId: string, edges: FlowEdge[], sev?: string): string {
  const related = edges.filter((e) => e.source === nodeId || e.target === nodeId);
  const maxErrorRate = related.length ? Math.max(...related.map((e) => e.errorRate ?? 0)) : 0;
  // 0 unknown, 1 healthy, 2 warning, 3 failing
  const fromEdges = related.length === 0 ? 0 : maxErrorRate > 0.10 ? 3 : maxErrorRate > 0.02 ? 2 : 1;
  const fromFindings = sev === 'CRITICAL' || sev === 'HIGH' ? 3 : sev === 'MEDIUM' ? 2 : sev ? 1 : 0;
  return ['#1e293b', '#059669', '#d97706', '#dc2626'][Math.max(fromEdges, fromFindings)];
}

export const TopologyGraph: React.FC<TopologyGraphProps> = React.memo(({
  nodes,
  edges,
  onNodeClick,
  severity,
}) => {
  const styledNodes = React.useMemo(() => nodes.map((n) => ({
    ...n,
    style: {
      background: computeNodeColor(n.id, edges, severity?.[n.id]),
      color: 'white',
      border: '1px solid #334155',
      borderRadius: 8,
      padding: '8px 14px',
      fontSize: '12px',
      fontWeight: 600,
      whiteSpace: 'pre-line' as const,
      textAlign: 'center' as const,
      fontFamily: 'ui-monospace, monospace',
      boxShadow: '0 4px 6px -1px rgba(0, 0, 0, 0.3)',
      cursor: 'pointer'
    }
  })), [nodes, edges, severity]);

  return (
    <div className="relative w-full h-full bg-[#0a0f1d] rounded-lg border border-border overflow-hidden">
      {nodes.length === 0 ? (
        <div className="absolute inset-0 flex flex-col items-center justify-center p-6 text-center z-10 bg-background/95 backdrop-blur-sm">
          <div className="max-w-md space-y-5 p-8 border border-border bg-surface rounded-2xl shadow-2xl">
            <div className="flex items-center justify-center gap-2">
              <div className="relative flex h-3 w-3">
                <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-emerald-400 opacity-75"></span>
                <span className="relative inline-flex rounded-full h-3 w-3 bg-emerald-500"></span>
              </div>
              <span className="text-[11px] font-mono tracking-widest text-emerald-400 uppercase font-semibold">
                Telemetry Pipeline Active
              </span>
            </div>

            <div className="space-y-2">
              <h2 className="text-xl font-bold text-white tracking-tight flex items-center justify-center gap-2">
                <Radio className="w-5 h-5 text-primary" />
                Awaiting Microservice Traffic
              </h2>
              <p className="text-xs text-gray-400 leading-relaxed">
                The OpenTelemetry ingestion pipeline is listening. As microservices stream trace spans, the dynamic DAG renders the topology and latency flows automatically.
              </p>
            </div>

            <div className="p-3.5 bg-background border border-border rounded-lg text-left text-xs space-y-2 font-mono text-gray-300">
              <div className="flex items-center gap-1.5 text-gray-500 mb-1">
                <Terminal className="w-3.5 h-3.5" />
                <span className="text-[10px] uppercase tracking-wider">Listening Receivers</span>
              </div>
              <div className="text-[11px] text-gray-400">
                • <span className="text-primary font-semibold">OTLP gRPC:</span> localhost:52317
              </div>
              <div className="text-[11px] text-gray-400">
                • <span className="text-primary font-semibold">OTLP HTTP:</span> http://localhost:52318/v1/traces
              </div>
              <div className="text-[11px] text-gray-400">
                • <span className="text-primary font-semibold">Kafka Topic:</span> otel.traces
              </div>
            </div>
          </div>
        </div>
      ) : (
        <ReactFlow
          nodes={styledNodes}
          edges={edges}
          onNodeClick={(_, node) => onNodeClick(node.id)}
          fitView
        >
          <Background color="#1e293b" gap={20} />
          <Controls />
        </ReactFlow>
      )}
    </div>
  );
});

TopologyGraph.displayName = 'TopologyGraph';
