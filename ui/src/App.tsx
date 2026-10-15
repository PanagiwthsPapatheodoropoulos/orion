import { useEffect, useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { initConfig, apiRequest, tryRefresh } from './api/client';
import { useIncidentSocket, IncidentAlert } from './hooks/useIncidentSocket';
import { TopologyGraph } from './components/TopologyGraph';
import { IncidentDrawer } from './components/IncidentDrawer';
import { TelemetryStudioModal } from './components/TelemetryStudioModal';
import { ContainerLogsModal } from './components/ContainerLogsModal';
import { ProjectsHubModal } from './components/ProjectsHubModal';
import type { Project } from './lib/projects';
import { inScope, scopeFor } from './lib/scope';
import { ErrorBoundary } from './components/ui/ErrorBoundary';
import { LoginPage } from './pages/LoginPage';
import { layoutGraph } from './lib/layout';
import { Activity, Wifi, WifiOff, LogOut, UserCheck, Zap, Terminal, FolderGit2, Target, X, Bug, Plug, SlidersHorizontal, AlertTriangle } from 'lucide-react';
import { FindingsPanel } from './components/FindingsPanel';
import { FindingDrawer } from './components/FindingDrawer';
import { SettingsModal } from './components/SettingsModal';
import { Finding, FINDINGS_KEY, fetchOpenFindings } from './lib/findings';

interface AuthUser { username: string; role: string; bypass?: boolean; }
interface TopologyEdge { source: string; target: string; errorRate: number; errorCount: number; }

interface TelemetryPrefill {
  projectName: string;
  source: string;
  target: string;
  downstream?: string;
  route?: string;
}

export default function App() {
  const queryClient = useQueryClient();
  const [user, setUser] = useState<AuthUser | null>(null);
  const [checkingAuth, setCheckingAuth] = useState(true);
  const [selectedIncident, setSelectedIncident] = useState<IncidentAlert | null>(null);
  const [isStudioOpen, setIsStudioOpen] = useState(false);
  const [isLogsOpen, setIsLogsOpen] = useState(false);
  const [isProjectsOpen, setIsProjectsOpen] = useState(false);
  const [activeProjectScope, setActiveProjectScope] = useState<string | null>(null);
  const [initialLogFilter, setInitialLogFilter] = useState<string | undefined>(undefined);
  const [telemetryPrefill, setTelemetryPrefill] = useState<TelemetryPrefill | null>(null);

  const [sidebarTab, setSidebarTab] = useState<'incidents' | 'findings'>('incidents');
  const [selectedFinding, setSelectedFinding] = useState<Finding | null>(null);
  const [hubTab, setHubTab] = useState<'projects' | 'add'>('projects');
  const [isSettingsOpen, setIsSettingsOpen] = useState(false);
  const [focusService, setFocusService] = useState<string | null>(null);
  const [resolvedIds, setResolvedIds] = useState<Set<string>>(new Set());

  const { incidents: liveIncidents, connected } = useIncidentSocket(!!user, () => {
    queryClient.invalidateQueries({ queryKey: FINDINGS_KEY });
    queryClient.invalidateQueries({ queryKey: ['incidents'] });
  });

  useEffect(() => {
    initConfig()
      .then(async () => {
        try {
          return await apiRequest<AuthUser>('/auth/me');
        } catch {
          if (await tryRefresh()) return apiRequest<AuthUser>('/auth/me');
          throw new Error('unauthenticated');
        }
      })
      .then(setUser)
      .catch(() => setUser(null))
      .finally(() => setCheckingAuth(false));
  }, []);

  const { data: hydratedIncidents } = useQuery({
    queryKey: ['incidents'],
    queryFn: () => apiRequest<IncidentAlert[]>('/incidents'),
    enabled: !!user,
    refetchInterval: connected ? false : 15_000,
  });

  const { data: runtimeConfig } = useQuery({
    queryKey: ['config'],
    queryFn: () => apiRequest<{ appName: string; telemetryStudio?: boolean }>('/config'),
    enabled: !!user,
  });

  const { data: projects = [] } = useQuery<Project[]>({
    queryKey: ['projects'],
    queryFn: () => apiRequest<Project[]>('/projects'),
    enabled: !!user,
  });

  const { data: topology } = useQuery({
    queryKey: ['topology'],
    queryFn: () => apiRequest<{
      nodes: string[];
      edges: TopologyEdge[];
      serviceStats?: Record<string, { calls: number; errorRate: number; p99Ms: number }>;
    }>('/topology'),
    refetchInterval: 15_000,
    enabled: !!user,
  });

  const { data: knownRoutes = {} } = useQuery({
    queryKey: ['topology-routes'],
    queryFn: () => apiRequest<Record<string, string[]>>('/topology/routes'),
    enabled: !!user && isStudioOpen,   // only needed while the Studio is open
    staleTime: 30_000,
  });

  const { data: openFindings = [] } = useQuery({
    queryKey: [...FINDINGS_KEY, 'open'],
    queryFn: fetchOpenFindings,
    enabled: !!user,
    refetchInterval: 30_000,
  });

  const { data: systemStatus } = useQuery({
    queryKey: ['system-status'],
    queryFn: () => apiRequest<{ lastSpanAt: number | null; now: number; dependencies?: Record<string, boolean> }>('/system/status'),
    enabled: !!user,
    refetchInterval: 10_000,
  });

  const scopeServices = useMemo(() => scopeFor(activeProjectScope, projects), [activeProjectScope, projects]);

  const scopedFindings = useMemo(
    () => openFindings.filter((f) => inScope(f.service, scopeServices)),
    [openFindings, scopeServices]);

  // ONE filter for the tab badge and the panel list, so the two can never disagree
  const findingsScope = useMemo(
    () => (focusService ? [focusService.toLowerCase()] : scopeServices),
    [focusService, scopeServices]);
  const visibleFindings = useMemo(
    () => openFindings.filter((f) => inScope(f.service, findingsScope, !focusService)),
    [openFindings, findingsScope, focusService]);

  // scoped topology: the project's services plus their direct neighbours (databases, brokers, other callers)
  const scoped = useMemo(() => {
    // services that only appear through logs/crashes still get a node (red when they have urgent findings)
    const fromFindings = scopedFindings.filter((f) => f.source === 'INFRA').map((f) => f.service);
    const nodes = [...new Set([...(topology?.nodes ?? []), ...fromFindings])];
    const edges = topology?.edges ?? [];
    if (!scopeServices) return { nodes, edges };
    const keep = edges.filter((e) => inScope(e.source, scopeServices) || inScope(e.target, scopeServices));
    const ids = new Set(nodes.filter((n) => inScope(n, scopeServices)));
    keep.forEach((e) => { ids.add(e.source); ids.add(e.target); });
    return { nodes: [...ids], edges: keep };
  }, [topology, scopeServices, scopedFindings]);

  // A project was forgotten: hide its incidents and close anything that still points at it.
  const handleForgotten = (incidentIds: string[], services: string[]) => {
    if (incidentIds.length > 0) setResolvedIds((prev) => new Set([...prev, ...incidentIds]));
    const gone = new Set(services.map((s) => s.toLowerCase()));
    setSelectedFinding((f) => (f && gone.has(f.service.toLowerCase()) ? null : f));
    setSelectedIncident((i) => (i && gone.has(i.root_cause_service.toLowerCase()) ? null : i));
    setFocusService((s) => (s && gone.has(s.toLowerCase()) ? null : s));
    setActiveProjectScope((p) => (p && gone.has(p.toLowerCase()) ? null : p));
  };

  const handleLogout = async () => {
    try {
      await apiRequest('/auth/logout', { method: 'POST' });
    } catch {
      // ignore
    } finally {
      setUser(null);
    }
  };

  const flowEdges = useMemo(() => scoped.edges.map((e, idx) => ({
    id: `e-${e.source}-${e.target}-${idx}`,
    source: e.source,
    target: e.target,
    errorRate: e.errorRate,
    animated: e.errorCount > 0,
  })), [scoped]);

  const flowNodes = useMemo(() => {
    const ids = scoped.nodes;
    const pos = layoutGraph(ids, flowEdges);
    const stats = topology?.serviceStats ?? {};
    return ids.map((name) => {
      const s = stats[name];
      const label = s ? `${name}\n${s.p99Ms} ms p99 | ${(s.errorRate * 100).toFixed(1)}% err` : name;
      return { id: name, data: { label }, position: pos[name] };
    });
  }, [topology, scoped, flowEdges]);

  const severityByService = useMemo(() => {
    const rank: Record<string, number> = { LOW: 1, MEDIUM: 2, HIGH: 3, CRITICAL: 4 };
    const out: Record<string, string> = {};
    for (const f of scopedFindings) {
      if (!out[f.service] || rank[f.severity] > rank[out[f.service]]) out[f.service] = f.severity;
    }
    return out;
  }, [scopedFindings]);

  if (checkingAuth) return null;
  if (!user) return <LoginPage onLoginSuccess={setUser} />;

  const canOperate = user.role !== 'ROLE_VIEWER';
  const isAdmin = user.role === 'ROLE_ADMIN';
  const telemetryAgeSec = systemStatus?.lastSpanAt
    ? Math.max(0, Math.round((systemStatus.now - systemStatus.lastSpanAt) / 1000))
    : null;
  const urgentFindings = visibleFindings.filter((f) => f.severity === 'CRITICAL' || f.severity === 'HIGH').length;
  const downDeps = Object.entries(systemStatus?.dependencies ?? {}).filter(([, up]) => !up).map(([name]) => name);

  const allIncidents = [...liveIncidents, ...(hydratedIncidents ?? [])]
    .filter((v, i, arr) => arr.findIndex((x) => x.incident_id === v.incident_id) === i)
    .filter((v) => !resolvedIds.has(v.incident_id));

  // Scoped incidents based on selected project
  const displayedIncidents = scopeServices
    ? allIncidents.filter((inc) =>
        [inc.root_cause_service, inc.trigger_service, ...(inc.impacted_services ?? [])].some((s) => inScope(s, scopeServices)))
    : allIncidents;

  return (
    <div className="flex h-screen w-screen bg-background text-gray-100 flex-col">
      <header className="h-14 border-b border-border bg-surface px-6 flex items-center justify-between">
        <div className="flex items-center gap-3">
          <Activity className="w-6 h-6 text-primary animate-pulse" />
          <span className="font-bold text-lg tracking-wider">{runtimeConfig?.appName ?? 'ORION'}</span>
        </div>

        <div className="flex items-center gap-3 text-xs font-semibold">
          {/* Active Scope Pill */}
          {activeProjectScope && (
            <div className="flex items-center gap-1.5 bg-primary/15 border border-primary/40 text-primary px-2.5 py-1 rounded-lg text-xs font-mono">
              <Target className="w-3.5 h-3.5 text-primary animate-pulse" />
              <span>Project: <strong>{activeProjectScope}</strong></span>
              <button
                onClick={() => setActiveProjectScope(null)}
                className="hover:text-white ml-1 p-0.5 rounded cursor-pointer"
                title="Clear project scope filter"
              >
                <X className="w-3 h-3" />
              </button>
            </div>
          )}

          <button
            onClick={() => setIsSettingsOpen(true)}
            className="flex items-center gap-1.5 bg-slate-800/60 border border-border hover:border-gray-400 text-gray-200 px-3 py-1.5 rounded-lg text-xs font-bold transition cursor-pointer"
            title="Alert thresholds and remediation policy"
          >
            <SlidersHorizontal className="w-3.5 h-3.5" />
            <span>Settings</span>
          </button>

          {/* Projects Button */}
          <button
            onClick={() => { setHubTab(isAdmin && projects.length === 0 ? 'add' : 'projects'); setIsProjectsOpen(true); }}
            className="flex items-center gap-1.5 bg-blue-950/40 border border-blue-500/40 hover:border-blue-500 text-blue-400 px-3 py-1.5 rounded-lg text-xs font-bold transition cursor-pointer shadow-sm hover:shadow-blue-900/20"
            title="Projects Catalog & Repositories"
          >
            <FolderGit2 className="w-3.5 h-3.5 text-blue-400" />
            <span>Projects &amp; Apps ({projects.length})</span>
          </button>

          {/* Container Logs Button (operators and admins: the endpoint is role-protected) */}
          {canOperate && (
            <button
              onClick={() => {
                setInitialLogFilter(activeProjectScope ?? undefined);
                setIsLogsOpen(true);
              }}
              className="flex items-center gap-1.5 bg-emerald-950/40 border border-emerald-500/40 hover:border-emerald-500 text-emerald-400 px-3 py-1.5 rounded-lg text-xs font-bold transition cursor-pointer shadow-sm hover:shadow-emerald-900/20"
              title="Inspect Live Container Flight Recorder Logs"
            >
              <Terminal className="w-3.5 h-3.5 text-emerald-400" />
              <span>Container Logs</span>
            </button>
          )}

          {/* Telemetry Studio Button */}
          {canOperate && runtimeConfig?.telemetryStudio !== false && (
            <button
              onClick={() => {
                setTelemetryPrefill(null);
                setIsStudioOpen(true);
              }}
              className="flex items-center gap-1.5 bg-primary/10 border border-primary/40 hover:border-primary text-primary px-3 py-1.5 rounded-lg text-xs font-bold transition cursor-pointer shadow-sm hover:shadow-primary/20"
              title="Open Telemetry Traffic Studio"
            >
              <Zap className="w-3.5 h-3.5 animate-pulse text-amber-400" />
              <span>Telemetry Studio</span>
            </button>
          )}

          {downDeps.length > 0 && (
            <span className="flex items-center gap-1.5 text-red-400 bg-red-950/40 border border-red-800/50 px-2 py-1 rounded-md"
              title="ingestion-core cannot reach these dependencies">
              <AlertTriangle className="w-3.5 h-3.5" /> {downDeps.join(', ').toUpperCase()} DOWN
            </span>
          )}
          <span
            className={`flex items-center gap-1.5 ${telemetryAgeSec == null ? 'text-gray-500' : telemetryAgeSec < 60 ? 'text-emerald-400' : 'text-amber-400'}`}
            title="Time since the last span reached ORION"
          >
            <Activity className="w-3.5 h-3.5" />
            {telemetryAgeSec == null ? 'NO TELEMETRY YET' : telemetryAgeSec < 60 ? 'TELEMETRY FLOWING' : `NO DATA ${Math.floor(telemetryAgeSec / 60)}m`}
          </span>
          <span className="flex items-center gap-1.5 text-gray-300">
            {connected ? <Wifi className="w-4 h-4 text-emerald-400" /> : <WifiOff className="w-4 h-4 text-red-400" />}
            {connected ? 'LIVE FEED ACTIVE' : 'DISCONNECTED'}
          </span>

          <span className="flex items-center gap-1.5 bg-background border border-border px-2.5 py-1 rounded-md text-gray-200">
            <UserCheck className="w-3.5 h-3.5 text-primary" />
            <span>{user.bypass ? 'local (no login)' : user.username}</span>
          </span>

          {!user.bypass && (
            <button
              onClick={handleLogout}
              className="flex items-center gap-1 text-gray-400 hover:text-red-400 transition cursor-pointer p-1 rounded"
              title="Sign out of ORION"
            >
              <LogOut className="w-4 h-4" />
            </button>
          )}
        </div>
      </header>

      <div className="flex flex-1 overflow-hidden">
        <div className="flex-1 p-4">
          <ErrorBoundary fallback={<div className="h-full flex items-center justify-center text-muted-foreground text-sm">Failed to render service mesh topology graph. Check network logs.</div>}>
            <TopologyGraph
              nodes={flowNodes}
              edges={flowEdges}
              severity={severityByService}
              onNodeClick={(id) => {
                const alert = displayedIncidents.find((i) => i.root_cause_service === id);
                if (alert) {
                  setSelectedFinding(null);
                  setSelectedIncident(alert);
                } else {
                  // no incident for this node: show its findings instead of doing nothing
                  setFocusService(id);
                  setSidebarTab('findings');
                }
              }}
            />
          </ErrorBoundary>
        </div>

        <aside className="w-84 border-l border-border bg-surface p-4 overflow-y-auto">
          {focusService && (
            <div className="mb-2 flex items-center justify-between text-[11px] font-mono bg-primary/15 border border-primary/40 text-primary px-2 py-1 rounded">
              <span>Service: <strong>{focusService}</strong></span>
              <button onClick={() => setFocusService(null)} className="cursor-pointer hover:text-white"><X className="w-3 h-3" /></button>
            </div>
          )}
          <div className="flex mb-3 rounded-lg border border-border overflow-hidden text-xs font-bold">
            <button
              onClick={() => setSidebarTab('incidents')}
              className={`flex-1 py-1.5 transition cursor-pointer ${sidebarTab === 'incidents' ? 'bg-primary text-white' : 'text-gray-400 hover:text-white'}`}
            >
              Incidents ({displayedIncidents.length})
            </button>
            <button
              onClick={() => setSidebarTab('findings')}
              className={`flex-1 py-1.5 transition flex items-center justify-center gap-1.5 cursor-pointer ${sidebarTab === 'findings' ? 'bg-primary text-white' : 'text-gray-400 hover:text-white'}`}
            >
              <Bug className="w-3 h-3" /> Findings ({visibleFindings.length}{focusService ? ` of ${scopedFindings.length}` : ''})
              {urgentFindings > 0 && <span className="px-1 rounded bg-red-600 text-white text-[9px]">{urgentFindings}</span>}
            </button>
          </div>

          {sidebarTab === 'findings' ? (
            <FindingsPanel
              enabled={!!user}
              scope={findingsScope}
              prefixMatch={!focusService}
              focusLabel={focusService}
              totalInProject={scopedFindings.length}
              onShowAll={() => setFocusService(null)}
              onSelect={(f) => { setSelectedIncident(null); setSelectedFinding(f); }}
            />
          ) : (
            <div className="space-y-3">
              {displayedIncidents.length === 0 ? (
                <div className="p-4 border border-dashed border-border rounded-lg text-center space-y-1 text-gray-400 text-xs">
                  <p className="font-semibold text-gray-300">
                    {activeProjectScope ? `No active anomalies detected for '${activeProjectScope}'.` : 'No active anomalies detected.'}
                  </p>
                  <p className="text-[10px] text-gray-500">Service mesh is operating within SLA thresholds.</p>
                </div>
              ) : (
                displayedIncidents.map((alert) => (
                  <div
                    key={alert.incident_id}
                    onClick={() => { setSelectedFinding(null); setSelectedIncident(alert); }}
                    className="p-3 bg-background border border-danger/40 hover:border-danger rounded-md cursor-pointer transition shadow-sm hover:shadow-red-900/20"
                  >
                    <div className="flex justify-between items-center">
                      <span className="font-bold text-xs text-danger">{alert.root_cause_service}</span>
                      <span className="text-[10px] text-gray-400 font-mono">{(Number(alert.confidence) * 100).toFixed(0)}% AI Confidence</span>
                    </div>
                    <p className="text-xs text-gray-300 mt-1 line-clamp-2">{alert.summary}</p>
                    <div className="mt-2 text-[10px] text-gray-500 font-mono flex justify-between">
                      <span>{alert.incident_id}</span>
                      <span className="text-amber-400 font-semibold">{alert.status ?? 'OPEN'}</span>
                    </div>
                  </div>
                ))
              )}
            </div>
          )}
        </aside>
      </div>

      <IncidentDrawer
        key={selectedIncident?.incident_id ?? 'empty'}
        incident={selectedIncident}
        onClose={() => setSelectedIncident(null)}
        canRemediate={canOperate}
        onOpenFinding={(f) => { setSelectedIncident(null); setSelectedFinding(f); }}
        onResolved={(id) => setResolvedIds((prev) => new Set(prev).add(id))}
      />

      <FindingDrawer
        key={selectedFinding?.id ?? 'no-finding'}
        finding={selectedFinding}
        onClose={() => setSelectedFinding(null)}
        canOperate={canOperate}
        isAdmin={isAdmin}
      />

      <SettingsModal isOpen={isSettingsOpen} onClose={() => setIsSettingsOpen(false)} isAdmin={isAdmin} canOperate={canOperate} services={topology?.nodes ?? []} />

      <TelemetryStudioModal
        isOpen={isStudioOpen}
        topologyEdges={topology?.edges ?? []}
        knownRoutes={knownRoutes}
        knownServices={[...new Set([
          ...projects.filter((p) => !activeProjectScope || p.name === activeProjectScope).flatMap((p) => p.services),
          ...(topology?.nodes ?? []),
        ])]}
        onClose={() => {
          setIsStudioOpen(false);
          setTelemetryPrefill(null);
        }}
        initialSourceService={telemetryPrefill?.source}
        initialTargetService={telemetryPrefill?.target}
        initialDownstreamService={telemetryPrefill?.downstream}
        initialRoute={telemetryPrefill?.route}
        initialProjectName={telemetryPrefill?.projectName}
        onTracesInjected={() => {
          queryClient.invalidateQueries({ queryKey: ['topology'] });
          queryClient.invalidateQueries({ queryKey: ['incidents'] });
        }}
      />

      <ContainerLogsModal
        isOpen={isLogsOpen}
        onClose={() => {
          setIsLogsOpen(false);
          setInitialLogFilter(undefined);
        }}
        initialProjectFilter={initialLogFilter}
        isAdmin={isAdmin}
      />

      <ProjectsHubModal
        isOpen={isProjectsOpen}
        onClose={() => setIsProjectsOpen(false)}
        initialTab={hubTab}
        isAdmin={isAdmin}
        canOperate={canOperate}
        activeProjectScope={activeProjectScope}
        onScopeDashboard={setActiveProjectScope}
        onInspectLogs={(name) => { setInitialLogFilter(name); setIsLogsOpen(true); }}
        onLaunchTelemetry={(proj) => {
          const svcs = proj.services || [];
          setTelemetryPrefill({
            projectName: proj.displayName || proj.name,
            source: svcs[0] || `${proj.name}-gateway`,
            target: svcs[1] || `${proj.name}-backend`,
            downstream: svcs.length > 2 ? svcs[2] : undefined,
            route: `/${proj.name}/api/v1/workload`,
          });
          setIsStudioOpen(true);
        }}
        onForgotten={handleForgotten}
      />
    </div>
  );
}
