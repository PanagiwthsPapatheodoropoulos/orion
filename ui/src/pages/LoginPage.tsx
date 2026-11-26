import React, { useEffect, useState } from 'react';
import { apiRequest } from '../api/client';
import { Activity } from 'lucide-react';

interface LoginPageProps {
  onLoginSuccess: (user: { username: string; role: string }) => void;
}

type Tab = 'signin' | 'signup';

export const LoginPage: React.FC<LoginPageProps> = ({ onLoginSuccess }) => {
  const [tab, setTab] = useState<Tab>('signin');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [success, setSuccess] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [bootstrapToken, setBootstrapToken] = useState('');
  const [cfg, setCfg] = useState<{ selfRegistration?: boolean; firstRun?: boolean; bootstrapRequired?: boolean; version?: string; appName?: string }>({});
  useEffect(() => { apiRequest<typeof cfg>('/config').then(setCfg).catch(() => {}); }, []);
  const canSignUp = !!(cfg.selfRegistration || cfg.firstRun || cfg.bootstrapRequired);

  const reset = (nextTab: Tab) => {
    setTab(nextTab);
    setError(null);
    setSuccess(null);
    setUsername('');
    setPassword('');
    setConfirmPassword('');
  };

  const handleSignIn = async (e: React.FormEvent) => {
    e.preventDefault();
    setLoading(true);
    setError(null);
    try {
      const user = await apiRequest<{ username: string; role: string }>('/auth/login', {
        method: 'POST',
        body: JSON.stringify({ username, password }),
      });
      onLoginSuccess(user);
    } catch (err: any) {
      const msg = String(err?.message ?? '');
      if (msg.includes('429')) setError('Too many failed attempts. Try again later.');
      else if (msg.includes('401')) setError('Invalid username or password.');
      else setError('Could not connect to the server. Try again.');
    } finally {
      setLoading(false);
    }
  };

  const handleSignUp = async (e: React.FormEvent) => {
    e.preventDefault();
    if (password !== confirmPassword) {
      setError('Passwords do not match.');
      return;
    }
    if (password.length < 12) {
      setError('Password must be at least 12 characters.');
      return;
    }
    setLoading(true);
    setError(null);
    try {
      const user = await apiRequest<{ username: string; role: string }>('/auth/register', {
        method: 'POST',
        headers: cfg.bootstrapRequired && bootstrapToken ? { 'X-Orion-Bootstrap-Token': bootstrapToken.trim() } : undefined,
        body: JSON.stringify({ username, password }),
      });
      onLoginSuccess(user);
    } catch (err: any) {
      const msg = String(err?.message ?? '');
      if (msg.includes('409')) setError('Username already taken.');
      else if (msg.includes('403')) setError('Self-registration is disabled. Ask an administrator for an account.');
      else if (msg.includes('422')) setError('Username must be 3–50 chars, letters/digits/_ only.');
      else setError('Registration failed. Try again.');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="orion-aurora flex h-screen w-screen items-center justify-center bg-background">
      <div className="w-96 space-y-6">

        {/* Logo */}
        <div className="flex flex-col items-center gap-3">
          <div className="flex items-center gap-2">
            <Activity className="w-7 h-7 text-primary animate-pulse" />
            <span className="text-2xl font-bold tracking-widest text-white">ORION</span>
          </div>
          <p className="text-xs text-gray-500 tracking-wide uppercase">
            Autonomous Incident Response Platform
          </p>
        </div>

        {/* Card */}
        <div className="orion-pop bg-surface border border-border rounded-xl p-8 space-y-5 shadow-2xl">

          {/* Tabs */}
          <div className={`flex rounded-lg border border-border overflow-hidden ${canSignUp ? '' : 'hidden'}`}>
            <button
              onClick={() => reset('signin')}
              className={`flex-1 py-2 text-sm font-semibold transition ${
                tab === 'signin'
                  ? 'bg-primary text-white'
                  : 'bg-transparent text-gray-400 hover:text-white'
              }`}
            >
              Sign In
            </button>
            <button
              onClick={() => reset('signup')}
              className={`flex-1 py-2 text-sm font-semibold transition ${
                tab === 'signup'
                  ? 'bg-primary text-white'
                  : 'bg-transparent text-gray-400 hover:text-white'
              }`}
            >
              Create Account
            </button>
          </div>

          {/* Success banner (after register → redirect to signin) */}
          {success && (
            <div className="bg-green-900/40 border border-green-600/40 text-green-400 text-xs rounded-md px-3 py-2">
              {success}
            </div>
          )}

          {/* Form */}
          <form onSubmit={tab === 'signin' ? handleSignIn : handleSignUp} className="space-y-4">
            <div className="space-y-1">
              <label className="text-xs font-medium text-gray-400 uppercase tracking-wider">
                Username
              </label>
              <input
                className="w-full bg-background border border-border rounded-lg px-3 py-2.5 text-sm text-white placeholder-gray-600 focus:outline-none focus:border-primary transition"
                placeholder="e.g. john.doe"
                value={username}
                autoComplete="username"
                onChange={(e) => setUsername(e.target.value)}
                required
              />
            </div>

            <div className="space-y-1">
              <label className="text-xs font-medium text-gray-400 uppercase tracking-wider">
                Password
              </label>
              <input
                type="password"
                className="w-full bg-background border border-border rounded-lg px-3 py-2.5 text-sm text-white placeholder-gray-600 focus:outline-none focus:border-primary transition"
                placeholder={tab === 'signup' ? 'Min 12 characters' : '••••••••••••'}
                value={password}
                autoComplete={tab === 'signin' ? 'current-password' : 'new-password'}
                onChange={(e) => setPassword(e.target.value)}
                required
              />
            </div>

            {tab === 'signup' && cfg.bootstrapRequired && (
              <div className="space-y-1">
                <label className="text-xs font-medium text-gray-400 uppercase tracking-wider">
                  Bootstrap token
                </label>
                <input
                  type="password"
                  className="w-full bg-background border border-border rounded-lg px-3 py-2.5 text-sm text-white placeholder-gray-600 focus:outline-none focus:border-primary transition"
                  placeholder="ORION_BOOTSTRAP_TOKEN"
                  value={bootstrapToken}
                  autoComplete="off"
                  onChange={(e) => setBootstrapToken(e.target.value)}
                  required
                />
              </div>
            )}

            {tab === 'signup' && (
              <div className="space-y-1">
                <label className="text-xs font-medium text-gray-400 uppercase tracking-wider">
                  Confirm Password
                </label>
                <input
                  type="password"
                  className="w-full bg-background border border-border rounded-lg px-3 py-2.5 text-sm text-white placeholder-gray-600 focus:outline-none focus:border-primary transition"
                  placeholder="Repeat password"
                  value={confirmPassword}
                  autoComplete="new-password"
                  onChange={(e) => setConfirmPassword(e.target.value)}
                  required
                />
              </div>
            )}

            {error && (
              <p className="text-red-400 text-xs bg-red-900/20 border border-red-800/30 rounded-md px-3 py-2">
                {error}
              </p>
            )}

            <button
              type="submit"
              disabled={loading}
              className="w-full py-2.5 bg-primary hover:bg-blue-500 active:bg-blue-700 rounded-lg font-semibold text-sm text-white transition disabled:opacity-50 disabled:cursor-not-allowed"
            >
              {loading
                ? tab === 'signin' ? 'Signing in…' : 'Creating account…'
                : tab === 'signin' ? 'Sign In' : 'Create Account'}
            </button>
          </form>

          {/* Footer hint */}
          <p className={`text-center text-xs text-gray-600 ${canSignUp ? '' : 'hidden'}`}>
            {tab === 'signin' ? (
              <>No account?{' '}
                <button onClick={() => reset('signup')} className="text-primary hover:underline">
                  Create one
                </button>
              </>
            ) : (
              <>Already have an account?{' '}
                <button onClick={() => reset('signin')} className="text-primary hover:underline">
                  Sign in
                </button>
              </>
            )}
          </p>
        </div>

        <p className="text-center text-[10px] text-gray-600">
          {cfg.appName ?? 'ORION'}{cfg.version ? ` v${cfg.version}` : ''} - Secured with JWT + HttpOnly cookies
        </p>
      </div>
    </div>
  );
};
