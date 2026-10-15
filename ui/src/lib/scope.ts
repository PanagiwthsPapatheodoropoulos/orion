import type { Project } from './projects';

/** [project name, ...its services], lower-cased. null = no scope. */
export function scopeFor(name: string | null, projects: Pick<Project, 'name' | 'services'>[]): string[] | null {
  if (!name) return null;
  const p = projects.find((x) => x.name === name);
  return [name.toLowerCase(), ...(p?.services ?? []).map((s) => s.toLowerCase())];
}

/** Exact service match, or "<project>-xyz" / "<project>_xyz" / "<project>.xyz" when prefix is on. */
export function inScope(service: string | null | undefined, scope: string[] | null, prefix = true): boolean {
  if (!scope) return true;
  const s = (service ?? '').toLowerCase();
  if (!s) return false;
  if (scope.includes(s)) return true;
  return prefix && s.startsWith(scope[0]) && /^[-_.:]/.test(s.slice(scope[0].length));
}
