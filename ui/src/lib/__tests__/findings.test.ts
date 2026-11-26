import { describe, it, expect } from 'vitest';
import { TYPE_META, type FindingType } from '../findings';

const ALL_TYPES: FindingType[] = [
  'N_PLUS_ONE',
  'SLOW_QUERY',
  'SLOW_ENDPOINT',
  'SEQUENTIAL_CALLS',
  'RETRY_STORM',
  'ERROR_ORIGIN',
  'SILENT_EXCEPTION',
  'SILENT_FAILURE',
  'UNBOUNDED_QUERY',
  'CONNECTION_ERROR',
  'TIMEOUT',
  'CRASH_LOOP',
  'OOM_KILLED',
  'UNHEALTHY_CONTAINER',
  'LOG_ERROR',
  'MEMORY_PRESSURE',
  'CPU_THROTTLING',
  'DEPENDENCY_DOWN',
  'CONFIG_ISSUE',
  'DEPENDENCY_VULNERABILITY',
  'FRONTEND_ERROR',
  'SLOW_INTERACTION',
  'CLIENT_STORM',
  'WEB_VITALS',
  'STORAGE_SECRET',
];

describe('findings metadata', () => {
  it('defines labels and valid categories for every FindingType', () => {
    for (const type of ALL_TYPES) {
      const meta = TYPE_META[type];
      expect(meta).toBeDefined();
      expect(meta.label.length).toBeGreaterThan(0);
      expect(['performance', 'silent', 'infra', 'deps', 'frontend']).toContain(meta.category);
    }
    expect(TYPE_META.DEPENDENCY_VULNERABILITY.category).toBe('deps');
  });
});
