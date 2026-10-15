import React, { useState, useEffect, useMemo, useRef } from 'react';
import { apiRequest } from '../api/client';
import { Combo } from './ui/Combo';
import { serviceHints, suggestChain } from '../lib/studio';
import {
  Zap,
  Activity,
  Flame,
  CheckCircle2,
  Terminal,
  X,
  Play,
  Square,
  ChevronDown,
  ChevronRight,
  Send,
} from 'lucide-react';

interface TelemetryStudioModalProps {
  isOpen: boolean;
  onClose: () => void;
  onTracesInjected?: () => void;
  initialSourceService?: string;
  initialTargetService?: string;
  initialDownstreamService?: string;
  initialRoute?: string;
  initialProjectName?: string;
  knownServices?: string[];
  /** live topology edges: used to propose a real call path and to label services */
  topologyEdges?: { source: string; target: string }[];
  /** discovered HTTP routes per service (GET /api/topology/routes) */
  knownRoutes?: Record<string, string[]>;
}

type ScenarioType = 'HEALTHY' | 'DEGRADED' | 'ANOMALY';

interface InjectionResponse {
  status: string;
  tracesDispatched: number;
  errorsInjected: number;
  scenario: string;
  sourceService: string;
  targetService: string;
  downstreamService?: string;
  otelCollectorStatus: number;
}

// Built-in topology presets — used when advanced fields are empty
const BUILTIN_PRESETS: Record<
  ScenarioType,
  { sourceService: string; targetService: string; downstreamService: string; route: string }
> = {
  HEALTHY: {
    sourceService: 'web-gateway',
    targetService: 'order-service',
    downstreamService: 'inventory-db',
    route: '/api/v1/orders',
  },
  DEGRADED: {
    sourceService: 'ingress-router',
    targetService: 'payment-service',
    downstreamService: 'ledger-db',
    route: '/v2/payments',
  },
  ANOMALY: {
    sourceService: 'api-gateway',
    targetService: 'checkout-service',
    downstreamService: 'payment-gateway',
    route: '/api/v1/checkout',
  },
};

const ACTION_CARDS: {
  scenario: ScenarioType;
  title: string;
  subtitle: string;
  description: string;
  count: number;
  errorRate: number;
  latencyMs: number;
  icon: React.ReactNode;
  colorClass: string;
  activeClass: string;
}[] = [
  {
    scenario: 'HEALTHY',
    title: 'Generate Live Traffic',
    subtitle: 'Normal · 35ms · 200 OK',
    description:
      'Stream healthy OTLP traces through your pipeline. Populates the service mesh graph with green, low-latency nodes and edges.',
    count: 15,
    errorRate: 0.0,
    latencyMs: 35,
    icon: <CheckCircle2 className="w-5 h-5" />,
    colorClass: 'text-emerald-400',
    activeClass: 'border-emerald-500 bg-emerald-950/20',
  },
  {
    scenario: 'DEGRADED',
    title: 'Simulate Latency Degradation',
    subtitle: 'High Latency · 750ms · P99 SLA breach',
    description:
      'Inject slow traces that push response times past SLA thresholds. Triggers anomaly detection and surfaces degradation warnings.',
    count: 20,
    errorRate: 0.12,
    latencyMs: 750,
    icon: <Activity className="w-5 h-5" />,
    colorClass: 'text-amber-400',
    activeClass: 'border-amber-500 bg-amber-950/20',
  },
  {
    scenario: 'ANOMALY',
    title: 'Trigger Cascading Failure',
    subtitle: 'Error Storm · 500 HTTP · RCA fired',
    description:
      'Fire a high-error-rate burst. Python RCA worker detects root cause, creates an incident, and it appears live in the sidebar.',
    count: 25,
    errorRate: 0.6,
    latencyMs: 350,
    icon: <Flame className="w-5 h-5" />,
    colorClass: 'text-red-400',
    activeClass: 'border-red-500 bg-red-950/20',
  },
];

