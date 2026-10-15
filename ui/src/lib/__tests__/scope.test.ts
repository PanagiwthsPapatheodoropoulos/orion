import { describe, it, expect } from 'vitest';
import { inScope, scopeFor } from '../scope';

describe('project scope', () => {
  const scope = scopeFor('app', [{ name: 'app', services: ['web', 'db-api'] }]);
  it('matches own services and project-prefixed names', () => {
    expect(inScope('web', scope)).toBe(true);
    expect(inScope('app-backend', scope)).toBe(true);
  });
  it('does not leak similarly named projects', () => {
    expect(inScope('application-x', scope)).toBe(false);
    expect(inScope('other', scope)).toBe(false);
  });
  it('no scope matches everything', () => expect(inScope('anything', null)).toBe(true));
});
