import React, { useState, useEffect, useRef, useCallback, useMemo, useDeferredValue, memo } from 'react';
import {
  Terminal,
  X,
  RefreshCw,
  Search,
  Copy,
  Check,
  Download,
  Box,
  Layers,
  Circle,
  Play,
  Pause,
  Filter
} from 'lucide-react';

import { apiRequest } from '../api/client';
import { useEscape } from '../hooks/useEscape';
import { useUi } from './ui/Toaster';
import { copyText } from '../lib/clipboard';

interface ContainerInfo {
  Id: string;
  Names: string[];
  Image: string;
  State: string;
  Status: string;
  Labels?: Record<string, string>;
}

const MAX_LINES = 2000;
const RENDER_LIMIT = 500;   // the DOM only ever holds this many lines; copy / download still use everything fetched

interface LogRow { id: number; text: string; cls: string }
let logSeq = 0;             // stable keys: a line keeps its identity when older lines are dropped

const lineClass = (line: string): string => {
  if (/ERROR|Exception|fatal|Failed/.test(line)) return 'text-red-400';
  if (/WARN|Warning/.test(line)) return 'text-amber-400';
  if (/Started|ready|200 OK/.test(line)) return 'text-emerald-400';
  return 'text-gray-300';
};
const toRows = (lines: string[]): LogRow[] => lines.map((text) => ({ id: logSeq++, text, cls: lineClass(text) }));

const LogLine = memo(({ text, cls }: { text: string; cls: string }) => (
  <div className={`leading-relaxed whitespace-pre-wrap break-all ${cls}`}>{text}</div>
));
LogLine.displayName = 'LogLine';

interface ContainerLogsModalProps {
  isOpen: boolean;
  onClose: () => void;
  initialProjectFilter?: string;
  isAdmin?: boolean;
}

