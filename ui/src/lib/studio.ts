export interface Edge { source: string; target: string }
export interface Chain { source: string; target: string; downstream?: string }

// strict cascade: Source -> Target -> Downstream, driven by GET /api/topology/dependencies

export interface DependencyGraph { adjacency: Record<string, string[]>; serviceTypes: Record<string, string> }
export interface RouteEntry { path: string; methods: string[]; sources: string[] }
export type RouteMap = Record<string, RouteEntry[]>;
export interface Selection { source: string; target: string; downstream: string }

const DATASTORE = new Set(['DATABASE', 'CACHE', 'QUEUE']);
const NAME_HINTS: [RegExp, string][] = [
  [/postgres|mysql|maria|mongo|oracle|mssql|sqlserver|cockroach|cassandra|clickhouse|influx|elastic|opensearch|dynamo/i, 'DATABASE'],
  [/redis|valkey|memcache|keydb|dragonfly/i, 'CACHE'],
  [/kafka|rabbit|amqp|nats|sqs|sns|pulsar|activemq|redpanda|mosquitto|mqtt/i, 'QUEUE'],
];

export function guessType(name: string): string {
  for (const [re, type] of NAME_HINTS) if (re.test(name)) return type;
  return 'API';
}

const typeOf = (g: DependencyGraph, n: string) => g.serviceTypes[n] ?? guessType(n);
export const isDatastore = (g: DependencyGraph, n: string) => DATASTORE.has(typeOf(g, n));

/** Fallback while the server graph is not loaded: only the live topology edges. */
export function graphFromEdges(edges: Edge[]): DependencyGraph {
  const adjacency: Record<string, string[]> = {};
  for (const e of edges) {
    (adjacency[e.source] ??= []);
    (adjacency[e.target] ??= []);
    if (!adjacency[e.source].includes(e.target)) adjacency[e.source].push(e.target);
  }
  const serviceTypes: Record<string, string> = {};
  for (const n of Object.keys(adjacency)) serviceTypes[n] = guessType(n);
  return { adjacency, serviceTypes };
}

/** Services with outgoing edges or an HTTP listener. A standalone database is never a source. */
export function getValidSources(graph: DependencyGraph, fallback: string[] = []): string[] {
  const names = Object.keys(graph.adjacency);
  if (names.length === 0) return fallback.filter((n) => !isDatastore(graph, n)).sort();
  return names.filter((n) => {
    if (isDatastore(graph, n)) return false;
    const t = typeOf(graph, n);
    return graph.adjacency[n].length > 0 || t === 'INGRESS' || t === 'API';
  }).sort();
}

/** Only services the source really calls. An empty graph falls back to every other non-database service. */
export function getValidTargets(source: string, graph: DependencyGraph, fallback: string[] = []): string[] {
  if (!source) return [];
  if (Object.keys(graph.adjacency).length === 0) {
    return fallback.filter((n) => n !== source && !isDatastore(graph, n)).sort();
  }
  return [...(graph.adjacency[source] ?? [])].filter((n) => n !== source).sort();
}

/** What the target calls (databases, caches, brokers, secondary APIs). '' = none / standalone endpoint. */
export function getValidDownstreams(target: string, graph: DependencyGraph, fallback: string[] = [], source = ''): string[] {
  if (!target) return [''];
  const pool = Object.keys(graph.adjacency).length === 0 ? fallback : (graph.adjacency[target] ?? []);
  return ['', ...pool.filter((n) => n !== target && n !== source).sort()];
}

const DS_RANK: Record<string, number> = { DATABASE: 0, CACHE: 1, QUEUE: 2 };

/** The primary callee: a database first, then a cache, a broker, any other callee, or ''. */
export function primaryDownstream(target: string, graph: DependencyGraph, fallback: string[] = [], source = ''): string {
  const opts = getValidDownstreams(target, graph, fallback, source).filter(Boolean);
  const ds = opts.filter((n) => isDatastore(graph, n)).sort((a, b) => DS_RANK[typeOf(graph, a)] - DS_RANK[typeOf(graph, b)]);
  return ds[0] ?? opts[0] ?? '';
}

/** Replaces every pick that is no longer valid; a changed target pre-selects its primary downstream. */
export function reconcileSelection(graph: DependencyGraph, prev: Selection, fallback: string[] = []): Selection {
  const sources = getValidSources(graph, fallback);
  const source = sources.includes(prev.source) ? prev.source : (sources[0] ?? '');
  const targets = getValidTargets(source, graph, fallback);
  const target = targets.includes(prev.target) ? prev.target : (targets[0] ?? '');
  const downs = getValidDownstreams(target, graph, fallback, source);
  const downstream = target !== prev.target || !downs.includes(prev.downstream)
    ? primaryDownstream(target, graph, fallback, source)
    : prev.downstream;
  return { source, target, downstream };
}

/** Route dropdown options of one service, tagged with where each route was found. */
export function routesFor(routes: RouteMap, service: string): { value: string; hint: string }[] {
  const key = Object.keys(routes).find((k) => k.toLowerCase() === service.toLowerCase());
  return (key ? routes[key] : []).map((r) => ({
    value: r.path,
    hint: `${r.methods.join(',')}${r.methods.length ? ' ' : ''}[${r.sources.join(', ')}]`,
  }));
}

/** A real call path from the live topology: a service nobody calls -> its callee -> that callee's callee (if any). */
export function suggestChain(edges: Edge[]): Chain | null {
  const out = new Map<string, string[]>();
  const hasCaller = new Set<string>();
  for (const e of edges) {
    if (!out.has(e.source)) out.set(e.source, []);
    out.get(e.source)!.push(e.target);
    hasCaller.add(e.target);
  }
  const entries = [...out.keys()].filter((s) => !hasCaller.has(s));
  const pool = (entries.length ? entries : [...out.keys()]).sort();
  let best: Chain | null = null;
  for (const source of pool) {
    for (const target of out.get(source) ?? []) {
      const downstream = (out.get(target) ?? []).find((x) => x !== source);
      if (!best || (downstream && !best.downstream)) best = { source, target, downstream };
    }
  }
  return best;
}

/** "entry point" / "middle tier" / "leaf dependency", derived from the edges. */
export function serviceHints(edges: Edge[]): Record<string, string> {
  const calls = new Map<string, number>();
  const callers = new Map<string, number>();
  for (const e of edges) {
    calls.set(e.source, (calls.get(e.source) ?? 0) + 1);
    callers.set(e.target, (callers.get(e.target) ?? 0) + 1);
  }
  const hints: Record<string, string> = {};
  for (const n of new Set([...calls.keys(), ...callers.keys()])) {
    hints[n] = !callers.get(n) ? 'entry point' : !calls.get(n) ? 'leaf dependency' : 'middle tier';
  }
  return hints;
}
