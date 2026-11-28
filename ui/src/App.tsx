import { lazy, Suspense, useEffect, useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { initConfig, apiRequest, tryRefresh, setSessionExpiredHandler } from './api/client';
import { useIncidentSocket, IncidentAlert } from './hooks/useIncidentSocket';
import { LiveContext } from './hooks/useLive';
import { TelemetryBadge } from './components/TelemetryBadge';
import { TopologyGraph } from './components/TopologyGraph';
import { IncidentDrawer } from './components/IncidentDrawer';
const TelemetryStudioModal = lazy(() => import('./components/TelemetryStudioModal').then((m) => ({ default: m.TelemetryStudioModal })));
const ContainerLogsModal = lazy(() => import('./components/ContainerLogsModal').then((m) => ({ default: m.ContainerLogsModal })));
const ProjectsHubModal = lazy(() => import('./components/ProjectsHubModal').then((m) => ({ default: m.ProjectsHubModal })));
import type { Project } from './lib/projects';
import type { DependencyGraph, RouteMap } from './lib/studio';
import { inScope, scopeFor } from './lib/scope';
import { ErrorBoundary } from './components/ui/ErrorBoundary';
import { useUi } from './components/ui/Toaster';
import { HeaderButton } from './components/ui/HeaderButton';
import { EmptyState, ErrorState, Skeleton } from './components/ui/States';
import { LoginPage } from './pages/LoginPage';
import { layoutGraph } from './lib/layout';
import { Activity, LogOut, X, AlertTriangle, CheckCircle2, ChevronLeft, ChevronRight } from 'lucide-react';
import { FindingsPanel } from './components/FindingsPanel';
import { FindingDrawer } from './components/FindingDrawer';
const SettingsModal = lazy(() => import('./components/SettingsModal').then((m) => ({ default: m.SettingsModal })));
import { Finding, FINDINGS_KEY, fetchOpenFindings } from './lib/findings';

interface AuthUser { username: string; role: string; }
interface TopologyEdge { source: string; target: string; errorRate: number; errorCount: number; }

interface TelemetryPrefill {
  projectName: string;
  /** project name used to scope discovery (GET /topology/dependencies?project=...) */
  scopeName: string;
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
  const [incidentView, setIncidentView] = useState<'active' | 'resolved' | 'auto'>('active');
  const [sidebarOpen, setSidebarOpen] = useState(() => {
    try { return localStorage.getItem('orion.sidebar') !== 'closed'; } catch { return true; }
  });
  useEffect(() => {
    try { localStorage.setItem('orion.sidebar', sidebarOpen ? 'open' : 'closed'); } catch { /* storage blocked */ }
  }, [sidebarOpen]);

  const { toast } = useUi();
  const { incidents: liveIncidents, connected, remediationSeq, resolvedIds: socketResolved } = useIncidentSocket(!!user, (kind) => {
    // the server says WHAT changed; the browser refetches only that
    if (kind === 'findings' || kind === 'autoresolved' || kind === 'remediation' || kind === 'resync') queryClient.invalidateQueries({ queryKey: FINDINGS_KEY });
    if (kind === 'autoresolved') {
      toast('info', 'Findings that stopped appearing were moved to Findings > Ignored (auto-ignored). They come back to Open if the problem returns.');
    }
    if (kind === 'projects' || kind === 'resync') {
      ['projects', 'topology', 'topology-dependencies', 'topology-routes'].forEach((k) => queryClient.invalidateQueries({ queryKey: [k] }));
    }
    if (kind === 'incidents' || kind === 'remediation' || kind === 'resync') queryClient.invalidateQueries({ queryKey: ['incidents'] });
    if (kind === 'topology' || kind === 'resync') queryClient.invalidateQueries({ queryKey: ['topology'] });
    if (kind === 'system' || kind === 'resync') queryClient.invalidateQueries({ queryKey: ['system-status'] });
    if (kind === 'topology') {   // spans are flowing: refresh the "last span" snapshot now and then, not on every event
      const st = queryClient.getQueryState(['system-status']);
      if (!st || Date.now() - st.dataUpdatedAt > 30_000) queryClient.invalidateQueries({ queryKey: ['system-status'] });
    }
  });
  const liveValue = useMemo(() => ({ connected, remediationSeq }), [connected, remediationSeq]);

  useEffect(() => {
    // session lost (refresh failed): drop cached data and show the login page, no full reload
    setSessionExpiredHandler(() => {
      queryClient.clear();
      setSelectedIncident(null); setSelectedFinding(null); setFocusService(null); setActiveProjectScope(null);
      setUser(null);
    });
    return () => setSessionExpiredHandler(null);
  }, [queryClient]);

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

  const { data: hydratedIncidents, isLoading: incidentsLoading, isError: incidentsError, refetch: refetchIncidents } = useQuery({
    queryKey: ['incidents'],
    queryFn: () => apiRequest<IncidentAlert[]>('/incidents?limit=200'),
    enabled: !!user,
    refetchInterval: connected ? false : 15_000,
  });

  const { data: resolvedIncidents = [] } = useQuery({
    queryKey: ['incidents', 'resolved'],
    queryFn: () => apiRequest<IncidentAlert[]>('/incidents?status=RESOLVED&limit=200'),
    enabled: !!user && incidentView !== 'active',
  });

  const { data: runtimeConfig } = useQuery({
    queryKey: ['config'],
    queryFn: () => apiRequest<{ appName: string; telemetryStudio?: boolean; otlpHttpPort?: string; otlpGrpcPort?: string }>('/config'),
    enabled: !!user,
  });

  const { data: projects = [] } = useQuery<Project[]>({
    queryKey: ['projects'],
    queryFn: () => apiRequest<Project[]>('/projects'),
    enabled: !!user,
  });

  const { data: thresholds } = useQuery({
    queryKey: ['thresholds'],
    queryFn: () => apiRequest<Record<string, { errorRateThreshold: number; p99LatencyThresholdMs: number; windowSeconds: number }>>('/admin/thresholds'),
    enabled: !!user,
    staleTime: 60_000,
  });

  const { data: topology } = useQuery({
    queryKey: ['topology'],
    queryFn: () => apiRequest<{
      nodes: string[];
      edges: TopologyEdge[];
      serviceStats?: Record<string, { calls: number; errorRate: number; p99Ms: number }>;
    }>('/topology'),
    refetchInterval: connected ? false : 15_000,   // pushed by the server; polling is only the fallback while the socket is down
    enabled: !!user,
  });

  const studioProject = telemetryPrefill?.scopeName ?? activeProjectScope ?? '';
  const studioQuery = studioProject ? `?project=${encodeURIComponent(studioProject)}` : '';

  const { data: knownRoutes = {} } = useQuery({
    queryKey: ['topology-routes', studioProject],
    queryFn: () => apiRequest<RouteMap>(`/topology/routes${studioQuery}`),
    enabled: !!user && isStudioOpen,   // only needed while the Studio is open
    staleTime: 30_000,
  });

  const { data: dependencyGraph } = useQuery({
    queryKey: ['topology-dependencies', studioProject],
    queryFn: () => apiRequest<DependencyGraph>(`/topology/dependencies${studioQuery}`),
    enabled: !!user && isStudioOpen,
    staleTime: 15_000,
  });

  const { data: openFindings = [] } = useQuery({
    queryKey: [...FINDINGS_KEY, 'open'],
    queryFn: fetchOpenFindings,
    enabled: !!user,
    refetchInterval: connected ? false : 30_000,
  });

  const { data: systemStatus, dataUpdatedAt: statusFetchedAt } = useQuery({
    queryKey: ['system-status'],
    queryFn: () => apiRequest<{ lastSpanAt: number | null; now: number; dependencies?: Record<string, boolean> }>('/system/status'),
    enabled: !!user,
    refetchInterval: connected ? false : 10_000,
  });

  const scopeServices = useMemo(() => scopeFor(activeProjectScope, projects), [activeProjectScope, projects]);

  // stable references: the Studio runs effects on these, so a new array per render would loop
  const studioServices = useMemo(() => [...new Set([
    ...projects.filter((p) => !studioProject || p.name === studioProject).flatMap((p) => p.services),
    ...(topology?.nodes ?? []),
  ])], [projects, studioProject, topology]);
  const studioEdges = useMemo(() => topology?.edges ?? [], [topology]);

  const scopedFindings = useMemo(
    () => openFindings.filter((f) => inScope(f.service, scopeServices)),
    [openFindings, scopeServices]);

  const allIncidents = useMemo(() => {
    const seen = new Set<string>();
    const out: IncidentAlert[] = [];
    const listed = new Set((hydratedIncidents ?? []).map((i) => i.incident_id));
    // a pushed incident that the server no longer lists as OPEN was closed meanwhile (missed event): drop it.
    // Brand-new ones get 2 minutes to reach the list (the index behind it is eventually consistent).
    const stale = (i: IncidentAlert) => !!hydratedIncidents && !listed.has(i.incident_id) && Date.now() - Date.parse(i.created_at) > 120_000;
    for (const i of [...liveIncidents.filter((x) => !stale(x)), ...(hydratedIncidents ?? [])]) {
      if (seen.has(i.incident_id) || resolvedIds.has(i.incident_id) || socketResolved.has(i.incident_id)) continue;
      seen.add(i.incident_id);
      out.push(i);
    }
    return out;
  }, [liveIncidents, hydratedIncidents, resolvedIds, socketResolved]);

  // Scoped incidents based on selected project
  const displayedIncidents = useMemo(
    () => (scopeServices
      ? allIncidents.filter((inc) =>
          [inc.root_cause_service, inc.trigger_service, ...(inc.impacted_services ?? [])].some((s) => inScope(s, scopeServices)))
      : allIncidents),
    [allIncidents, scopeServices]);

  const scopedResolved = useMemo(
    () => (scopeServices
      ? resolvedIncidents.filter((inc) =>
          [inc.root_cause_service, inc.trigger_service, ...(inc.impacted_services ?? [])].some((s) => inScope(s, scopeServices)))
      : resolvedIncidents),
    [resolvedIncidents, scopeServices]);
  const shownIncidents = incidentView === 'active' ? displayedIncidents
    : incidentView === 'auto' ? scopedResolved.filter((i) => i.resolved_by === 'SYSTEM')
    : scopedResolved.filter((i) => i.resolved_by !== 'SYSTEM');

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
    const fromFindings = scopedFindings.filter((f) => f.source === 'INFRA' && f.type !== 'CONFIG_ISSUE').map((f) => f.service);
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

  /** Everything that belongs to the previous session. */
  const resetView = () => {
    setSelectedIncident(null); setSelectedFinding(null); setFocusService(null); setActiveProjectScope(null);
    setResolvedIds(new Set());
    setIsSettingsOpen(false); setIsStudioOpen(false); setIsLogsOpen(false); setIsProjectsOpen(false);
  };

  const handleLogout = async () => {
    try {
      await apiRequest('/auth/logout', { method: 'POST' });
    } catch {
      // ignore
    } finally {
      queryClient.clear();   // the next person to sign in must never see this user's cached data
      resetView();
      setUser(null);
    }
  };

  const handleLogin = (u: AuthUser) => {
    queryClient.clear();
    resetView();
    setUser(u);
  };

  const flowEdges = useMemo(() => scoped.edges.map((e) => ({
    id: `e-${e.source}->${e.target}`,     // stable: the poll order of the edges changes, the identity must not
    source: e.source,
    target: e.target,
    errorRate: e.errorRate,
  })), [scoped]);

  // dagre depends only on the SHAPE of the graph. The counters change every poll; the layout must not.
  const shapeKey = useMemo(
    () => [...scoped.nodes].sort().join('\u0000') + '\u0001' + scoped.edges.map((e) => `${e.source}>${e.target}`).sort().join('\u0000'),
    [scoped]);
  const positions = useMemo(
    () => layoutGraph(scoped.nodes, flowEdges),
    [shapeKey]);   // eslint-disable-line react-hooks/exhaustive-deps

  const flowNodes = useMemo(() => {
    const stats = topology?.serviceStats ?? {};
    return scoped.nodes.map((name) => {
      const s = stats[name];
      return {
        id: name,
        position: positions[name] ?? { x: 0, y: 0 },
        data: { name, p99Ms: s?.p99Ms, errorRate: s?.errorRate },
      };
    });
  }, [topology, scoped, positions]);

  const severityByService = useMemo(() => {
    const rank: Record<string, number> = { LOW: 1, MEDIUM: 2, HIGH: 3, CRITICAL: 4 };
    const out: Record<string, string> = {};
    for (const f of scopedFindings) {
      if (f.type === 'CONFIG_ISSUE') continue;   // a config warning is not a runtime failure: do not paint the node red
      if (!out[f.service] || rank[f.severity] > rank[out[f.service]]) out[f.service] = f.severity;
    }
    return out;
  }, [scopedFindings]);

  if (checkingAuth) return null;
  if (!user) return <LoginPage onLoginSuccess={handleLogin} />;

  const canOperate = user.role !== 'ROLE_VIEWER';
  const isAdmin = user.role === 'ROLE_ADMIN';
  const urgentFindings = visibleFindings.filter((f) => f.severity === 'CRITICAL' || f.severity === 'HIGH').length;
  const downDeps = Object.entries(systemStatus?.dependencies ?? {}).filter(([, up]) => !up).map(([name]) => name);



  return (
    <LiveContext.Provider value={liveValue}>
    <div className="flex h-screen w-screen bg-background text-gray-100 flex-col">
      <header className="orion-topbar relative z-20 h-13 shrink-0 border-b border-border px-5 flex items-center justify-between gap-4">
        <div className="flex items-center gap-4 min-w-0">
          <div className="flex items-center gap-2.5 shrink-0">
            <span className="inline-flex h-7 w-7 items-center justify-center rounded-md border border-slate-700 bg-slate-900 text-blue-400">
              <Activity className="w-4 h-4" aria-hidden="true" />
            </span>
            <span className="font-display font-semibold text-base tracking-tight text-slate-100 whitespace-nowrap">
              {runtimeConfig?.appName ?? 'ORION'}
            </span>
          </div>

          <span className="hidden md:block h-4 w-px bg-slate-800 shrink-0" aria-hidden="true" />

          <nav aria-label="Workspace navigation" className="flex items-center gap-1 overflow-x-auto">
            <HeaderButton
              label="Projects"
              badge={projects.length}
              title="Projects catalog and repositories"
              onClick={() => { setHubTab(isAdmin && projects.length === 0 ? 'add' : 'projects'); setIsProjectsOpen(true); }}
            />
            {canOperate && (
              <HeaderButton
                label="Logs"
                title="Read container logs"
                onClick={() => { setInitialLogFilter(activeProjectScope ?? undefined); setIsLogsOpen(true); }}
              />
            )}
            {canOperate && runtimeConfig?.telemetryStudio !== false && (
              <HeaderButton
                label="Telemetry Studio"
                title="Open the Telemetry Traffic Studio"
                onClick={() => { setTelemetryPrefill(null); setIsStudioOpen(true); }}
              />
            )}
            <HeaderButton
              label="Settings"
              title="Alert thresholds and remediation policy"
              onClick={() => setIsSettingsOpen(true)}
            />
          </nav>

          {activeProjectScope && (
            <div className="flex items-center gap-1.5 rounded-md border border-slate-700 bg-slate-900 px-2 py-1 text-xs font-mono text-slate-200 shrink-0">
              <span className="text-slate-400">Scope:</span>
              <strong>{activeProjectScope}</strong>
              <button
                type="button"
                onClick={() => setActiveProjectScope(null)}
                className="text-slate-400 hover:text-white ml-0.5 p-0.5 rounded cursor-pointer"
                title="Clear project scope filter"
                aria-label="Clear project scope filter"
              >
                <X className="w-3 h-3" aria-hidden="true" />
              </button>
            </div>
          )}
        </div>

        <div className="flex items-center gap-3 text-xs shrink-0">
          {downDeps.length > 0 && (
            <span className="flex items-center gap-1.5 text-red-300 bg-red-950 border border-red-800 px-2.5 py-1 rounded-md text-[11px] font-medium"
              title="ingestion-core cannot reach these dependencies">
              <AlertTriangle className="w-3.5 h-3.5 text-red-400" aria-hidden="true" /> {downDeps.join(', ').toUpperCase()} down
            </span>
          )}
          <TelemetryBadge
            connected={connected}
            lastSpanAt={systemStatus?.lastSpanAt ?? null}
            serverNow={systemStatus?.now ?? 0}
            fetchedAt={statusFetchedAt}
          />

          <span className="h-4 w-px bg-slate-800" aria-hidden="true" />

          <div className="flex items-center gap-2">
            <span className="text-xs font-medium text-slate-300">{user.username}</span>
            <button
              type="button"
              onClick={handleLogout}
              className="flex items-center justify-center rounded-md p-1.5 text-slate-400 hover:bg-slate-800 hover:text-red-300 transition-colors cursor-pointer"
              title="Sign out of ORION"
              aria-label="Sign out of ORION"
            >
              <LogOut className="w-4 h-4" aria-hidden="true" />
            </button>
          </div>
        </div>
      </header>

      <div className="flex flex-1 overflow-hidden">
        <div className="flex-1 min-w-0 p-2">
          <ErrorBoundary fallback={<div className="h-full flex items-center justify-center text-muted-foreground text-sm">Failed to render service mesh topology graph. Check network logs.</div>}>
            <TopologyGraph
              key={activeProjectScope ?? 'all'}   // re-fit the view when the project scope changes
              httpPort={runtimeConfig?.otlpHttpPort}
              grpcPort={runtimeConfig?.otlpGrpcPort}
              nodes={flowNodes}
              edges={flowEdges}
              severity={severityByService}
              thresholds={thresholds}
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

        <div className="relative flex shrink-0">
          <button
            type="button"
            onClick={() => setSidebarOpen((o) => !o)}
            title={sidebarOpen ? 'Hide the side panel' : 'Show incidents and findings'}
            aria-label={sidebarOpen ? 'Hide side panel' : 'Show side panel'}
            className="orion-sidebar-toggle"
          >
            {sidebarOpen ? <ChevronRight className="w-3.5 h-3.5" /> : <ChevronLeft className="w-3.5 h-3.5" />}
            {!sidebarOpen && urgentFindings + displayedIncidents.length > 0 && (
              <span className="orion-sidebar-toggle__badge">{urgentFindings + displayedIncidents.length}</span>
            )}
          </button>
          <aside className={`bg-surface overflow-hidden transition-[width] duration-300 ease-out ${sidebarOpen ? 'w-84 border-l border-border' : 'w-0'}`}>
            <div className="h-full min-h-0 w-84 overflow-y-auto p-4">
          {focusService && (
            <div className="mb-2 flex items-center justify-between text-[11px] font-mono bg-primary/15 border border-primary/40 text-primary px-2 py-1 rounded">
              <span>Service: <strong>{focusService}</strong></span>
              <button onClick={() => setFocusService(null)} className="cursor-pointer hover:text-white"><X className="w-3 h-3" /></button>
            </div>
          )}
          <div className="grid grid-cols-2 mb-3 rounded-md border border-slate-800 bg-background p-1 gap-1 text-xs font-medium">
            <button
              type="button"
              onClick={() => setSidebarTab('incidents')}
              aria-pressed={sidebarTab === 'incidents'}
              className={`py-1.5 rounded transition-colors cursor-pointer ${sidebarTab === 'incidents' ? 'bg-slate-800 text-slate-100 border border-slate-700' : 'text-slate-400 hover:text-slate-100 border border-transparent'}`}
            >
              Incidents ({displayedIncidents.length})
            </button>
            <button
              type="button"
              onClick={() => setSidebarTab('findings')}
              aria-pressed={sidebarTab === 'findings'}
              className={`py-1.5 rounded transition-colors flex items-center justify-center gap-1.5 cursor-pointer ${sidebarTab === 'findings' ? 'bg-slate-800 text-slate-100 border border-slate-700' : 'text-slate-400 hover:text-slate-100 border border-transparent'}`}
            >
              <span>Findings ({visibleFindings.length}{focusService ? ` / ${scopedFindings.length}` : ''})</span>
              {urgentFindings > 0 && (
                <span className="px-1.5 py-0.5 rounded bg-red-950 border border-red-800 text-red-300 font-mono text-[10px]">
                  {urgentFindings}
                </span>
              )}
            </button>
          </div>

          {sidebarTab === 'findings' ? (
            <FindingsPanel
              enabled={!!user}
              scope={findingsScope}
              prefixMatch={!focusService}
              canOperate={canOperate}
              focusLabel={focusService}
              totalInProject={scopedFindings.length}
              onShowAll={() => setFocusService(null)}
              onSelect={(f) => { setSelectedIncident(null); setSelectedFinding(f); }}
            />
          ) : (
            <div className="space-y-3">
              <div className="flex gap-1 text-[11px] font-medium">
                {(['active', 'resolved', 'auto'] as const).map((v) => (
                  <button key={v} type="button" onClick={() => setIncidentView(v)}
                    className={`px-2.5 py-1 rounded-md transition-colors cursor-pointer ${incidentView === v ? 'bg-slate-800 text-slate-100 border border-slate-700' : 'border border-transparent text-slate-400 hover:text-slate-100 hover:bg-slate-800/50'}`}>
                    {v === 'active' ? 'Active' : v === 'resolved' ? 'Resolved' : 'Auto-closed'}
                  </button>
                ))}
              </div>
              {incidentView === 'active' && displayedIncidents.length === 0 && incidentsLoading ? (
                <Skeleton rows={3} label="Loading incidents" />
              ) : incidentView === 'active' && displayedIncidents.length === 0 && incidentsError ? (
                <ErrorState message="Could not load incidents. Anything shown here may be out of date." onRetry={() => refetchIncidents()} />
              ) : shownIncidents.length === 0 ? (
                <EmptyState
                  icon={<CheckCircle2 className="w-6 h-6 text-emerald-400" />}
                  title={incidentView === 'resolved'
                    ? 'No incidents resolved by a person.'
                    : incidentView === 'auto'
                      ? 'No auto-closed incidents.'
                      : activeProjectScope ? `No active anomalies detected for '${activeProjectScope}'.` : 'No active anomalies detected.'}
                  hint={incidentView === 'auto'
                    ? 'Incidents whose services stopped breaching thresholds close themselves and stay here.'
                    : incidentView === 'resolved'
                      ? 'Incidents you resolved stay here.'
                      : 'Service mesh is operating within SLA thresholds.'}
                />
              ) : (
                shownIncidents.map((alert) => (
                  <div
                    key={alert.incident_id}
                    onClick={() => { setSelectedFinding(null); setSelectedIncident(alert); }}
                    className="orion-rise orion-lift p-3 bg-background border border-danger/40 hover:border-danger rounded-md cursor-pointer shadow-sm"
                  >
                    <div className="flex justify-between items-center">
                      <span className="font-bold text-xs text-danger">{alert.root_cause_service}</span>
                      <span className="text-[10px] text-gray-400 font-mono">{(Number(alert.confidence) * 100).toFixed(0)}% AI Confidence</span>
                    </div>
                    <p className="text-xs text-gray-300 mt-1 line-clamp-2">{alert.summary}</p>
                    <div className="mt-2 text-[10px] text-gray-500 font-mono flex justify-between">
                      <span>{alert.incident_id}</span>
                      <span className={`font-semibold ${alert.resolved_by === 'SYSTEM' ? 'text-sky-400' : alert.status === 'RESOLVED' ? 'text-emerald-400' : 'text-amber-400'}`}>
                        {alert.resolved_by === 'SYSTEM' ? 'AUTO-CLOSED' : (alert.status ?? 'OPEN')}
                      </span>
                    </div>
                  </div>
                ))
              )}
            </div>
          )}
            </div>
          </aside>
        </div>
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

      <Suspense fallback={null}>
      <SettingsModal isOpen={isSettingsOpen} onClose={() => setIsSettingsOpen(false)} isAdmin={isAdmin} canOperate={canOperate} services={topology?.nodes ?? []} />

      <TelemetryStudioModal
        isOpen={isStudioOpen}
        topologyEdges={studioEdges}
        dependencyGraph={dependencyGraph}
        knownRoutes={knownRoutes}
        knownServices={studioServices}
        onClose={() => {
          setIsStudioOpen(false);
          setTelemetryPrefill(null);
        }}
        initialProjectName={telemetryPrefill?.projectName ?? activeProjectScope ?? undefined}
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
          // no invented names or routes: the Studio picks them from what ORION discovered for this project
          setTelemetryPrefill({ projectName: proj.displayName || proj.name, scopeName: proj.name });
          setIsStudioOpen(true);
        }}
        onForgotten={handleForgotten}
      />
      </Suspense>
    </div>
    </LiveContext.Provider>
  );
}
