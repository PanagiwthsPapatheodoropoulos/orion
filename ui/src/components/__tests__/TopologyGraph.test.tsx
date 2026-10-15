import { render } from '@testing-library/react';
import { TopologyGraph } from '../TopologyGraph';
import { describe, it, expect, vi } from 'vitest';

describe('TopologyGraph', () => {
  it('renders canvas container without crashing', () => {
    const { container } = render(
      <TopologyGraph nodes={[]} edges={[]} onNodeClick={vi.fn()} />
    );
    expect(container).toBeTruthy();
  });
});
