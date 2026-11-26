import { apiRequest } from '../api/client';

export type FindingSeverity = 'LOW' | 'MEDIUM' | 'HIGH' | 'CRITICAL';
export type FindingStatus = 'OPEN' | 'ACKNOWLEDGED' | 'RESOLVED' | 'AUTO_RESOLVED' | 'IGNORED';
export type FindingType =
  | 'N_PLUS_ONE' | 'SLOW_QUERY' | 'SLOW_ENDPOINT' | 'SEQUENTIAL_CALLS' | 'RETRY_STORM'
  | 'SILENT_EXCEPTION' | 'SILENT_FAILURE' | 'ERROR_ORIGIN'
  | 'TIMEOUT' | 'UNBOUNDED_QUERY'
  | 'CONNECTION_ERROR'
  | 'MEMORY_PRESSURE' | 'CPU_THROTTLING' | 'OOM_KILLED' | 'CRASH_LOOP' | 'UNHEALTHY_CONTAINER' | 'LOG_ERROR'
  | 'DEPENDENCY_DOWN' | 'CONFIG_ISSUE' | 'DEPENDENCY_VULNERABILITY'
  | 'FRONTEND_ERROR' | 'SLOW_INTERACTION' | 'CLIENT_STORM' | 'WEB_VITALS' | 'STORAGE_SECRET';

export interface FixSuggestion {
  id: string;
  title: string;
  rationale: string;
  steps: string[];
  codeLanguage: string | null;
  code: string | null;
  risk: string;
  automatable: boolean;
  actionType: string | null;
  targetService: string | null;
  actionParams: Record<string, unknown>;
}

export interface Finding {
  id: number;
  type: FindingType;
  severity: FindingSeverity;
  status: FindingStatus;
  source: string;
  service: string;
  resource: string;
  title: string;
  summary: string;
  evidence: Record<string, unknown>;
  occurrences: number;
  totalImpactMs: number;
  maxImpactMs: number;
  firstSeen: string;
  lastSeen: string;
  sampleTraceIds: string[];
  fixActionId: string | null;
  fixActionState: string | null;
  suggestions: FixSuggestion[];
}

export const FINDINGS_KEY = ['findings'] as const;

/** Container-level findings: they describe a moment, not code, so they can be closed in bulk. */
export const RUNTIME_TYPES: FindingType[] = ['CRASH_LOOP', 'UNHEALTHY_CONTAINER', 'OOM_KILLED', 'LOG_ERROR', 'MEMORY_PRESSURE', 'CPU_THROTTLING', 'DEPENDENCY_DOWN'];

export interface SourceSnippet {
  file: string;
  startLine: number;
  endLine: number;
  focusLine: number;
  language: string;
  code: string;
  match: 'exact' | 'traced' | 'heuristic' | 'config';
  why?: string | null;
  callPath?: string[] | null;
  loopLine?: number;
}

export interface SourceContext {
  projectFound: boolean;
  project: string | null;
  note: string;
  snippets: SourceSnippet[];
  deterministicAvailable?: boolean;
}

export interface FileEdit {
  path: string;
  oldText: string | null;
  newText: string;
}

export interface PatchVerification {
  verdict: 'CONFIRMED' | 'UNSURE' | 'REJECTED' | 'UNVERIFIED';
  confidence: number;
  notes: string[];
  filesChecked: string[];
}

export interface PatchProposal {
  id: string;
  findingId: number;
  title: string;
  rationale: string;
  source: 'DETERMINISTIC' | 'AI';
  projectPath: string;
  edits: FileEdit[];
  warnings: string[];
  createdAt: string;
  suggestionOnly?: boolean;
  verification?: PatchVerification | null;
}

export interface ApplyResult {
  proposalId: string;
  changedFiles: string[];
  createdFiles: string[];
  backupDir: string;
}

export interface FixConfig {
  aiEnabled: boolean;
  applyEnabled: boolean;
  aiProvider?: string;
  aiModel?: string;
  aiVerify?: boolean;
}

export type FindingView = 'open' | 'resolved' | 'ignored';

export const VIEWS: { id: FindingView; label: string; statuses: FindingStatus[] }[] = [
  { id: 'open', label: 'Open', statuses: ['OPEN', 'ACKNOWLEDGED'] },
  { id: 'resolved', label: 'Resolved', statuses: ['RESOLVED'] },
  { id: 'ignored', label: 'Ignored', statuses: ['IGNORED', 'AUTO_RESOLVED'] },   // what you ignored + what stopped appearing: nothing is lost
];

export const statusLabel = (s: FindingStatus): string =>
  s === 'AUTO_RESOLVED' ? 'auto-ignored' : s.toLowerCase().replace('_', ' ');

export const fetchFindings = (view: FindingView) =>
  apiRequest<Finding[]>(`/findings?${VIEWS.find((v) => v.id === view)!.statuses.map((s) => `status=${s}`).join('&')}&limit=200`);

export const fetchOpenFindings = () => fetchFindings('open');

