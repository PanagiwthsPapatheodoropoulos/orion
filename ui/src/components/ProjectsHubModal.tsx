import React, { useCallback, useEffect, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { apiRequest } from '../api/client';
import { RUNTIME_HELP } from '../lib/help';
import { useEscape } from '../hooks/useEscape';
import { useUi } from './ui/Toaster';
import { copyText } from '../lib/clipboard';
import { ErrorState, Skeleton } from './ui/States';
import type { ForgetResult, Project } from '../lib/projects';
import {
  X, FolderGit2, FolderSearch, Folder, ChevronRight, ArrowUp, Plug, Copy, Check, AlertTriangle,
  Trash2, Terminal, Zap, Target, Server, RefreshCw, Layers,
} from 'lucide-react';

interface BrowseEntry { name: string; path: string; compose: boolean; runtime: string | null; }
interface BrowseResponse { path: string; hostPath: string; parent: string | null; entries: BrowseEntry[]; compose: boolean; runtime: string | null; truncated: boolean; crumbs: { name: string; path: string }[]; }
interface ServiceInfo { name: string; image: string | null; runtime: string; instrumentable: boolean; protectedService: boolean; collision: boolean; }
interface ComposeInfo { file: string; project: string; services: ServiceInfo[]; }
interface ScanResponse { hostPath: string; composeFiles: ComposeInfo[]; bareServices: ServiceInfo[]; warnings: string[]; }
interface LaunchCommand { service: string; runtime: string; powershell: string; bash: string; note: string; }
interface ApplyResponse { overlayFile: string; agentInstalled: boolean; upPowershell: string; upBash: string; commands: LaunchCommand[]; warnings: string[]; projectId: number | null; overlayPreview?: string | null; }
interface ConnectConfig { available: boolean; workspaceRoot: string; hostRoot: string; roots?: string[]; hint?: string; }
type NetworkMode = 'host-gateway' | 'orion-network';
interface LocalSetup { agentInstalled: boolean; installPowershell: string; installBash: string; undoPowershell: string; undoBash: string; warnings: string[]; }

const errMsg = (e: unknown) => (e instanceof Error ? e.message : 'Request failed');
const selectable = (s: ServiceInfo) => s.instrumentable && !s.protectedService;
const ua = typeof navigator !== 'undefined' ? navigator.userAgent : '';
const isWin = /Windows/i.test(ua);
const defaultNetwork: NetworkMode = /Linux/i.test(ua) && !/Android/i.test(ua) ? 'orion-network' : 'host-gateway';

const Badge: React.FC<{ kind: string }> = ({ kind }) => (
  <span
    title={RUNTIME_HELP[kind] ?? `${kind} project detected`}
    className={`text-[10px] font-mono px-1.5 py-0.5 rounded border cursor-help ${kind === 'compose' ? 'border-emerald-800/60 text-emerald-300' : 'border-border text-gray-400'}`}
  >{kind}</span>
);

const Code: React.FC<{ text: string }> = ({ text }) => {
  const [done, setDone] = useState(false);
  const { toast } = useUi();
  return (
    <div className="relative">
      <pre className="bg-black/70 border border-border rounded p-2 pr-10 text-[11px] text-emerald-300 overflow-x-auto whitespace-pre-wrap break-all">{text}</pre>
      <button type="button" onClick={async () => {
          if (await copyText(text)) { setDone(true); setTimeout(() => setDone(false), 1500); }
          else toast('error', 'Copy is blocked by the browser. Select the text and press Ctrl+C.');
        }}
        className="absolute top-1.5 right-1.5 p-1 rounded bg-background border border-border text-gray-400 hover:text-white cursor-pointer">
        {done ? <Check className="w-3 h-3 text-emerald-400" /> : <Copy className="w-3 h-3" />}
      </button>
    </div>
  );
};

interface Props {
  isOpen: boolean;
  onClose: () => void;
  initialTab?: 'projects' | 'add';
  isAdmin: boolean;
  canOperate: boolean;
  activeProjectScope: string | null;
  onScopeDashboard: (name: string | null) => void;
  onInspectLogs: (name: string) => void;
  onLaunchTelemetry: (p: Project) => void;
  onForgotten?: (incidentIds: string[], services: string[]) => void;
}

export const ProjectsHubModal: React.FC<Props> = ({
  isOpen, onClose, initialTab = 'projects', isAdmin, canOperate, activeProjectScope,
  onScopeDashboard, onInspectLogs, onLaunchTelemetry, onForgotten,
}) => {
  const qc = useQueryClient();
  const { confirm } = useUi();
  const [tab, setTab] = useState<'projects' | 'add'>('projects');
  const [config, setConfig] = useState<ConnectConfig | null>(null);
  const [browse, setBrowse] = useState<BrowseResponse | null>(null);
  const [selectedPath, setSelectedPath] = useState('.');
  const [scan, setScan] = useState<ScanResponse | null>(null);
  const [composeFile, setComposeFile] = useState('');
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [networkMode, setNetworkMode] = useState<NetworkMode>(defaultNetwork);
  const [installAgent, setInstallAgent] = useState(true);
  const [result, setResult] = useState<ApplyResponse | null>(null);
  const [busy, setBusy] = useState(false);
  const [browsing, setBrowsing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [local, setLocal] = useState<LocalSetup | null>(null);
  const [preview, setPreview] = useState<{ text: string; warnings: string[] } | null>(null);

  // a preview describes ONE selection: any change makes it stale
  useEffect(() => { setPreview(null); }, [selected, composeFile, networkMode, installAgent, scan]);

  const projects = useQuery<Project[]>({ queryKey: ['projects'], queryFn: () => apiRequest<Project[]>('/projects'), enabled: isOpen });
  const list = projects.data ?? [];

  const live = useQuery({
    queryKey: ['topology', 'connect-verify'],
    queryFn: () => apiRequest<{ nodes: string[] }>('/topology'),
    enabled: isOpen && !!result,
    refetchInterval: 3000,
  });

  const load = useCallback(async (p: string) => {
    setBrowsing(true); setError(null);
    try { setBrowse(await apiRequest<BrowseResponse>(`/connect/browse?path=${encodeURIComponent(p)}`)); }
    catch (e) { setError(errMsg(e)); }
    finally { setBrowsing(false); }
  }, []);

  useEffect(() => { if (isOpen) setTab(isAdmin && initialTab === 'add' ? 'add' : 'projects'); }, [isOpen, initialTab, isAdmin]);

  useEffect(() => {
    if (!isOpen) { setScan(null); setResult(null); setNotice(null); setError(null); return; }
    if (tab !== 'add' || !isAdmin) return;
    let cancelled = false;
    apiRequest<ConnectConfig>('/connect/config')
      .then((c) => { if (!cancelled) { setConfig(c); if (c.available) load(''); } })
      .catch((e) => { if (!cancelled) setError(errMsg(e)); });
    return () => { cancelled = true; };
  }, [isOpen, tab, isAdmin, load]);

  const refreshAll = () => ['projects', 'findings', 'incidents', 'topology'].forEach((k) => qc.invalidateQueries({ queryKey: [k] }));

  const servicesOf = (s: ScanResponse | null, file: string): ServiceInfo[] =>
    !s ? [] : s.composeFiles.length > 0 ? (s.composeFiles.find((c) => c.file === file)?.services ?? []) : s.bareServices;

  const pickCompose = (s: ScanResponse, file: string) => {
    setComposeFile(file);
    const svcs = servicesOf(s, file);
    setSelected(new Set(svcs.filter(selectable).map((x) => x.name)));
    setInstallAgent(svcs.some((x) => x.runtime === 'java'));
  };

  const scanFolder = async (rel: string) => {
    setBusy(true); setError(null); setResult(null); setNotice(null);
    try {
      const p = rel || '.';
      const res = await apiRequest<ScanResponse>('/connect/scan', { method: 'POST', body: JSON.stringify({ path: p }) });
      setSelectedPath(p); setScan(res); pickCompose(res, res.composeFiles[0]?.file ?? '');
    } catch (e) { setError(errMsg(e)); }
    finally { setBusy(false); }
  };

  const doApply = async () => {
    setBusy(true); setError(null);
    try {
      setResult(await apiRequest<ApplyResponse>('/connect/apply', {
        method: 'POST',
        body: JSON.stringify({ path: selectedPath, composeFile, services: [...selected], networkMode, installJavaAgent: installAgent }),
      }));
      refreshAll();
    } catch (e) { setError(errMsg(e)); }
    finally { setBusy(false); }
  };

  const doPreview = async () => {
    setBusy(true); setError(null);
    try {
      const r = await apiRequest<ApplyResponse>('/connect/apply', {
        method: 'POST',
        body: JSON.stringify({ path: selectedPath, composeFile, services: [...selected], networkMode, installJavaAgent: installAgent, dryRun: true }),
      });
      setPreview({
        text: r.overlayPreview ?? '# No overlay file for this selection: the services are started directly. The launch commands appear after Connect.',
        warnings: r.warnings,
      });
    } catch (e) { setError(errMsg(e)); }
    finally { setBusy(false); }
  };

  const prepareLocal = async () => {
    setBusy(true); setError(null);
    try { setLocal(await apiRequest<LocalSetup>('/connect/local-setup', { method: 'POST' })); }
    catch (e) { setError(errMsg(e)); }
    finally { setBusy(false); }
  };

  const forget = async (p: Project) => {
    const name = p.displayName || p.name;
    if (!(await confirm({
      title: `Forget '${name}'?`,
      message: 'Its findings, incidents, graph nodes and the generated overlay file are removed. Your own project files are not touched.',
      confirmLabel: 'Forget project', danger: true,
    }))) return;
    setBusy(true); setError(null);
    try {
      const res = await apiRequest<ForgetResult>(`/projects/${p.id}`, { method: 'DELETE' });
      onForgotten?.(res.forgotten?.incidentsResolved ?? [], res.forgotten?.services ?? []);
      refreshAll(); setResult(null); setScan(null);
      setNotice(`Forgot ${name}: ${res.forgotten?.findingsRemoved ?? 0} finding(s) removed, ${res.forgotten?.incidentsResolved?.length ?? 0} incident(s) closed. ${res.next ?? ''}`);
    } catch (e) { setError(errMsg(e)); }
    finally { setBusy(false); }
  };

  const rescan = (p: Project) => { if (!p.repoPath) return; setTab('add'); setResult(null); scanFolder(p.repoPath); };

  useEscape(isOpen, onClose);
  if (!isOpen) return null;
  const services = servicesOf(scan, composeFile);
  const crumbs = browse?.crumbs ?? [];
  const tabBtn = (id: 'projects' | 'add', label: string) => (
    <button type="button" onClick={() => setTab(id)}
      className={`px-3 py-1.5 text-xs font-bold rounded-lg cursor-pointer ${tab === id ? 'bg-primary text-white' : 'text-gray-400 hover:text-white'}`}>{label}</button>
  );

  return (
    <div className="orion-fade fixed inset-0 z-50 bg-black/80 flex items-center justify-center p-4"
      onMouseDown={(e) => { if (e.target === e.currentTarget) onClose(); }}>
      <div className="orion-pop bg-surface border border-border rounded-xl shadow-2xl w-full max-w-4xl max-h-[90vh] overflow-hidden flex flex-col">
        <div className="px-6 py-4 border-b border-border flex items-center justify-between gap-4">
          <div className="flex items-center gap-3">
            <div className="p-2 rounded-lg bg-primary/10 border border-primary/20 text-primary"><FolderGit2 className="w-5 h-5" /></div>
            <div>
              <h2 className="text-base font-bold text-white">Projects &amp; Apps</h2>
              <p className="text-xs text-gray-400">Pick a folder and ORION detects the services, wires OpenTelemetry and registers the project.</p>
            </div>
          </div>
          <div className="flex items-center gap-2">
            <div className="flex gap-1 border border-border rounded-lg p-0.5">
              {tabBtn('projects', `Projects (${list.length})`)}
              {isAdmin && tabBtn('add', 'Add app')}
            </div>
            <button onClick={onClose} className="text-gray-400 hover:text-white cursor-pointer"><X className="w-5 h-5" /></button>
          </div>
        </div>

        <div className="p-6 overflow-y-auto space-y-4">
          {error && <p className="text-xs text-red-400 bg-red-950/30 border border-red-800/40 rounded px-3 py-2">{error}</p>}
          {notice && <p className="text-xs text-emerald-300 bg-emerald-950/30 border border-emerald-800/40 rounded px-3 py-2">{notice}</p>}

          {/* projects */}
          {tab === 'projects' && (
            <div className="space-y-3">
              {activeProjectScope && (
                <div className="flex items-center justify-between p-3 rounded-lg bg-primary/10 border border-primary/30 text-xs">
                  <span className="flex items-center gap-2 text-primary font-semibold"><Target className="w-4 h-4" />
                    Topology, incidents and findings are scoped to <strong className="font-mono text-white">{activeProjectScope}</strong></span>
                  <button type="button" onClick={() => onScopeDashboard(null)} className="text-gray-400 hover:text-white underline cursor-pointer">Show everything</button>
                </div>
              )}
              {projects.isLoading && <Skeleton rows={2} height="h-28" label="Loading projects" />}
              {projects.isError && <ErrorState message="Could not load the projects." onRetry={() => projects.refetch()} />}
              {!projects.isLoading && !projects.isError && list.length === 0 && (
                <div className="p-8 border border-dashed border-border rounded-xl text-center space-y-3">
                  <p className="text-sm font-bold text-gray-300">No projects connected yet</p>
                  <p className="text-xs text-gray-500">Browse to a folder and ORION does the rest. No forms to fill in.</p>
                  {isAdmin && <button type="button" onClick={() => setTab('add')} className="px-4 py-2 bg-primary/20 border border-primary/40 text-primary rounded-lg text-xs font-bold cursor-pointer">+ Add your first app</button>}
                </div>
              )}
              {list.map((p) => {
                const scoped = activeProjectScope === p.name;
                return (
                  <div key={p.id} className={`bg-background border rounded-xl p-4 space-y-3 ${scoped ? 'border-primary shadow-md shadow-primary/10' : 'border-border'}`}>
                    <div className="flex items-start justify-between gap-3">
                      <div className="flex items-center gap-2.5 min-w-0">
                        <Layers className="w-4 h-4 text-primary shrink-0" />
                        <span className="text-sm font-bold text-white truncate">{p.displayName || p.name}</span>
                        <span className="text-[10px] font-mono px-2 py-0.5 rounded bg-surface border border-border text-gray-400">{p.name}</span>
                        <span className="text-[10px] font-mono px-2 py-0.5 rounded bg-emerald-950 text-emerald-400 border border-emerald-800/40">{p.status}</span>
                      </div>
                      {isAdmin && (
                        <button type="button" disabled={busy} onClick={() => forget(p)} title="Forget this project"
                          className="text-gray-500 hover:text-red-400 p-1 cursor-pointer disabled:opacity-50"><Trash2 className="w-4 h-4" /></button>
                      )}
                    </div>
                    {p.repoPath && <div className="text-[11px] font-mono text-gray-400 truncate" title={p.repoPath}>{p.repoPath}</div>}
                    {p.services.length > 0 && (
                      <div className="flex flex-wrap items-center gap-1.5">
                        <Server className="w-3 h-3 text-gray-500" />
                        {p.services.map((s) => <span key={s} className="text-[11px] font-mono px-2 py-0.5 rounded bg-surface border border-border text-gray-300">{s}</span>)}
                      </div>
                    )}
                    <div className="flex flex-wrap items-center gap-2 pt-2 border-t border-border">
                      <button type="button" onClick={() => onScopeDashboard(scoped ? null : p.name)}
                        title="Limit topology, incidents, findings and containers to this project"
                        className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-bold cursor-pointer border ${scoped ? 'border-red-500/50 text-red-400 bg-red-950/40' : 'border-border text-gray-200 hover:border-gray-500'}`}>
                        <Target className="w-3.5 h-3.5" />{scoped ? 'Unscope' : 'Scope dashboard'}
                      </button>
                      {canOperate && (
                        <button type="button" onClick={() => { onInspectLogs(p.name); onClose(); }}
                          className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-bold border border-emerald-500/40 text-emerald-400 cursor-pointer"><Terminal className="w-3.5 h-3.5" />Logs</button>
                      )}
                      {canOperate && (
                        <button type="button" onClick={() => { onLaunchTelemetry(p); onClose(); }}
                          className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-bold border border-primary/40 text-primary cursor-pointer"><Zap className="w-3.5 h-3.5" />Telemetry Studio</button>
                      )}
                      {isAdmin && p.repoPath && (
                        <button type="button" disabled={busy} onClick={() => rescan(p)}
                          title="Re-detect services in this folder (for example after adding one to docker-compose.yml)"
                          className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-bold border border-border text-gray-300 cursor-pointer disabled:opacity-50"><RefreshCw className="w-3.5 h-3.5" />Re-scan</button>
                      )}
                    </div>
                  </div>
                );
              })}
            </div>
          )}

          {/* add */}
          {tab === 'add' && isAdmin && (
            <>
              {config && !config.available && (
                <div className="p-3 rounded-lg bg-amber-950/40 border border-amber-800/50 text-xs text-amber-200 flex gap-2">
                  <AlertTriangle className="w-4 h-4 shrink-0" /><span>{config.hint || 'The workspace folder is not mounted.'}</span>
                </div>
              )}

              {!scan && !result && config?.available && (
                <div className="space-y-3">
                  <div className="flex items-center gap-1 flex-wrap text-xs font-mono bg-background border border-border rounded-lg px-3 py-2">
                    {crumbs.map((c, i) => (
                      <React.Fragment key={`${c.path}|${i}`}>
                        {i > 0 && <ChevronRight className="w-3 h-3 text-gray-600" />}
                        <button type="button" onClick={() => load(c.path)}
                          className={`hover:underline cursor-pointer ${i === 0 ? 'text-primary' : 'text-gray-200'}`}>{c.name}</button>
                      </React.Fragment>
                    ))}
                    <span className="ml-auto text-[10px] text-gray-500 truncate max-w-[45%]" title={browse?.hostPath}>{browse?.hostPath}</span>
                  </div>

                  <div className="flex items-center gap-2 flex-wrap">
                    <button type="button" disabled={browsing || browse?.parent == null} onClick={() => browse?.parent != null && load(browse.parent)}
                      className="flex items-center gap-1.5 px-3 py-1.5 border border-border rounded-lg text-xs text-gray-300 hover:text-white disabled:opacity-40 cursor-pointer"><ArrowUp className="w-3.5 h-3.5" /> Up</button>
                    <button type="button" disabled={busy || !browse || browse.path === '@'} onClick={() => browse && scanFolder(browse.path)}
                      className="flex items-center gap-1.5 px-3 py-1.5 bg-primary text-white rounded-lg text-xs font-bold disabled:opacity-50 cursor-pointer"><FolderSearch className="w-3.5 h-3.5" /> {busy ? 'Scanning...' : 'Select this folder'}</button>
                    {browse && (browse.compose || browse.runtime) && (
                      <span className="flex gap-1">{browse.compose && <Badge kind="compose" />}{browse.runtime && <Badge kind={browse.runtime} />}</span>
                    )}
                  </div>

                  {(config?.roots?.length ?? 1) < 4 && (
                    <p className="text-[11px] text-gray-500">
                      Project on another drive or folder? Docker only sees folders you mount: add{' '}
                      <code className="text-emerald-300">ORION_WORKSPACE_HOST_DIR_2=D:\Projects</code> (up to _4) to .env and run{' '}
                      <code className="text-emerald-300">docker compose up -d ingestion-core</code>.
                    </p>
                  )}
                  <p className="text-[11px] text-gray-500 flex flex-wrap items-center gap-x-4 gap-y-1">
                    <span className="flex items-center gap-1"><ChevronRight className="w-3 h-3" /> Click a folder name to open it and browse inside</span>
                    <span className="flex items-center gap-1"><Plug className="w-3 h-3 text-primary" /> "Select" scans that folder and connects it to ORION</span>
                  </p>

                  <div className="space-y-1">
                    {browsing && <p className="text-xs text-gray-500 font-mono">Loading...</p>}
                    {!browsing && browse && browse.entries.length === 0 && (
                      <p className="text-xs text-gray-500 border border-dashed border-border rounded p-3 text-center">No sub-folders here. Use "Select this folder" if the project is in this folder.</p>
                    )}
                    {!browsing && browse?.entries.map((e) => (
                      <div key={e.path} className="flex items-center gap-2 px-3 py-1.5 rounded border border-border bg-background hover:border-primary/60">
                        <button type="button" onClick={() => load(e.path)} title="Open this folder to browse its sub-folders"
                          className="group flex-1 min-w-0 flex items-center gap-2 text-left text-xs font-mono text-white cursor-pointer">
                          <Folder className="w-4 h-4 text-primary shrink-0" />
                          <span className="truncate group-hover:underline">{e.name}</span>
                          <ChevronRight className="w-3 h-3 ml-auto shrink-0 text-gray-600 group-hover:text-primary" />
                        </button>
                        {e.compose && <Badge kind="compose" />}
                        {e.runtime && <Badge kind={e.runtime} />}
                        <button type="button" disabled={busy || browse?.path === '@'} onClick={() => scanFolder(e.path)} title="Scan this folder and connect it to ORION telemetry"
                          className="flex items-center gap-1 text-[11px] px-2 py-1 rounded border border-primary/50 text-primary hover:border-primary disabled:opacity-50 cursor-pointer"><Plug className="w-3 h-3" /> Select</button>
                      </div>
                    ))}
                    {browse?.truncated && <p className="text-[10px] text-gray-500">Only the first 400 folders are shown. Open a sub-folder to narrow it down.</p>}
                  </div>
                </div>
              )}

              {!scan && !result && config?.available && (
                <div className="border border-border rounded-lg p-3 space-y-2">
                  <div className="text-xs font-bold text-white">Run Java apps from any IDE or terminal (one-time setup)</div>
                  <p className="text-[11px] text-gray-500">
                    Sets user environment variables so every Java process you start (IntelliJ, VS Code, Maven, Gradle, java -jar) reports to ORION while it is open.
                    Nothing changes when ORION is closed. Restart your IDE and terminals afterwards.
                  </p>
                  {!local ? (
                    <button type="button" disabled={busy} onClick={prepareLocal}
                      className="px-3 py-1.5 border border-primary/50 text-primary rounded-lg text-xs font-bold disabled:opacity-50 cursor-pointer">Prepare setup</button>
                  ) : (
                    <>
                      {local.warnings.map((w, i) => <p key={i} className="text-[11px] text-amber-300">{w}</p>)}
                      <Code text={isWin ? local.installPowershell : local.installBash} />
                      <p className="text-[11px] text-gray-500">To undo it:</p>
                      <Code text={isWin ? local.undoPowershell : local.undoBash} />
                    </>
                  )}
                </div>
              )}

              {scan && !result && (
                <div className="space-y-4">
                  <div className="flex items-center justify-between gap-2">
                    <span className="text-xs font-mono text-gray-300 truncate" title={scan.hostPath}>{scan.hostPath}</span>
                    <button type="button" onClick={() => setScan(null)} className="text-xs text-gray-400 hover:text-white underline cursor-pointer">Change folder</button>
                  </div>
                  {scan.warnings.map((w, i) => <p key={i} className="text-xs text-amber-300">{w}</p>)}
                  {(scan.composeFiles.length > 0 || scan.bareServices.length > 0) && (
                    <>
                      {scan.composeFiles.length > 1 && (
                        <div>
                          <label className="text-[11px] font-semibold text-gray-400 block mb-1">Compose file</label>
                          <select value={composeFile} onChange={(e) => pickCompose(scan, e.target.value)} className="w-full bg-background border border-border rounded px-2 py-1.5 text-xs text-white font-mono">
                            {scan.composeFiles.map((c) => <option key={c.file} value={c.file}>{c.file} ({c.project})</option>)}
                          </select>
                        </div>
                      )}
                      <div>
                        <label className="text-[11px] font-semibold text-gray-400 block mb-1">Services to monitor (detected automatically)</label>
                        <div className="space-y-1">
                          {services.map((s) => (
                            <label key={s.name} className={`flex items-center justify-between gap-2 px-3 py-1.5 rounded border text-xs ${selectable(s) ? 'border-border bg-background' : 'border-border/40 bg-background/40 opacity-60'}`}>
                              <span className="flex items-center gap-2">
                                <input type="checkbox" disabled={!selectable(s)} checked={selected.has(s.name)}
                                  onChange={(e) => setSelected((prev) => { const n = new Set(prev); if (e.target.checked) n.add(s.name); else n.delete(s.name); return n; })} />
                                <span className="font-mono text-white">{s.name}</span>
                              </span>
                              <span className="flex items-center gap-2 text-[10px] font-mono text-gray-500">
                                {s.protectedService ? 'ORION stack (protected)' : s.runtime === 'infra' ? 'infrastructure'
                                  : <><Badge kind={s.runtime} />{['java', 'node', 'python', 'dotnet'].includes(s.runtime) ? 'zero-code' : s.runtime === 'web' ? 'zero-code (ORION address)' : 'SDK needed'}</>}
                              </span>
                            </label>
                          ))}
                        </div>
                      </div>
                      {scan.composeFiles.length > 0 && (
                        <div className="grid grid-cols-2 gap-3">
                          <div>
                            <label className="text-[11px] font-semibold text-gray-400 block mb-1">Docker networking</label>
                            <select value={networkMode} onChange={(e) => setNetworkMode(e.target.value as NetworkMode)} className="w-full bg-background border border-border rounded px-2 py-1.5 text-xs text-white">
                              <option value="host-gateway">Docker Desktop (Windows / macOS)</option>
                              <option value="orion-network">Linux (join the ORION network)</option>
                            </select>
                          </div>
                          <label className="flex items-end gap-2 text-xs text-gray-300 pb-1.5">
                            <input type="checkbox" checked={installAgent} onChange={(e) => setInstallAgent(e.target.checked)} />
                            Install the OpenTelemetry Java agent (Java services)
                          </label>
                        </div>
                      )}
                      <div className="flex gap-2">
                        <button type="button" disabled={busy || selected.size === 0} onClick={doPreview}
                          title="Show exactly what ORION would write. Nothing is changed."
                          className="px-4 py-2.5 border border-border text-gray-200 hover:text-white rounded-lg text-sm font-bold disabled:opacity-50 cursor-pointer">
                          Preview changes
                        </button>
                        <button disabled={busy || selected.size === 0} onClick={doApply}
                          className="flex-1 py-2.5 bg-primary text-white rounded-lg text-sm font-bold disabled:opacity-50 cursor-pointer">
                          {busy ? 'Working...' : `Connect ${selected.size} service${selected.size === 1 ? '' : 's'}`}
                        </button>
                      </div>
                      {preview && (
                        <div className="space-y-2">
                          <div className="text-[11px] font-semibold text-gray-400">Preview only. Nothing was written to your project.</div>
                          {preview.warnings.map((w, i) => <p key={i} className="text-[11px] text-amber-300">{w}</p>)}
                          <Code text={preview.text} />
                        </div>
                      )}
                    </>
                  )}
                </div>
              )}

              {result && (
                <div className="space-y-4">
                  <div className="p-3 rounded-lg bg-emerald-950/30 border border-emerald-800/40 text-xs text-emerald-200">
                    Connected and registered. {result.overlayFile && <>Overlay written to <span className="font-mono">{result.overlayFile}</span>. </>}
                    {result.agentInstalled && 'Java agent installed. '}
                    Run the command below, use your app, and findings appear in the Findings tab within ~20 s.
                  </div>
                  {result.warnings.map((w, i) => <p key={i} className="text-xs text-amber-300">{w}</p>)}
                  <div className="space-y-1">
                    <div className="text-[11px] font-semibold text-gray-400">Telemetry check (updates every 3 s)</div>
                    {[...selected].map((n) => {
                      const ok = live.data?.nodes.includes(n);
                      return <div key={n} className={`text-xs font-mono ${ok ? 'text-emerald-300' : 'text-gray-500'}`}>{ok ? '[ok]' : '[..]'} {n} {ok ? 'is sending traces' : 'waiting for the first request'}</div>;
                    })}
                  </div>
                  {result.overlayFile && (
                    <div className="space-y-1">
                      <div className="text-[11px] font-semibold text-gray-400">
                        {(isWin ? result.upPowershell : result.upBash).includes('-f "')
                          ? 'Start your stack with this command (this folder cannot be merged automatically)'
                          : 'Run once to recreate the containers. Afterwards start the stack your usual way (IDE, docker compose up...): telemetry is merged automatically'}
                      </div>
                      <Code text={isWin ? result.upPowershell : result.upBash} />
                    </div>
                  )}
                  {result.commands.map((c) => (
                    <div key={c.service} className="space-y-1">
                      <div className="text-[11px] font-semibold text-gray-400 font-mono">
                        {c.service} ({c.runtime}) - {c.runtime === 'web' ? 'open your app here' : 'direct launch'}
                      </div>
                      {c.runtime === 'web' ? (
                        <a href={c.bash} target="_blank" rel="noreferrer"
                          className="block bg-black/70 border border-border rounded p-2 text-[11px] text-emerald-300 underline break-all">{c.bash}</a>
                      ) : <Code text={isWin ? c.powershell : c.bash} />}
                      <p className="text-[11px] text-gray-500">{c.note}</p>
                    </div>
                  ))}
                  <div className="pt-2 border-t border-border">
                    <button type="button" onClick={() => { setResult(null); setScan(null); setTab('projects'); }} className="text-xs text-primary hover:underline cursor-pointer">Done: back to projects</button>
                  </div>
                </div>
              )}
            </>
          )}
        </div>
      </div>
    </div>
  );
};
