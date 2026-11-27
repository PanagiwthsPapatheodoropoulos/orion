import React, { useState, useEffect, useMemo, useRef } from 'react';
import { apiRequest } from '../api/client';
import { Combo } from './ui/Combo';
import { useEscape } from '../hooks/useEscape';
import {
  DependencyGraph, Edge, RouteMap, Selection,
  graphFromEdges, getValidSources, getValidTargets, getValidDownstreams,
  primaryDownstream, reconcileSelection, routesFor,
} from '../lib/studio';
import {
  Zap, Activity, Flame, CheckCircle2, Terminal, X, Play, Square, Send, AlertTriangle,
} from 'lucide-react';

// Module-level constants: a new [] / {} on every render would re-run the effects below forever.
const EMPTY_SERVICES: string[] = [];
const EMPTY_EDGES: Edge[] = [];
const EMPTY_ROUTES: RouteMap = {};

interface TelemetryStudioModalProps {
  isOpen: boolean;
  onClose: () => void;
  onTracesInjected?: () => void;
  initialProjectName?: string;
  /** every service ORION knows about: only used when the dependency graph is still empty */
  knownServices?: string[];
  /** live topology edges: fallback when /topology/dependencies has nothing yet */
  topologyEdges?: Edge[];
  /** GET /api/topology/dependencies (compose files, env URLs, ports, live telemetry) */
  dependencyGraph?: DependencyGraph;
  /** GET /api/topology/routes (OpenAPI, source code, proxy configs, live traffic) */
  knownRoutes?: RouteMap;
}

type ScenarioType = 'HEALTHY' | 'DEGRADED' | 'ANOMALY';
type Tab = 'setup' | 'log';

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

const ACTION_CARDS: {
  scenario: ScenarioType;
  title: string;
  subtitle: string;
  description: string;
  count: number;
  errorRate: number;
  latencyMs: number;
  colorClass: string;
  activeClass: string;
  icon: React.ReactNode;
}[] = [
  {
    scenario: 'HEALTHY',
    title: 'Healthy traffic',
    subtitle: 'Normal | 35 ms | 200 OK',
    description: 'Healthy traces along the selected call path. Turns the graph green and proves the pipeline works.',
    count: 15, errorRate: 0.0, latencyMs: 35,
    colorClass: 'text-emerald-400', activeClass: 'border-emerald-500 bg-emerald-950/20',
    icon: <CheckCircle2 className="w-4 h-4" />,
  },
  {
    scenario: 'DEGRADED',
    title: 'Latency degradation',
    subtitle: 'Slow | 750 ms | p99 breach',
    description: 'Slow traces that push p99 past the SLA. Exercises anomaly detection and degradation warnings.',
    count: 20, errorRate: 0.12, latencyMs: 750,
    colorClass: 'text-amber-400', activeClass: 'border-amber-500 bg-amber-950/20',
    icon: <Activity className="w-4 h-4" />,
  },
  {
    scenario: 'ANOMALY',
    title: 'Cascading failure',
    subtitle: 'Error storm | HTTP 500 | RCA',
    description: 'A high-error burst. The RCA worker finds the root cause and the incident appears live in the sidebar.',
    count: 25, errorRate: 0.6, latencyMs: 350,
    colorClass: 'text-red-400', activeClass: 'border-red-500 bg-red-950/20',
    icon: <Flame className="w-4 h-4" />,
  },
];

const SOURCE_STYLE: Record<string, string> = {
  OpenAPI: 'border-emerald-700 text-emerald-300',
  Static: 'border-sky-700 text-sky-300',
  Proxy: 'border-violet-700 text-violet-300',
  Live: 'border-amber-700 text-amber-300',
};
const SOURCE_HELP: Record<string, string> = {
  OpenAPI: 'declared in an OpenAPI / Swagger file',
  Static: 'found in the source code (any language)',
  Proxy: 'found in a gateway / reverse-proxy config',
  Live: 'seen on real traffic in the last 24 h',
};

const selectCls =
  'w-full bg-surface border border-border rounded px-2.5 py-1.5 text-xs text-white font-mono focus:border-primary focus:outline-hidden transition disabled:opacity-50';