export const TelemetryStudioModal: React.FC<TelemetryStudioModalProps> = ({
  isOpen,
  onClose,
  onTracesInjected,
  initialSourceService,
  initialTargetService,
  initialDownstreamService,
  initialRoute,
  initialProjectName,
  knownServices = [],
  topologyEdges = [],
  knownRoutes = {},
}) => {
  const [selectedScenario, setSelectedScenario] = useState<ScenarioType>('HEALTHY');
  const [advancedOpen, setAdvancedOpen] = useState(true);

  // Advanced fields — empty by default (uses built-in preset when blank)
  const [sourceService, setSourceService] = useState('');
  const [targetService, setTargetService] = useState('');
  const [downstreamService, setDownstreamService] = useState('');
  const [route, setRoute] = useState('');

  const chain = useMemo(() => suggestChain(topologyEdges), [topologyEdges]);
  const hints = useMemo(() => serviceHints(topologyEdges), [topologyEdges]);

  // real call path first; the built-in presets are only a last resort for an empty graph
  const defaultsFor = (scenario: ScenarioType) => chain
    ? {
        sourceService: chain.source,
        targetService: chain.target,
        downstreamService: chain.downstream ?? '',
        route: knownRoutes[chain.source]?.[0] ?? '/',
      }
    : BUILTIN_PRESETS[scenario];
  const defaults = defaultsFor(selectedScenario);

  const serviceOptions = useMemo(
    () => knownServices.map((s) => ({ value: s, hint: hints[s] })), [knownServices, hints]);

  const routeOptions = useMemo(() => {
    const own = knownRoutes[sourceService.trim() || defaults.sourceService];
    if (own?.length) return own.map((r) => ({ value: r }));
    return Object.entries(knownRoutes).flatMap(([svc, rs]) => rs.map((r) => ({ value: r, hint: svc })));
  }, [knownRoutes, sourceService, defaults.sourceService]);

  useEffect(() => {
    if (isOpen) {
      if (initialSourceService || initialTargetService) {
        setSourceService(initialSourceService || '');
        setTargetService(initialTargetService || '');
        setDownstreamService(initialDownstreamService || '');
        setRoute(initialRoute || '/api/v1/workload');
        setAdvancedOpen(true);
      }
    }
  }, [isOpen, initialSourceService, initialTargetService, initialDownstreamService, initialRoute]);

  const [loading, setLoading] = useState(false);
  const [isStreaming, setIsStreaming] = useState(false);
  const [streamCountdown, setStreamCountdown] = useState(0);
  const [logs, setLogs] = useState<string[]>([]);

  const streamIntervalRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const streamTimerRef = useRef<ReturnType<typeof setInterval> | null>(null);

  const addLog = (msg: string) => {
    const time = new Date().toLocaleTimeString();
    setLogs((prev) => [`[${time}] ${msg}`, ...prev.slice(0, 49)]);
  };

  const resolvePayload = (scenario: ScenarioType, count: number, errorRate: number) => {
    const preset = defaultsFor(scenario);
    return {
      sourceService: sourceService.trim() || preset.sourceService,
      targetService: targetService.trim() || preset.targetService,
      downstreamService: downstreamService.trim() || preset.downstreamService,
      route: route.trim() || preset.route,
      scenario,
      count,
      errorRate,
      latencyMs: ACTION_CARDS.find((c) => c.scenario === scenario)?.latencyMs,
    };
  };

  const executeInjection = async (
    scenario: ScenarioType,
    count: number,
    errorRate: number
  ): Promise<boolean> => {
    const payload = resolvePayload(scenario, count, errorRate);
    try {
      addLog(
        `Dispatching ${count} OTLP spans [${scenario}]: ${payload.sourceService} → ${payload.targetService} → ${payload.downstreamService}...`
      );
      const res = await apiRequest<InjectionResponse>('/telemetry/inject', {
        method: 'POST',
        body: JSON.stringify(payload),
      });
      addLog(
        `[ok] OTel Collector answered ${res.otelCollectorStatus}: ${res.tracesDispatched} traces dispatched, ${res.errorsInjected} errors injected -> Kafka 'otel.traces'.`
      );
      if (onTracesInjected) onTracesInjected();
      return true;
    } catch (err: any) {
      addLog(`[error] Injection failed: ${err.message ?? 'Network error'}`);
      return false;
    }
  };

  const handleAction = async (mode: 'batch' | 'stream') => {
    const card = ACTION_CARDS.find((c) => c.scenario === selectedScenario)!;
    if (mode === 'batch') {
      setLoading(true);
      await executeInjection(card.scenario, card.count, card.errorRate);
      setLoading(false);
    } else {
      if (isStreaming) {
        handleStopStream();
        return;
      }
      setIsStreaming(true);
      setStreamCountdown(10);
      addLog(`Starting 10s continuous stream for scenario: ${card.scenario}...`);
      executeInjection(card.scenario, 5, card.errorRate);
      streamIntervalRef.current = setInterval(() => {
        executeInjection(card.scenario, 5, card.errorRate);
      }, 1500);
      let remaining = 10;
      streamTimerRef.current = setInterval(() => {
        remaining -= 1;
        setStreamCountdown(remaining);
        if (remaining <= 0) {
          handleStopStream();
          addLog('Stream completed. Pipeline settled.');
        }
      }, 1000);
    }
  };

  const handleStopStream = () => {
    if (streamIntervalRef.current) clearInterval(streamIntervalRef.current);
    if (streamTimerRef.current) clearInterval(streamTimerRef.current);
    streamIntervalRef.current = null;
    streamTimerRef.current = null;
    setIsStreaming(false);
    setStreamCountdown(0);
  };

  useEffect(() => {
    return () => handleStopStream();
  }, []);

  if (!isOpen) return null;

  const selectedCard = ACTION_CARDS.find((c) => c.scenario === selectedScenario)!;

  return (
    <div className="fixed inset-0 z-50 bg-black/75 backdrop-blur-xs flex items-center justify-center p-4">
      <div className="bg-surface border border-border rounded-xl shadow-2xl w-full max-w-2xl overflow-hidden flex flex-col max-h-[90vh]">
        {/* Header */}
        <div className="px-6 py-4 border-b border-border flex items-center justify-between bg-surface/50">
          <div className="flex items-center gap-2.5">
            <div className="p-2 rounded-lg bg-primary/10 border border-primary/20 text-primary">
              <Zap className="w-5 h-5 animate-pulse" />
            </div>
            <div>
              <h2 className="text-base font-bold text-white tracking-wide flex items-center gap-2">
                Telemetry Traffic Studio
                <span className="text-[10px] font-mono font-medium px-2 py-0.5 rounded bg-emerald-950 text-emerald-400 border border-emerald-800/40">
                  OTLP v1.0
                </span>
                {initialProjectName && (
                  <span className="text-[10px] font-mono font-semibold px-2 py-0.5 rounded bg-primary/20 text-primary border border-primary/40">
                    Project: {initialProjectName}
                  </span>
                )}
              </h2>
              <p className="text-xs text-gray-400">
                One-click telemetry injection — no configuration required.
              </p>
            </div>
          </div>
          <button
            onClick={() => {
              handleStopStream();
              onClose();
            }}
            className="text-gray-400 hover:text-white transition p-1.5 rounded-lg hover:bg-gray-800 cursor-pointer"
          >
            <X className="w-5 h-5" />
          </button>
        </div>

        {/* Content Body */}
        <div className="p-6 overflow-y-auto space-y-4">
          {/* Action Cards */}
          <div className="grid grid-cols-3 gap-3">
            {ACTION_CARDS.map((card) => (
              <button
                key={card.scenario}
                type="button"
                onClick={() => setSelectedScenario(card.scenario)}
                className={`p-4 rounded-xl border text-left transition cursor-pointer group ${
                  selectedScenario === card.scenario
                    ? card.activeClass
                    : 'border-border bg-background hover:border-gray-600'
                }`}
              >
                <div className={`font-bold text-sm mb-1 ${card.colorClass}`}>{card.title}</div>
                <div className="text-[10px] text-gray-500 font-mono mb-2">{card.subtitle}</div>
                <p className="text-[11px] text-gray-400 leading-relaxed">{card.description}</p>
              </button>
            ))}
          </div>

          {/* Advanced Accordion */}
          <div className="border border-border rounded-lg">
            <button
              type="button"
              onClick={() => setAdvancedOpen((o) => !o)}
              className="w-full flex items-center justify-between px-4 py-2.5 bg-background hover:bg-surface/60 text-xs text-gray-400 font-semibold transition cursor-pointer"
            >
              <span className="flex items-center gap-1.5">
                {advancedOpen ? (
                  <ChevronDown className="w-3.5 h-3.5 text-primary" />
                ) : (
                  <ChevronRight className="w-3.5 h-3.5 text-primary" />
                )}
                Advanced: Custom Service Topology
                <span className="text-[10px] font-normal text-gray-600 ml-1">(Optional — overrides built-in preset)</span>
              </span>
              {(sourceService || targetService || downstreamService || route) && (
                <span className="text-[10px] px-1.5 py-0.5 rounded bg-primary/10 text-primary border border-primary/20">
                  Custom active
                </span>
              )}
            </button>

            {advancedOpen && (
              <div className="p-4 bg-background/50 border-t border-border space-y-3">
                <div className="grid grid-cols-3 gap-3">
                  {([
                    ['Source Service', sourceService, setSourceService, defaults.sourceService],
                    ['Target Service', targetService, setTargetService, defaults.targetService],
                    ['Downstream Peer', downstreamService, setDownstreamService, defaults.downstreamService || 'none'],
                  ] as const).map(([label, value, set, placeholder]) => (
                    <div key={label}>
                      <label className="text-[11px] font-semibold text-gray-400 mb-1 block">{label}</label>
                      <Combo value={value} onChange={set} options={serviceOptions} placeholder={placeholder}
                        emptyText="No services discovered yet. Type a name." />
                    </div>
                  ))}
                </div>
                <div>
                  <label className="text-[11px] font-semibold text-gray-400 mb-1 block">Inbound HTTP Route</label>
                  <Combo value={route} onChange={setRoute} options={routeOptions} placeholder={defaults.route}
                    emptyText="No routes captured yet. Real traffic through connected apps fills this list; you can also type one." />
                </div>
                <p className="text-[10px] text-gray-600">
                  Leave blank to use a real call path from the live topology. Synthetic traffic is flagged: it feeds the
                  graph and anomaly detection, but never creates findings.
                </p>
              </div>
            )}
          </div>

          {/* Pipeline Transmission Log */}
          <div>
            <div className="flex items-center justify-between mb-1.5 text-xs">
              <span className="font-bold text-gray-400 uppercase tracking-wider flex items-center gap-1">
                <Terminal className="w-3.5 h-3.5 text-primary" /> Pipeline Transmission Log
              </span>
              <span className="text-[10px] text-gray-500 font-mono">
                OTLP HTTP → OTel Collector → Kafka → Ingestion Core
              </span>
            </div>
            <div className="h-28 bg-black/90 border border-border rounded-lg p-2.5 font-mono text-[11px] text-emerald-400/90 overflow-y-auto space-y-1">
              {logs.length === 0 ? (
                <span className="text-gray-600">
                  Ready. Select a scenario card above and click inject to transmit telemetry.
                </span>
              ) : (
                logs.map((logLine, idx) => (
                  <div key={idx} className={logLine.includes('[error]') ? 'text-red-400' : ''}>
                    {logLine}
                  </div>
                ))
              )}
            </div>
          </div>
        </div>

        {/* Footer */}
        <div className="px-6 py-4 border-t border-border bg-surface/50 flex items-center justify-between">
          <div className="text-xs text-gray-400 font-mono">
            {isStreaming ? (
              <span className="text-emerald-400 flex items-center gap-1.5 font-semibold animate-pulse">
                <span className="w-2 h-2 rounded-full bg-emerald-400" />
                Streaming {selectedCard.scenario} ({streamCountdown}s remaining)
              </span>
            ) : (
              <span className="text-gray-600 text-[11px]">
                Selected: <span className={selectedCard.colorClass}>{selectedCard.scenario}</span>
                {' · '}
                {selectedCard.count} spans · {Math.round(selectedCard.errorRate * 100)}% error rate
              </span>
            )}
          </div>

          <div className="flex items-center gap-3">
            <button
              type="button"
              disabled={loading || isStreaming}
              onClick={() => handleAction('batch')}
              className="px-4 py-2 bg-background border border-border hover:border-gray-500 rounded-lg text-xs font-bold text-white transition flex items-center gap-1.5 cursor-pointer disabled:opacity-50"
            >
              <Send className="w-3.5 h-3.5 text-primary" />
              {loading ? 'Transmitting...' : 'Send Trace Batch'}
            </button>

            <button
              type="button"
              onClick={() => handleAction('stream')}
              className={`px-4 py-2 rounded-lg text-xs font-bold transition flex items-center gap-1.5 cursor-pointer ${
                isStreaming
                  ? 'bg-red-600 hover:bg-red-700 text-white'
                  : 'bg-primary hover:bg-primary/90 text-white shadow-lg shadow-primary/20'
              }`}
            >
              {isStreaming ? (
                <>
                  <Square className="w-3.5 h-3.5" /> Stop Stream
                </>
              ) : (
                <>
                  <Play className="w-3.5 h-3.5" /> Stream 10s Live Traffic
                </>
              )}
            </button>
          </div>
        </div>
      </div>
    </div>
  );
};
