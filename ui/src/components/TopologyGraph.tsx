import React from 'react';
import { ReactFlow, Background, BackgroundVariant, Controls, MiniMap, MarkerType, Panel } from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import { Radio, Terminal } from 'lucide-react';
import { ServiceNodeView, type ServiceNodeData } from './ServiceNode';
import { guessType } from '../lib/studio';

interface FlowEdge {
  id: string;
  source: string;
  target: string;
  errorRate?: number;
  animated?: boolean;
}

export interface TopologyNodeInput {
  id: string;
  position: { x: number; y: number };
  data: { name: string; p99Ms?: number; errorRate?: number };
}

interface Thresholds { errorRateThreshold: number; p99LatencyThresholdMs: number }

interface TopologyGraphProps {
  nodes: TopologyNodeInput[];
  edges: FlowEdge[];
  onNodeClick: (nodeId: string) => void;
  /** worst open finding severity per service */
  severity?: Record<string, string>;
  /** the thresholds configured in Settings (per service, plus "__default__"): colours follow them, nothing is hardcoded */
  thresholds?: Record<string, Thresholds>;
  /** collector ports from /api/config */
  httpPort?: string;
  grpcPort?: string;
}

type Level = 0 | 1 | 2 | 3;

const nodeTypes = { service: ServiceNodeView };
const FALLBACK: Thresholds = { errorRateThreshold: 0.05, p99LatencyThresholdMs: 1500 };
const WARN_RATIO = 0.4;   // warning from 40% of the configured error-rate threshold
const LEVEL_COLOR = ['#475569', '#10b981', '#f59e0b', '#ef4444'];

const thrFor = (t: Record<string, Thresholds> | undefined, name: string): Thresholds =>
  t?.[name] ?? t?.__default__ ?? FALLBACK;

const rateLevel = (rate: number, thr: Thresholds): Level =>
  rate > thr.errorRateThreshold ? 3 : rate > thr.errorRateThreshold * WARN_RATIO ? 2 : 1;

