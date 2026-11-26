import { describe, it, expect } from 'vitest';
import { serviceHints, suggestChain } from '../studio';

describe('studio helpers', () => {
  const edges = [
    { source: 'gateway', target: 'orders' },
    { source: 'orders', target: 'postgresql:shop' },
  ];
  it('proposes a real entry -> callee -> callee chain', () => {
    expect(suggestChain(edges)).toEqual({ source: 'gateway', target: 'orders', downstream: 'postgresql:shop' });
  });
  it('returns null for an empty graph', () => expect(suggestChain([])).toBeNull());
  it('labels services by their position in the graph', () => {
    expect(serviceHints(edges)).toEqual({ gateway: 'entry point', orders: 'middle tier', 'postgresql:shop': 'leaf dependency' });
  });
});