export const TelemetryStudioModal: React.FC<TelemetryStudioModalProps> = ({
  isOpen,
  onClose,
  onTracesInjected,
  initialProjectName,
  knownServices = EMPTY_SERVICES,
  topologyEdges = EMPTY_EDGES,
  dependencyGraph,
  knownRoutes = EMPTY_ROUTES,
}) => {
  const [tab, setTab] = useState<Tab>('setup');
  const [selectedScenario, setSelectedScenario] = useState<ScenarioType>('HEALTHY');
  const [sel, setSel] = useState<Selection>({ source: '', target: '', downstream: '' });
  const [route, setRoute] = useState('');
  const [routeTouched, setRouteTouched] = useState(false);   // true once the user picked / typed a route

  const [loading, setLoading] = useState(false);
  const [isStreaming, setIsStreaming] = useState(false);
  const [streamCountdown, setStreamCountdown] = useState(0);
  const [logs, setLogs] = useState<string[]>([]);

  const streamIntervalRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const streamTimerRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const injectingRef = useRef(false);

  // discovery-driven data

  // the server graph when it has content, otherwise the live topology edges
  const graph = useMemo<DependencyGraph>(() => {
    if (dependencyGraph && Object.keys(dependencyGraph.adjacency).length > 0) return dependencyGraph;
    return graphFromEdges(topologyEdges);
  }, [dependencyGraph, topologyEdges]);

  const sources = useMemo(() => getValidSources(graph, knownServices), [graph, knownServices]);
  const targets = useMemo(() => getValidTargets(sel.source, graph, knownServices), [sel.source, graph, knownServices]);
  const downstreams = useMemo(
    () => getValidDownstreams(sel.target, graph, knownServices, sel.source), [sel.target, graph, knownServices, sel.source]);
  const routeOptions = useMemo(() => routesFor(knownRoutes, sel.source), [knownRoutes, sel.source]);

  const routeInfo = useMemo(() => {
    const key = Object.keys(knownRoutes).find((k) => k.toLowerCase() === sel.source.toLowerCase());
    return key ? knownRoutes[key].find((r) => r.path === route) : undefined;
  }, [knownRoutes, sel.source, route]);

  const label = (n: string) => (graph.serviceTypes[n] ? `${n}  (${graph.serviceTypes[n].toLowerCase()})` : n);

  // keep every pick valid when the graph or the service list changes (no-op when nothing changed)
  useEffect(() => {
    if (!isOpen) return;
    setSel((prev) => {
      const next = reconcileSelection(graph, prev, knownServices);
      return next.source === prev.source && next.target === prev.target && next.downstream === prev.downstream ? prev : next;
    });
  }, [isOpen, graph, knownServices]);

  // auto-select the best discovered route, but never overwrite one the user chose
  useEffect(() => {
    if (routeTouched) return;
    setRoute(routeOptions[0]?.value ?? '');
  }, [routeOptions, routeTouched]);

  useEffect(() => { if (isOpen) setTab('setup'); }, [isOpen]);

  // the stream interval always reads the CURRENT selection, never the one from when it started
  const latest = useRef({ sel, route });
  latest.current = { sel, route };

  const ready = !!sel.source && !!sel.target;

  // handlers

  const onSource = (v: string) => {
    setSel(reconcileSelection(graph, { source: v, target: '', downstream: '' }, knownServices));
    setRouteTouched(false);   // routes belong to the source service: start from its discovered list
  };
  const onTarget = (v: string) =>
    setSel((p) => ({ ...p, target: v, downstream: primaryDownstream(v, graph, knownServices, p.source) }));
  const onDownstream = (v: string) => setSel((p) => ({ ...p, downstream: v }));
  const onRoute = (v: string) => { setRoute(v); setRouteTouched(true); };

  const addLog = (msg: string) => {
    const time = new Date().toLocaleTimeString();
    setLogs((prev) => [`[${time}] ${msg}`, ...prev.slice(0, 99)]);
  };

  const buildPayload = (scenario: ScenarioType, count: number, errorRate: number) => {
    const { sel: s, route: r } = latest.current;
    return {
      sourceService: s.source,
      targetService: s.target,
      downstreamService: s.downstream || undefined,
      route: r.trim() || '/',
      scenario,
      count,
      errorRate,
      latencyMs: ACTION_CARDS.find((c) => c.scenario === scenario)?.latencyMs,
    };
  };

  const executeInjection = async (scenario: ScenarioType, count: number, errorRate: number): Promise<boolean> => {
    const payload = buildPayload(scenario, count, errorRate);
    if (!payload.sourceService || !payload.targetService) {
      addLog('[error] Pick a source and a target service first.');
      return false;
    }
    try {
      addLog(`Dispatching ${count} OTLP traces [${scenario}]: ${payload.sourceService} -> ${payload.targetService}`
        + `${payload.downstreamService ? ' -> ' + payload.downstreamService : ''} ${payload.route}`);
      const res = await apiRequest<InjectionResponse>('/telemetry/inject', {
        method: 'POST',
        body: JSON.stringify(payload),
      });
      addLog(`[ok] Collector answered ${res.otelCollectorStatus}: ${res.tracesDispatched} traces, ${res.errorsInjected} errors injected.`);
      onTracesInjected?.();
      return true;
    } catch (err: any) {
      addLog(`[error] Injection failed: ${err?.message ?? 'Network error'}`);
      return false;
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

  const handleAction = async (mode: 'batch' | 'stream') => {
    const card = ACTION_CARDS.find((c) => c.scenario === selectedScenario)!;
    if (mode === 'batch') {
      setLoading(true);
      await executeInjection(card.scenario, card.count, card.errorRate);
      setLoading(false);
      return;
    }
    if (isStreaming) { handleStopStream(); return; }
    setIsStreaming(true);
    setStreamCountdown(10);
    addLog(`Starting 10 s stream for scenario ${card.scenario}...`);
    const tick = () => {
      if (injectingRef.current) return;   // the previous batch is still in flight: never pile requests up
      injectingRef.current = true;
      executeInjection(card.scenario, 5, card.errorRate)
        .then((ok) => { if (!ok) handleStopStream(); })
        .finally(() => { injectingRef.current = false; });
    };
    tick();
    streamIntervalRef.current = setInterval(tick, 1500);
    let remaining = 10;
    streamTimerRef.current = setInterval(() => {
      remaining -= 1;
      setStreamCountdown(remaining);
      if (remaining <= 0) {
        handleStopStream();
        addLog('Stream completed.');
      }
    }, 1000);
  };

  useEffect(() => () => handleStopStream(), []);

  const closeStudio = () => { handleStopStream(); onClose(); };
  useEscape(isOpen, closeStudio);

  if (!isOpen) return null;

  const selectedCard = ACTION_CARDS.find((c) => c.scenario === selectedScenario)!;
  const nothingDiscovered = sources.length === 0;

  const tabBtn = (id: Tab, text: string, badge?: number) => (
    <button
      type="button" role="tab" aria-selected={tab === id} onClick={() => setTab(id)}
      className={`px-4 py-2 text-xs font-bold border-b-2 -mb-px transition cursor-pointer flex items-center gap-1.5 ${
        tab === id ? 'border-primary text-white' : 'border-transparent text-gray-500 hover:text-gray-200'}`}
    >
      {text}
      {badge !== undefined && badge > 0 && <span className="px-1.5 rounded bg-white/10 text-[10px] font-mono">{badge}</span>}
    </button>
  );

  return (
    <div className="orion-fade fixed inset-0 z-50 bg-black/75 flex items-center justify-center p-4"
      onMouseDown={(e) => { if (e.target === e.currentTarget) closeStudio(); }}>
      <div className="orion-pop bg-surface border border-border rounded-xl shadow-2xl w-full max-w-2xl overflow-hidden flex flex-col max-h-[90vh]">

        {/* Header */}
        <div className="px-6 py-4 flex items-center justify-between bg-surface/50">
          <div className="flex items-center gap-2.5">
            <div className="p-2 rounded-lg bg-primary/10 border border-primary/20 text-primary">
              <Zap className="w-5 h-5" />
            </div>
            <div>
              <h2 className="text-base font-bold text-white tracking-wide flex items-center gap-2">
                Telemetry Traffic Studio
                {initialProjectName && (
                  <span className="text-[10px] font-mono font-semibold px-2 py-0.5 rounded bg-primary/20 text-primary border border-primary/40">
                    Project: {initialProjectName}
                  </span>
                )}
              </h2>
              <p className="text-xs text-gray-400">Synthetic traffic along a call path ORION discovered from your real apps.</p>
            </div>
          </div>
          <button onClick={closeStudio} className="text-gray-400 hover:text-white transition p-1.5 rounded-lg hover:bg-gray-800 cursor-pointer">
            <X className="w-5 h-5" />
          </button>
        </div>

        {/* Tabs */}
        <div role="tablist" className="px-6 border-b border-border flex">
          {tabBtn('setup', 'Setup')}
          {tabBtn('log', 'Transmission log', logs.length)}
        </div>

        {/* Body */}
        <div className="p-6 overflow-y-auto space-y-5">
          {tab === 'setup' && (
            <>
              {/* 1. scenario */}
              <section className="space-y-2">
                <h3 className="text-[11px] font-bold uppercase tracking-wider text-gray-400">1. Scenario</h3>
                <div className="grid grid-cols-3 gap-3">
                  {ACTION_CARDS.map((card) => (
                    <button
                      key={card.scenario} type="button" onClick={() => setSelectedScenario(card.scenario)}
                      className={`p-3 rounded-xl border text-left transition cursor-pointer ${
                        selectedScenario === card.scenario ? card.activeClass : 'border-border bg-background hover:border-gray-600'}`}
                    >
                      <div className={`font-bold text-xs mb-1 flex items-center gap-1.5 ${card.colorClass}`}>{card.icon}{card.title}</div>
                      <div className="text-[10px] text-gray-500 font-mono mb-1.5">{card.subtitle}</div>
                      <p className="text-[11px] text-gray-400 leading-relaxed">{card.description}</p>
                    </button>
                  ))}
                </div>
              </section>

              {/* 2. call path */}
              <section className="space-y-2">
                <h3 className="text-[11px] font-bold uppercase tracking-wider text-gray-400">2. Call path (from your project)</h3>

                {nothingDiscovered && (
                  <div className="flex items-start gap-2 p-3 rounded-lg bg-amber-950/30 border border-amber-800/50 text-xs text-amber-200">
                    <AlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
                    <span>No services discovered yet. Connect an app in Projects &amp; Apps or send some real traffic, then reopen this window.</span>
                  </div>
                )}

                <div className="grid grid-cols-3 gap-3">
                  <div>
                    <label className="text-[11px] font-semibold text-gray-400 mb-1 block">Source (caller)</label>
                    <select className={selectCls} value={sel.source} disabled={nothingDiscovered} onChange={(e) => onSource(e.target.value)}>
                      {sources.map((s) => <option key={s} value={s}>{label(s)}</option>)}
                    </select>
                  </div>
                  <div>
                    <label className="text-[11px] font-semibold text-gray-400 mb-1 block">Target (what it calls)</label>
                    <select className={selectCls} value={sel.target} disabled={targets.length === 0} onChange={(e) => onTarget(e.target.value)}>
                      {targets.length === 0 && <option value="">no callee found</option>}
                      {targets.map((s) => <option key={s} value={s}>{label(s)}</option>)}
                    </select>
                  </div>
                  <div>
                    <label className="text-[11px] font-semibold text-gray-400 mb-1 block">Downstream (optional)</label>
                    <select className={selectCls} value={sel.downstream} disabled={!sel.target} onChange={(e) => onDownstream(e.target.value)}>
                      {downstreams.map((s) => <option key={s || 'none'} value={s}>{s ? label(s) : 'none (endpoint only)'}</option>)}
                    </select>
                  </div>
                </div>

                <div>
                  <div className="flex items-center justify-between mb-1">
                    <label className="text-[11px] font-semibold text-gray-400">Inbound HTTP route of {sel.source || 'the source'}</label>
                    {routeTouched && routeOptions.length > 0 && (
                      <button type="button" onClick={() => setRouteTouched(false)}
                        className="text-[10px] text-primary hover:underline cursor-pointer">use discovered route</button>
                    )}
                  </div>
                  <Combo
                    value={route} onChange={onRoute} options={routeOptions}
                    placeholder={routeOptions.length ? 'pick a route' : '/ (none discovered)'}
                    emptyText="No routes discovered for this service yet. Type one, or leave empty to use /."
                  />
                  <div className="mt-1.5 flex flex-wrap items-center gap-1.5 text-[10px]">
                    {routeInfo ? (
                      <>
                        <span className="text-gray-500">found by:</span>
                        {routeInfo.sources.map((s) => (
                          <span key={s} title={SOURCE_HELP[s]} className={`px-1.5 py-0.5 rounded border font-mono cursor-help ${SOURCE_STYLE[s] ?? 'border-border text-gray-400'}`}>[{s}]</span>
                        ))}
                        {routeInfo.methods.length > 0 && <span className="text-gray-500 font-mono">{routeInfo.methods.join(', ')}</span>}
                      </>
                    ) : (
                      <span className="text-gray-600">
                        {routeOptions.length ? 'Custom route (not discovered).' : 'Nothing discovered: the studio will use /.'}
                      </span>
                    )}
                  </div>
                  <p className="mt-1 text-[10px] text-gray-600">
                    [OpenAPI] declared in an API spec | [Static] found in source code | [Proxy] found in a gateway config | [Live] seen on real traffic.
                  </p>
                </div>

                <div className="text-[11px] font-mono text-gray-400 bg-background border border-border rounded px-3 py-2 truncate">
                  {ready
                    ? `${sel.source} -> ${sel.target}${sel.downstream ? ' -> ' + sel.downstream : ''}   ${route.trim() || '/'}`
                    : 'Select a source and a target to enable injection.'}
                </div>
                <p className="text-[10px] text-gray-600">
                  Synthetic traffic is flagged: it feeds the graph and anomaly detection but never creates findings.
                </p>
              </section>
            </>
          )}

          {tab === 'log' && (
            <section className="space-y-2">
              <div className="flex items-center justify-between text-xs">
                <span className="font-bold text-gray-400 uppercase tracking-wider flex items-center gap-1">
                  <Terminal className="w-3.5 h-3.5 text-primary" /> Pipeline transmission log
                </span>
                <div className="flex items-center gap-3">
                  <span className="text-[10px] text-gray-500 font-mono">OTLP HTTP -&gt; Collector -&gt; Kafka -&gt; Ingestion Core</span>
                  {logs.length > 0 && (
                    <button type="button" onClick={() => setLogs([])} className="text-[10px] text-gray-400 hover:text-white underline cursor-pointer">clear</button>
                  )}
                </div>
              </div>
              <div className="h-72 bg-black/90 border border-border rounded-lg p-2.5 font-mono text-[11px] text-emerald-400/90 overflow-y-auto space-y-1">
                {logs.length === 0
                  ? <span className="text-gray-600">Nothing sent yet. Use the buttons below.</span>
                  : logs.map((l, i) => <div key={i} className={l.includes('[error]') ? 'text-red-400' : ''}>{l}</div>)}
              </div>
            </section>
          )}
        </div>

        {/* Footer */}
        <div className="px-6 py-4 border-t border-border bg-surface/50 flex items-center justify-between">
          <div className="text-xs font-mono">
            {isStreaming ? (
              <span className="text-emerald-400 flex items-center gap-1.5 font-semibold animate-pulse">
                <span className="w-2 h-2 rounded-full bg-emerald-400" />
                Streaming {selectedCard.scenario} ({streamCountdown}s left)
              </span>
            ) : (
              <span className="text-gray-600 text-[11px]">
                <span className={selectedCard.colorClass}>{selectedCard.scenario}</span>
                {' | '}{selectedCard.count} traces | {Math.round(selectedCard.errorRate * 100)}% errors
              </span>
            )}
          </div>

          <div className="flex items-center gap-3">
            <button
              type="button"
              disabled={!ready || loading || isStreaming}
              title={ready ? undefined : 'Select a source and a target service first'}
              onClick={() => { setTab('log'); handleAction('batch'); }}
              className="px-4 py-2 bg-background border border-border hover:border-gray-500 rounded-lg text-xs font-bold text-white transition flex items-center gap-1.5 cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed"
            >
              <Send className="w-3.5 h-3.5 text-primary" />
              {loading ? 'Transmitting...' : 'Send trace batch'}
            </button>

            <button
              type="button"
              disabled={!ready && !isStreaming}
              title={ready ? undefined : 'Select a source and a target service first'}
              onClick={() => { setTab('log'); handleAction('stream'); }}
              className={`px-4 py-2 rounded-lg text-xs font-bold transition flex items-center gap-1.5 cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed ${
                isStreaming ? 'bg-red-600 hover:bg-red-700 text-white' : 'bg-primary hover:bg-primary/90 text-white shadow-lg shadow-primary/20'}`}
            >
              {isStreaming
                ? <><Square className="w-3.5 h-3.5" /> Stop stream</>
                : <><Play className="w-3.5 h-3.5" /> Stream 10 s</>}
            </button>
          </div>
        </div>
      </div>
    </div>
  );
};