export const TYPE_META: Record<FindingType, { label: string; category: 'performance' | 'silent' | 'infra' | 'deps' | 'frontend' }> = {
  N_PLUS_ONE: { label: 'N+1 queries', category: 'performance' },
  SLOW_QUERY: { label: 'Slow query', category: 'performance' },
  SLOW_ENDPOINT: { label: 'Slow endpoint', category: 'performance' },
  SEQUENTIAL_CALLS: { label: 'Sequential calls', category: 'performance' },
  RETRY_STORM: { label: 'Retry storm', category: 'performance' },
  SILENT_EXCEPTION: { label: 'Swallowed exception', category: 'silent' },
  SILENT_FAILURE: { label: 'Silent failure', category: 'silent' },
  ERROR_ORIGIN: { label: 'Error origin', category: 'silent' },
  TIMEOUT: { label: 'Timeout', category: 'performance' },
  UNBOUNDED_QUERY: { label: 'Unbounded query', category: 'performance' },
  MEMORY_PRESSURE: { label: 'Memory pressure', category: 'infra' },
  CPU_THROTTLING: { label: 'CPU throttling', category: 'infra' },
  OOM_KILLED: { label: 'OOM killed', category: 'infra' },
  CRASH_LOOP: { label: 'Crash loop', category: 'infra' },
  UNHEALTHY_CONTAINER: { label: 'Unhealthy container', category: 'infra' },
  LOG_ERROR: { label: 'Log error', category: 'silent' },
  CONNECTION_ERROR: { label: 'Connection error', category: 'infra' },
  DEPENDENCY_DOWN: { label: 'Dependency down', category: 'infra' },
  CONFIG_ISSUE: { label: 'Config issue', category: 'infra' },
  DEPENDENCY_VULNERABILITY: { label: 'Vulnerable dependency', category: 'deps' },
  FRONTEND_ERROR: { label: 'Browser error', category: 'frontend' },
  SLOW_INTERACTION: { label: 'Slow user action', category: 'frontend' },
  CLIENT_STORM: { label: 'Request storm', category: 'frontend' },
  WEB_VITALS: { label: 'Web vitals', category: 'frontend' },
  STORAGE_SECRET: { label: 'Secret in browser storage', category: 'frontend' },
};

export const SEVERITY_STYLE: Record<FindingSeverity, string> = {
  CRITICAL: 'bg-red-950 text-red-300 border-red-700',
  HIGH: 'bg-orange-950 text-orange-300 border-orange-700',
  MEDIUM: 'bg-amber-950 text-amber-300 border-amber-700',
  LOW: 'bg-slate-800 text-slate-300 border-slate-600',
};

export const SEVERITY_ACCENT: Record<FindingSeverity, string> = {
  CRITICAL: 'border-l-red-500',
  HIGH: 'border-l-orange-500',
  MEDIUM: 'border-l-amber-500',
  LOW: 'border-l-slate-500',
};

export function timeAgo(iso: string): string {
  const s = Math.max(0, Math.floor((Date.now() - new Date(iso).getTime()) / 1000));
  if (s < 60) return `${s}s ago`;
  if (s < 3600) return `${Math.floor(s / 60)}m ago`;
  if (s < 86400) return `${Math.floor(s / 3600)}h ago`;
  return `${Math.floor(s / 86400)}d ago`;
}

/** Markdown brief you can paste into your editor or an AI coding assistant to get the actual code change. */
export function buildFixBrief(f: Finding, ctx?: SourceContext): string {
  const fence = '```';
  const lines: string[] = [
    `# ${f.title}`, '',
    `- Service: ${f.service}`,
    `- Type: ${f.type} (${f.severity})`,
    `- Seen ${f.occurrences} times, worst impact ${Math.round(f.maxImpactMs)} ms`,
    `- Resource: ${f.resource}`, '',
    '## What ORION observed', f.summary, '',
    '## Evidence', `${fence}json`, JSON.stringify(f.evidence, null, 2), fence, '',
  ];
  if (ctx && ctx.snippets.length > 0) {
    lines.push(`## Code ORION located (${ctx.note})`);
    const cp = ctx.snippets[0]?.callPath ?? [];
    if (cp.length > 1) lines.push('Request path: ' + cp.join(' -> '), '');
    for (const s of ctx.snippets) {
      lines.push(`${s.file}:${s.focusLine} (${s.match})`, ...(s.why ? [s.why] : []), '', `${fence}${s.language}`, s.code, fence, '');
    }
  }
  if (f.suggestions.length > 0) {
    lines.push('## Suggested approach');
    for (const s of f.suggestions) {
      lines.push(`### ${s.title}`, s.rationale, ...s.steps.map((x, i) => `${i + 1}. ${x}`));
      if (s.code) lines.push('', `${fence}${s.codeLanguage ?? ''}`, s.code, fence);
      lines.push('');
    }
  }
  lines.push('## Task',
    'Locate the code responsible (see codeLocation / route / statement in the evidence), apply the smallest safe fix, ' +
    'add a regression test, and explain the change and any risk.');
  return lines.join('\n');
}
