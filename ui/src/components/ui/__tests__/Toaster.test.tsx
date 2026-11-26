import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { describe, it, expect } from 'vitest';
import { UiProvider, useUi } from '../Toaster';

const Probe = ({ onResult }: { onResult: (v: boolean) => void }) => {
  const { confirm } = useUi();
  return <button onClick={async () => onResult(await confirm({ title: 'Delete it?' }))}>ask</button>;
};

describe('confirm dialog', () => {
  it('resolves true on confirm and false on cancel', async () => {
    const results: boolean[] = [];
    render(<UiProvider><Probe onResult={(v) => results.push(v)} /></UiProvider>);

    fireEvent.click(screen.getByText('ask'));
    fireEvent.click(await screen.findByText('Confirm'));
    await waitFor(() => expect(results).toEqual([true]));

    fireEvent.click(screen.getByText('ask'));
    fireEvent.click(await screen.findByText('Cancel'));
    await waitFor(() => expect(results).toEqual([true, false]));
  });
});