export const TopologyGraph: React.FC<TopologyGraphProps> = React.memo(({
  nodes, edges, onNodeClick, severity, thresholds, httpPort, grpcPort,
}) => {
  const host = typeof window !== 'undefined' ? window.location.hostname : 'localhost';

  const { rfNodes, rfEdges, counts } = React.useMemo(() => {
    const inbound = new Map<string, Level>();   // worst edge level INTO each node
    const rfEdges = edges.map((e) => {
      const lvl = rateLevel(e.errorRate ?? 0, thrFor(thresholds, e.target));
      inbound.set(e.target, Math.max(inbound.get(e.target) ?? 0, lvl) as Level);
      const color = LEVEL_COLOR[lvl === 1 ? 0 : lvl];
      return {
        id: e.id, source: e.source, target: e.target,
        animated: lvl >= 2,   // a moving edge costs a CSS animation: only for real trouble
        style: { stroke: color, strokeWidth: lvl >= 2 ? 2.2 : 1.4 },
        markerEnd: { type: MarkerType.ArrowClosed, color, width: 16, height: 16 },
      };
    });

    const rfNodes = nodes.map((n) => {
      const thr = thrFor(thresholds, n.id);
      const { p99Ms, errorRate } = n.data;
      let own: Level = 0;
      if (errorRate !== undefined) {
        own = errorRate > thr.errorRateThreshold ? 3
          : errorRate > thr.errorRateThreshold * WARN_RATIO || (p99Ms ?? 0) > thr.p99LatencyThresholdMs ? 2 : 1;
      }
      const sev = severity?.[n.id];
      const fromFindings: Level = sev === 'CRITICAL' || sev === 'HIGH' ? 3 : sev === 'MEDIUM' ? 2 : sev ? 1 : 0;
      const level = Math.max(own, inbound.get(n.id) ?? 0, fromFindings) as Level;
      const data: ServiceNodeData = { name: n.data.name, level, kind: guessType(n.data.name), p99Ms, errorRate };
      return { id: n.id, type: 'service' as const, position: n.position, data };
    });

    return {
      rfNodes, rfEdges,
      counts: {
        nodes: rfNodes.length, edges: rfEdges.length,
        failing: rfNodes.filter((n) => n.data.level === 3).length,
        degraded: rfNodes.filter((n) => n.data.level === 2).length,
      },
    };
  }, [nodes, edges, severity, thresholds]);

  return (
    <div className="orion-canvas relative w-full h-full bg-[#0a0f1d] rounded-lg border border-border overflow-hidden">
      {nodes.length === 0 ? (
        <div className="orion-fade absolute inset-0 flex flex-col items-center justify-center p-6 text-center z-10 bg-background/95">
          <div className="orion-pop max-w-md space-y-5 p-8 border border-border bg-surface rounded-2xl shadow-2xl">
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
                The OpenTelemetry pipeline is listening. As your services send trace spans, the service graph, latencies and findings appear here automatically.
              </p>
            </div>

            <div className="p-3.5 bg-background border border-border rounded-lg text-left text-xs space-y-2 font-mono text-gray-300">
              <div className="flex items-center gap-1.5 text-gray-500 mb-1">
                <Terminal className="w-3.5 h-3.5" />
                <span className="text-[10px] uppercase tracking-wider">Send traces to</span>
              </div>
              {httpPort && (
                <div className="text-[11px] text-gray-400">
                  &bull; <span className="text-primary font-semibold">OTLP HTTP:</span> http://{host}:{httpPort}/v1/traces
                </div>
              )}
              {grpcPort && (
                <div className="text-[11px] text-gray-400">
                  &bull; <span className="text-primary font-semibold">OTLP gRPC:</span> {host}:{grpcPort}
                </div>
              )}
              {!httpPort && !grpcPort && <div className="text-[11px] text-gray-500">Open Projects &amp; Apps to connect an application.</div>}
            </div>
          </div>
        </div>
      ) : (
        <ReactFlow
          nodes={rfNodes}
          edges={rfEdges}
          nodeTypes={nodeTypes}
          onNodeClick={(_, node) => onNodeClick(node.id)}
          nodesConnectable={false}
          fitView
          fitViewOptions={{ padding: 0.3, maxZoom: 1 }}   // a 2-node graph is no longer blown up to double size
          minZoom={0.2}
          maxZoom={1.6}
          onlyRenderVisibleElements={nodes.length > 40}
        >
          <Background variant={BackgroundVariant.Dots} color="#1e293b" gap={22} size={1.3} />
          <Controls showInteractive={false} />
          <Panel position="top-left" style={{ margin: 12 }}>
            <div className="flex flex-wrap gap-1.5">
              <span className="orion-chip">{counts.nodes} services</span>
              <span className="orion-chip">{counts.edges} links</span>
              {counts.failing > 0 && <span className="orion-chip orion-chip--bad">{counts.failing} failing</span>}
              {counts.degraded > 0 && <span className="orion-chip orion-chip--warn">{counts.degraded} degraded</span>}
            </div>
          </Panel>
          <Panel position="top-right" style={{ margin: 12 }}>
            <div className="flex gap-1.5">
              <span className="orion-chip"><i style={{ ['--dot' as string]: '#10b981' }} />ok</span>
              <span className="orion-chip"><i style={{ ['--dot' as string]: '#f59e0b' }} />warn</span>
              <span className="orion-chip"><i style={{ ['--dot' as string]: '#ef4444' }} />failing</span>
              <span className="orion-chip"><i style={{ ['--dot' as string]: '#475569' }} />no data</span>
            </div>
          </Panel>
          {nodes.length > 12 && (
            <MiniMap
              pannable
              zoomable
              nodeColor={(n) => LEVEL_COLOR[(n.data as ServiceNodeData).level ?? 0]}
              maskColor="rgba(2,6,23,.7)"
              style={{ background: '#0f172a', border: '1px solid #334155', borderRadius: 8 }}
            />
          )}
        </ReactFlow>
      )}
    </div>
  );
});

TopologyGraph.displayName = 'TopologyGraph';
