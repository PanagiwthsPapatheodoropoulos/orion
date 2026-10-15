export interface Edge { source: string; target: string }
export interface Chain { source: string; target: string; downstream?: string }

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