export const ContainerLogsModal: React.FC<ContainerLogsModalProps> = ({ isOpen, onClose, initialProjectFilter, isAdmin }) => {
  const [containers, setContainers] = useState<ContainerInfo[]>([]);
  const [selectedContainerId, setSelectedContainerId] = useState<string>('');
  const [logs, setLogs] = useState<LogRow[]>([]);
  const [loadingContainers, setLoadingContainers] = useState(false);
  const [loadingLogs, setLoadingLogs] = useState(false);
  const [tailCount, setTailCount] = useState<number>(100);
  const [searchQuery, setSearchQuery] = useState<string>('');
  const [isLiveStreaming, setIsLiveStreaming] = useState<boolean>(false);   // opt-in: the user presses Live
  const [copied, setCopied] = useState<boolean>(false);
  const [selectedProjectFilter, setSelectedProjectFilter] = useState<string>('all');
  const [unavailable, setUnavailable] = useState<string | null>(null);
  const [cleanup, setCleanup] = useState(false);
  const { toast, confirm } = useUi();
  const [showAll, setShowAll] = useState(false);
  const scopeAll = !!isAdmin && showAll;                 // the server enforces this too: only an admin can widen the scope
  const allQ = scopeAll ? 'all=true' : '';

  useEffect(() => {
    if (isOpen) setSelectedProjectFilter(initialProjectFilter ?? 'all');
  }, [initialProjectFilter, isOpen]);

  useEffect(() => {
    if (!isOpen || !isAdmin) { setCleanup(false); return; }
    apiRequest<{ cleanupEnabled: boolean }>('/containers/config').then((c) => setCleanup(c.cleanupEnabled)).catch(() => setCleanup(false));
  }, [isOpen, isAdmin]);

  const logContainerRef = useRef<HTMLDivElement>(null);
  const stickToBottom = useRef(true);
  const pollIntervalRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const cursorRef = useRef<string | null>(null);   // Docker "since" cursor returned by the server
  const genRef = useRef(0);                        // bumped by every full fetch: stale answers are dropped
  const inFlight = useRef(false);                  // polls never overlap

  const fetchContainers = useCallback(async () => {
    try {
      setLoadingContainers(true);
      const data = await apiRequest<ContainerInfo[]>(`/containers${allQ ? `?${allQ}` : ''}`);
      setContainers(data);
      setUnavailable(null);
      // never auto-pick a container: logs are read only after the user chooses one
      setSelectedContainerId((prev) => (prev && data.some((c) => c.Id === prev) ? prev : ''));
    } catch (err) {
      setContainers([]);
      setUnavailable(err instanceof Error && err.message.includes('404')
        ? 'Container inspection is only available in the Docker deployment.'
        : err instanceof Error && err.message.includes('403')
          ? 'Container logs are available to operators and admins only.'
          : err instanceof Error ? err.message : 'Container inspection unavailable');
    } finally {
      setLoadingContainers(false);
    }
  }, [allQ]);

  const fetchLogs = useCallback(async (containerId: string, tail: number, incremental = false) => {
    if (!containerId) return;
    if (incremental && (inFlight.current || !cursorRef.current)) return;
    const gen = incremental ? genRef.current : ++genRef.current;
    inFlight.current = true;
    try {
      if (!incremental) setLoadingLogs(true);
      const q = incremental ? `since=${encodeURIComponent(cursorRef.current!)}` : `tail=${tail}`;
      const res = await apiRequest<{ lines: string[]; cursor: string }>(`/containers/${containerId}/logs?${q}${allQ ? `&${allQ}` : ''}`);
      if (gen !== genRef.current) return;   // another container / tail was selected meanwhile
      cursorRef.current = res.cursor;
      setLogs((prev) => incremental
        ? (res.lines.length ? [...prev, ...toRows(res.lines)].slice(-MAX_LINES) : prev)   // no new lines: no re-render
        : toRows(res.lines));
    } catch (err) {
      if (!incremental && gen === genRef.current) {
        setLogs(toRows([`Error reading container logs: ${err instanceof Error ? err.message : String(err)}`]));
      }
    } finally {
      if (gen === genRef.current) {   // an answer for a replaced selection must not clear the state of the new one
        inFlight.current = false;
        if (!incremental) setLoadingLogs(false);
      }
    }
  }, [allQ]);

  // Initial load
  useEffect(() => {
    if (!isOpen) {
      if (pollIntervalRef.current) clearInterval(pollIntervalRef.current);
      return;
    }
    fetchContainers();
    const t = setInterval(() => { if (!document.hidden) fetchContainers(); }, 10_000); // keep state/status fresh while open
    return () => clearInterval(t);
  }, [isOpen, fetchContainers]);

  // Fetch logs when container or tail count changes
  useEffect(() => {
    cursorRef.current = null;   // new container or tail: start over
    genRef.current++;           // drops any answer still in flight for the previous selection
    inFlight.current = false;   // the dropped request can no longer release these itself
    setLoadingLogs(false);
    setLogs([]);
    if (isOpen && selectedContainerId) fetchLogs(selectedContainerId, tailCount);
  }, [isOpen, selectedContainerId, tailCount, fetchLogs]);

  // a project filter that hides the selected container also clears the selection
  useEffect(() => {
    if (!selectedContainerId || selectedProjectFilter === 'all') return;
    const sel = containers.find((c) => c.Id === selectedContainerId);
    if (!sel || (sel.Labels?.['com.docker.compose.project'] || 'standalone') !== selectedProjectFilter) {
      setSelectedContainerId('');
    }
  }, [selectedProjectFilter, containers, selectedContainerId]);

  // Auto-scroll to bottom of logs on new log arrival
  useEffect(() => {
    // follow the tail only while the reader is at the bottom; otherwise the poll steals the scroll position
    if (stickToBottom.current && logContainerRef.current) {
      logContainerRef.current.scrollTop = logContainerRef.current.scrollHeight;
    }
  }, [logs]);

  // Polling for live stream
  useEffect(() => {
    if (isOpen && isLiveStreaming && selectedContainerId) {
      pollIntervalRef.current = setInterval(() => {
        if (!document.hidden) fetchLogs(selectedContainerId, tailCount, true);
      }, 2500);
    } else {
      if (pollIntervalRef.current) clearInterval(pollIntervalRef.current);
    }
    return () => {
      if (pollIntervalRef.current) clearInterval(pollIntervalRef.current);
    };
  }, [isOpen, isLiveStreaming, selectedContainerId, tailCount, fetchLogs]);

  const handleCopyLogs = async () => {
    if (await copyText(logs.map((l) => l.text).join('\n'))) {
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } else {
      toast('error', 'Copy is blocked by the browser. Select the lines and press Ctrl+C.');
    }
  };

  const handleDownloadLogs = () => {
    const selected = containers.find((c) => c.Id === selectedContainerId);
    const name = selected ? selected.Names[0]?.replace(/^\//, '') : 'container';
    const blob = new Blob([logs.map((l) => l.text).join('\n')], { type: 'text/plain;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = `${name}-logs.txt`;
    link.click();
    URL.revokeObjectURL(url);
  };

  const isDead = (c: ContainerInfo) => ['exited', 'dead', 'created'].includes(c.State);

  const removeOne = async (c: ContainerInfo) => {
    const name = c.Names[0]?.replace(/^\//, '');
    if (!(await confirm({
      title: `Remove '${name}'?`,
      message: `This container is stopped (${c.Status}). It will be deleted from Docker.`,
      confirmLabel: 'Remove', danger: true,
    }))) return;
    try {
      await apiRequest(`/containers/${c.Id}${allQ ? `?${allQ}` : ''}`, { method: 'DELETE' });
      toast('success', `Removed ${name}`);
      fetchContainers();
    } catch (e) { toast('error', e instanceof Error ? e.message : 'Remove failed'); }
  };

  const pruneExited = async () => {
    const params = [selectedProjectFilter === 'all' ? '' : `project=${encodeURIComponent(selectedProjectFilter)}`, allQ].filter(Boolean);
    const scope = params.length ? `?${params.join('&')}` : '';
    const n = containers.filter((c) => isDead(c) && (selectedProjectFilter === 'all'
      || (c.Labels?.['com.docker.compose.project'] || 'standalone') === selectedProjectFilter)).length;
    if (n === 0) return;
    if (!(await confirm({
      title: `Remove ${n} stopped container${n === 1 ? '' : 's'}?`,
      message: `${selectedProjectFilter !== 'all' ? `Only containers of '${selectedProjectFilter}'.` : scopeAll ? 'Every stopped container on this Docker host.' : 'Stopped containers of your connected apps.'} Running containers and ORION itself are never touched.`,
      confirmLabel: 'Remove all', danger: true,
    }))) return;
    try {
      const r = await apiRequest<{ removed: string[]; failed: string[] }>(`/containers/prune${scope}`, { method: 'POST' });
      toast(r.failed.length ? 'info' : 'success', `Removed ${r.removed.length}${r.failed.length ? `, ${r.failed.length} failed` : ''}`);
      fetchContainers();
    } catch (e) { toast('error', e instanceof Error ? e.message : 'Prune failed'); }
  };

  const deferredQuery = useDeferredValue(searchQuery);
  const filtered = useMemo(() => {
    const q = deferredQuery.trim().toLowerCase();
    return q ? logs.filter((l) => l.text.toLowerCase().includes(q)) : logs;
  }, [logs, deferredQuery]);

  useEscape(isOpen, onClose);
  if (!isOpen) return null;

  // Group containers by project
  const projects = Array.from(
    new Set(containers.map((c) => c.Labels?.['com.docker.compose.project'] || 'standalone'))
  ).sort();

  const filteredContainers = containers.filter((c) => {
    if (selectedProjectFilter === 'all') return true;
    const proj = c.Labels?.['com.docker.compose.project'] || 'standalone';
    return proj === selectedProjectFilter;
  });

  const selectedContainer = containers.find((c) => c.Id === selectedContainerId);
  const containerDisplayName = selectedContainer
    ? selectedContainer.Names[0]?.replace(/^\//, '')
    : 'None';

  const visibleLogs = filtered.length > RENDER_LIMIT ? filtered.slice(-RENDER_LIMIT) : filtered;

  return (
    <div className="orion-fade fixed inset-0 z-50 bg-black/80 flex items-center justify-center p-4"
      onMouseDown={(e) => { if (e.target === e.currentTarget) onClose(); }}>
      <div className="orion-pop bg-surface border border-border rounded-xl shadow-2xl w-full max-w-5xl h-[88vh] overflow-hidden flex flex-col">
        {/* Header */}
        <div className="px-6 py-3.5 border-b border-border flex items-center justify-between bg-surface/60">
          <div className="flex items-center gap-3">
            <div className="p-2 rounded-lg bg-primary/10 border border-primary/20 text-primary">
              <Terminal className="w-5 h-5 text-emerald-400" />
            </div>
            <div>
              <div className="flex items-center gap-2">
                <h2 className="text-base font-bold text-white tracking-wide">
                  Live Container Flight Recorder
                </h2>
                <span className="text-[10px] font-mono px-2 py-0.5 rounded bg-emerald-950 text-emerald-400 border border-emerald-800/40">
                  Docker Daemon Live Stream
                </span>
              </div>
              <p className="text-xs text-gray-400">
                Logs and health of the apps you connected. Other containers on this Docker host are not listed.
              </p>
            </div>
          </div>

          <div className="flex items-center gap-2">
            <button
              onClick={() => {
                fetchContainers();
                if (selectedContainerId) fetchLogs(selectedContainerId, tailCount);
              }}
              title="Refresh containers and logs"
              className="p-1.5 rounded-lg border border-border bg-background hover:bg-surface text-gray-400 hover:text-white transition cursor-pointer"
            >
              <RefreshCw className={`w-4 h-4 ${loadingContainers || loadingLogs ? 'animate-spin' : ''}`} />
            </button>
            <button
              onClick={onClose}
              className="p-1.5 rounded-lg border border-border bg-background hover:bg-surface text-gray-400 hover:text-white transition cursor-pointer"
            >
              <X className="w-4 h-4" />
            </button>
          </div>
        </div>

        {/* Workspace: Sidebar (Container Selector) + Terminal Main View */}
        <div className="flex flex-1 overflow-hidden">
          {/* Left Sidebar: Container list */}
          <aside className="w-72 border-r border-border bg-background/50 flex flex-col">
            {/* Filter by compose project */}
            <div className="p-2.5 border-b border-border space-y-2">
              <div className="flex items-center justify-between text-xs text-gray-400 font-semibold">
                <span className="flex items-center gap-1.5">
                  <Layers className="w-3.5 h-3.5 text-primary" /> Project Filter
                </span>
                <span className="text-[10px] font-mono text-gray-500">{filteredContainers.length} total</span>
              </div>
              {isAdmin && cleanup && (
                <button type="button" onClick={pruneExited}
                  disabled={!filteredContainers.some(isDead)}
                  title="Remove all stopped containers (Exited 0 / 137, created, dead) in the current filter"
                  className="w-full text-[11px] py-1 rounded border border-red-800/60 text-red-300 hover:bg-red-950/40 disabled:opacity-40 cursor-pointer">
                  Prune exited ({filteredContainers.filter(isDead).length})
                </button>
              )}
              <div className="flex flex-wrap gap-1">
                <button
                  type="button"
                  onClick={() => setSelectedProjectFilter('all')}
                  className={`text-[11px] px-2 py-0.5 rounded font-mono transition cursor-pointer ${
                    selectedProjectFilter === 'all'
                      ? 'bg-primary text-white font-bold'
                      : 'bg-surface border border-border text-gray-400 hover:text-white'
                  }`}
                >
                  All ({containers.length})
                </button>
                {isAdmin && (
                  <label className="order-last flex basis-full cursor-pointer items-start gap-2 pt-1 text-[10px] text-gray-400">
                    <input type="checkbox" checked={showAll} onChange={(e) => setShowAll(e.target.checked)} className="mt-0.5" />
                    <span>Also show containers of apps I have <strong>not</strong> connected (admin only, whole Docker host)</span>
                  </label>
                )}
                {projects.map((proj) => (
                  <button
                    key={proj}
                    type="button"
                    onClick={() => setSelectedProjectFilter(proj)}
                    className={`text-[11px] px-2 py-0.5 rounded font-mono transition cursor-pointer ${
                      selectedProjectFilter === proj
                        ? 'bg-primary text-white font-bold'
                        : 'bg-surface border border-border text-gray-400 hover:text-white'
                    }`}
                  >
                    {proj}
                  </button>
                ))}
              </div>
            </div>

            {/* Container List */}
            <div className="flex-1 overflow-y-auto p-2 space-y-1.5">
              {filteredContainers.length === 0 ? (
                <div className="p-4 text-center text-xs text-gray-500">{unavailable ?? (scopeAll ? 'No containers found.' : 'No containers of connected apps. Connect an app under Projects & Apps first.')}</div>
              ) : (
                filteredContainers.map((c) => {
                  const name = c.Names[0]?.replace(/^\//, '');
                  const isRunning = c.State === 'running';
                  const isSelected = c.Id === selectedContainerId;
                  const project = c.Labels?.['com.docker.compose.project'] || 'standalone';

                  return (
                    <button
                      key={c.Id}
                      type="button"
                      onClick={() => setSelectedContainerId(c.Id)}
                      className={`w-full text-left p-2.5 rounded-lg border transition cursor-pointer flex flex-col gap-1 ${
                        isSelected
                          ? 'border-primary bg-primary/10 text-white'
                          : 'border-border/60 bg-surface/40 hover:bg-surface text-gray-400 hover:text-gray-200'
                      }`}
                    >
                      <div className="flex items-center justify-between">
                        <span className="font-bold text-xs font-mono truncate max-w-[170px]" title={name}>
                          {name}
                        </span>
                        <span className="flex items-center gap-1 text-[10px] font-mono">
                          <Circle
                            className={`w-2 h-2 fill-current ${
                              isRunning ? 'text-emerald-400' : 'text-gray-500'
                            }`}
                          />
                          <span className={isRunning ? 'text-emerald-400' : 'text-gray-500'}>
                            {c.State}
                          </span>
                        </span>
                      </div>
                      <div className="flex items-center justify-between text-[10px] text-gray-500 font-mono">
                        <span className="px-1.5 py-0.2 rounded bg-black/40 border border-border/40">
                          {project}
                        </span>
                        <span className="truncate max-w-[90px]" title={c.Status}>
                          {c.Status}
                        </span>
                      </div>
                    </button>
                  );
                })
              )}
            </div>
          </aside>

          {/* Main Terminal Body */}
          <main className="flex-1 flex flex-col bg-black/95">
            {/* Terminal Controls Bar */}
            <div className="px-4 py-2 border-b border-border/80 bg-surface/40 flex items-center justify-between gap-3 text-xs">
              <div className="flex items-center gap-2 font-mono">
                <Box className="w-4 h-4 text-primary" />
                <span className="font-bold text-white text-xs">{containerDisplayName}</span>
                {selectedContainer && (
                  <span className="text-[10px] text-gray-500">
                    ({selectedContainer.Id.substring(0, 12)})
                  </span>
                )}
              </div>

              <div className="flex items-center gap-2">
                {/* Search */}
                <div className="relative">
                  <Search className="w-3.5 h-3.5 text-gray-500 absolute left-2 top-2" />
                  <input
                    type="text"
                    placeholder="Filter logs..."
                    value={searchQuery}
                    onChange={(e) => setSearchQuery(e.target.value)}
                    className="bg-background border border-border rounded pl-7 pr-2 py-1 text-xs text-white font-mono placeholder:text-gray-600 focus:border-primary focus:outline-hidden w-40"
                  />
                  {searchQuery && (
                    <button
                      onClick={() => setSearchQuery('')}
                      className="absolute right-1.5 top-1.5 text-gray-500 hover:text-white"
                    >
                      <X className="w-3 h-3" />
                    </button>
                  )}
                </div>

                {/* Tail Count */}
                <div className="flex items-center gap-1 bg-background border border-border rounded p-0.5">
                  {[50, 100, 250, 500].map((num) => (
                    <button
                      key={num}
                      type="button"
                      onClick={() => setTailCount(num)}
                      className={`px-2 py-0.5 rounded text-[10px] font-mono transition cursor-pointer ${
                        tailCount === num
                          ? 'bg-primary text-white font-bold'
                          : 'text-gray-400 hover:text-white'
                      }`}
                    >
                      {num}
                    </button>
                  ))}
                </div>

                {/* Live stream toggle */}
                <button
                  type="button"
                  onClick={() => setIsLiveStreaming((prev) => !prev)}
                  disabled={!selectedContainerId}
                  className={`px-2.5 py-1 rounded text-xs font-semibold flex items-center gap-1.5 transition cursor-pointer border ${
                    isLiveStreaming
                      ? 'border-emerald-500/60 bg-emerald-950/40 text-emerald-400'
                      : 'border-border bg-background text-gray-400 hover:text-white'
                  }`}
                >
                  {isLiveStreaming ? (
                    <>
                      <Pause className="w-3 h-3" /> Live
                    </>
                  ) : (
                    <>
                      <Play className="w-3 h-3" /> Paused
                    </>
                  )}
                </button>

                {/* Copy logs */}
                <button
                  type="button"
                  onClick={handleCopyLogs}
                  title="Copy visible logs"
                  className="p-1 rounded bg-background border border-border text-gray-400 hover:text-white transition cursor-pointer"
                >
                  {copied ? <Check className="w-3.5 h-3.5 text-emerald-400" /> : <Copy className="w-3.5 h-3.5" />}
                </button>

                {isAdmin && cleanup && selectedContainer && isDead(selectedContainer) && (
                  <button type="button" onClick={() => removeOne(selectedContainer)} title="Remove this stopped container"
                    className="px-2 py-1 rounded border border-red-800/60 text-red-300 hover:bg-red-950/40 text-[11px] flex items-center gap-1 cursor-pointer">
                    <X className="w-3 h-3" /> Remove
                  </button>
                )}

                {/* Download logs */}
                <button
                  type="button"
                  onClick={handleDownloadLogs}
                  title="Download logs as text file"
                  className="p-1 rounded bg-background border border-border text-gray-400 hover:text-white transition cursor-pointer"
                >
                  <Download className="w-3.5 h-3.5" />
                </button>
              </div>
            </div>

            {/* Terminal Window */}
            <div
              ref={logContainerRef}
              onScroll={(e) => {
                const el = e.currentTarget;
                stickToBottom.current = el.scrollHeight - el.scrollTop - el.clientHeight < 80;
              }}
              className="flex-1 p-4 font-mono text-[11px] text-gray-300 overflow-y-auto space-y-0.5 select-text"
            >
              {!selectedContainerId ? (
                <div className="h-full flex flex-col items-center justify-center gap-2 text-gray-500">
                  <Terminal className="w-8 h-8 text-gray-700" />
                  <p className="text-xs">Select a container on the left to read its logs.</p>
                  <p className="text-[10px] text-gray-600">Nothing is fetched until you choose one. Press Live to follow new lines.</p>
                </div>
              ) : loadingLogs && logs.length === 0 ? (
                <div className="text-gray-500 flex items-center gap-2">
                  <RefreshCw className="w-3.5 h-3.5 animate-spin" /> Fetching container logs...
                </div>
              ) : visibleLogs.length === 0 ? (
                <div className="text-gray-600 italic">
                  {searchQuery ? 'No log lines match your query.' : 'No log lines recorded for this container.'}
                </div>
              ) : (
                visibleLogs.map((l) => <LogLine key={l.id} text={l.text} cls={l.cls} />)
              )}
            </div>

            {/* Terminal Footer Info */}
            <div className="px-4 py-1.5 border-t border-border/80 bg-background/80 flex items-center justify-between text-[11px] font-mono text-gray-500">
              <div className="flex items-center gap-3">
                <span>Lines: {visibleLogs.length}{filtered.length > visibleLogs.length ? ` of ${filtered.length} (newest shown, filter to narrow)` : ''}</span>
                {searchQuery && <span className="text-primary">Filtered from {logs.length}</span>}
              </div>
              <div className="flex items-center gap-2">
                <span>Polling: {isLiveStreaming ? 'Active (2.5s)' : 'Paused'}</span>
                <span>•</span>
                <span>Tail: {tailCount}</span>
              </div>
            </div>
          </main>
        </div>
      </div>
    </div>
  );
};
