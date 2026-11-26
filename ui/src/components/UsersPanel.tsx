import React, { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Key, Trash2, UserPlus } from 'lucide-react';
import { apiRequest } from '../api/client';
import { useUi } from './ui/Toaster';

interface UserRow { id: number; username: string; role: string; createdAt: string; }

const ROLES = ['ROLE_VIEWER', 'ROLE_OPERATOR', 'ROLE_ADMIN'];
const input = 'bg-background border border-border rounded px-2 py-1 text-xs text-white font-mono focus:border-primary focus:outline-hidden';

export const UsersPanel: React.FC = () => {
  const qc = useQueryClient();
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [role, setRole] = useState('ROLE_VIEWER');
  const [error, setError] = useState<string | null>(null);
  const [resetFor, setResetFor] = useState<UserRow | null>(null);
  const [resetPassword, setResetPassword] = useState('');
  const { confirm } = useUi();

  const users = useQuery({ queryKey: ['users'], queryFn: () => apiRequest<UserRow[]>('/admin/users') });
  const fail = (e: unknown) => setError(e instanceof Error ? e.message : 'Request failed');
  const done = () => { setError(null); qc.invalidateQueries({ queryKey: ['users'] }); };

  const create = useMutation({
    mutationFn: () => apiRequest('/admin/users', {
      method: 'POST', body: JSON.stringify({ username: username.trim(), password, role }),
    }),
    onSuccess: () => { setUsername(''); setPassword(''); done(); },
    onError: fail,
  });
  const changeRole = useMutation({
    mutationFn: (v: { id: number; role: string }) =>
      apiRequest(`/admin/users/${v.id}/role`, { method: 'PATCH', body: JSON.stringify({ role: v.role }) }),
    onSuccess: done,
    onError: fail,
  });
  const remove = useMutation({
    mutationFn: (id: number) => apiRequest(`/admin/users/${id}`, { method: 'DELETE' }),
    onSuccess: done,
    onError: fail,
  });
  const resetPw = useMutation({
    mutationFn: (v: { id: number; password: string }) =>
      apiRequest(`/admin/users/${v.id}/password`, { method: 'PUT', body: JSON.stringify({ password: v.password }) }),
    onSuccess: () => { setResetFor(null); setResetPassword(''); done(); },
    onError: fail,
  });

  return (
    <section className="space-y-2">
      <h3 className="text-xs font-bold uppercase tracking-wider text-gray-400">Users</h3>
      {error && <p className="text-xs text-red-400 bg-red-950/30 border border-red-800/40 rounded px-3 py-2">{error}</p>}
      <table className="w-full text-left text-[11px] font-mono">
        <tbody>
          {(users.data ?? []).map((u) => (
            <tr key={u.id} className="border-t border-border/60">
              <td className="py-1 pr-2 text-white">{u.username}</td>
              <td className="pr-2">
                <select className={input} value={u.role} disabled={changeRole.isPending}
                  onChange={(e) => changeRole.mutate({ id: u.id, role: e.target.value })}>
                  {ROLES.map((r) => <option key={r} value={r}>{r.replace('ROLE_', '')}</option>)}
                </select>
              </td>
              <td className="pr-2 text-gray-500">{u.createdAt ? new Date(u.createdAt).toLocaleDateString() : ''}</td>
              <td className="text-right whitespace-nowrap">
                <button className="p-1 text-gray-500 hover:text-amber-300 cursor-pointer" title="Reset password (closes all their sessions)"
                  onClick={() => { setResetFor(u); setResetPassword(''); }}>
                  <Key className="w-3.5 h-3.5" />
                </button>
                <button className="p-1 text-gray-500 hover:text-red-400 cursor-pointer" title="Delete user"
                  onClick={async () => {
                    if (await confirm({
                      title: `Delete '${u.username}'?`,
                      message: 'The account is removed and its sessions stop working.',
                      confirmLabel: 'Delete', danger: true,
                    })) remove.mutate(u.id);
                  }}>
                  <Trash2 className="w-3.5 h-3.5" />
                </button>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {resetFor && (
        <div className="orion-rise flex flex-wrap items-center gap-2 p-2 border border-amber-800/50 bg-amber-950/20 rounded">
          <span className="text-[11px] text-amber-200">New password for <strong>{resetFor.username}</strong> (all their sessions are closed):</span>
          <input autoFocus className={input} type="password" autoComplete="new-password" placeholder="12-72 characters"
            value={resetPassword} onChange={(e) => setResetPassword(e.target.value)} />
          <button disabled={resetPw.isPending || resetPassword.length < 12 || resetPassword.length > 72}
            onClick={() => resetPw.mutate({ id: resetFor.id, password: resetPassword })}
            className="px-3 py-1 bg-amber-600 hover:bg-amber-500 text-white rounded text-xs font-bold disabled:opacity-50 cursor-pointer">Reset</button>
          <button onClick={() => { setResetFor(null); setResetPassword(''); }}
            className="px-3 py-1 border border-border text-gray-300 rounded text-xs cursor-pointer">Cancel</button>
        </div>
      )}
      <div className="flex flex-wrap gap-2 pt-1">
        <input className={input} placeholder="username" value={username} onChange={(e) => setUsername(e.target.value)} />
        <input className={input} type="password" placeholder="password (12+ chars)" value={password}
          onChange={(e) => setPassword(e.target.value)} />
        <select className={input} value={role} onChange={(e) => setRole(e.target.value)}>
          {ROLES.map((r) => <option key={r} value={r}>{r.replace('ROLE_', '')}</option>)}
        </select>
        <button disabled={create.isPending || !username.trim() || password.length < 12} onClick={() => create.mutate()}
          className="flex items-center gap-1 px-3 py-1 bg-primary text-white rounded text-xs font-bold disabled:opacity-50 cursor-pointer">
          <UserPlus className="w-3.5 h-3.5" /> Add
        </button>
      </div>
    </section>
  );
};
