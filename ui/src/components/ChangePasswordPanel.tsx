import React, { useState } from 'react';
import { useMutation } from '@tanstack/react-query';
import { apiRequest } from '../api/client';

const input = 'bg-background border border-border rounded px-2 py-1 text-xs text-white font-mono focus:border-primary focus:outline-hidden';

export const ChangePasswordPanel: React.FC = () => {
  const [current, setCurrent] = useState('');
  const [next, setNext] = useState('');
  const [confirm, setConfirm] = useState('');
  const [error, setError] = useState<string | null>(null);

  const change = useMutation({
    mutationFn: () => apiRequest('/account/password', {
      method: 'POST',
      body: JSON.stringify({ currentPassword: current, newPassword: next }),
    }),
    onSuccess: () => {
      // every session of this user was closed: the next authenticated call fails to refresh and App shows the login page
      apiRequest('/auth/me').catch(() => { /* handled by the session-expired handler */ });
    },
    onError: (e: unknown) => setError(e instanceof Error ? e.message : 'Could not change the password'),
  });

  const submit = () => {
    if (next.length < 12) return setError('The new password must be at least 12 characters.');
    if (next !== confirm) return setError('The two new passwords do not match.');
    setError(null);
    change.mutate();
  };

  return (
    <section className="space-y-2">
      <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400">Change my password</h3>
      {error && <p className="text-xs text-red-400 bg-red-950/30 border border-red-800/40 rounded px-3 py-2">{error}</p>}
      <div className="flex flex-wrap gap-2">
        <input className={input} type="password" autoComplete="current-password" placeholder="current password" value={current} onChange={(e) => setCurrent(e.target.value)} />
        <input className={input} type="password" autoComplete="new-password" placeholder="new password (12+ chars)" value={next} onChange={(e) => setNext(e.target.value)} />
        <input className={input} type="password" autoComplete="new-password" placeholder="repeat new password" value={confirm} onChange={(e) => setConfirm(e.target.value)} />
        <button disabled={change.isPending || !current || !next} onClick={submit}
          className="px-3 py-1 bg-primary text-white rounded text-xs font-bold disabled:opacity-50 cursor-pointer">Change</button>
      </div>
      <p className="text-[11px] text-gray-500">You are signed out on every device afterwards.</p>
    </section>
  );
};
