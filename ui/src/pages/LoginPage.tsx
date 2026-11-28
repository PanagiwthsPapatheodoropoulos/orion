import React, { useEffect, useId, useState } from 'react';
import { apiRequest } from '../api/client';
import { Activity, AlertCircle, Eye, EyeOff } from 'lucide-react';

interface LoginPageProps {
  onLoginSuccess: (user: { username: string; role: string }) => void;
}

type Tab = 'signin' | 'signup';

const INPUT_CLS =
  'w-full min-h-11 bg-background border border-slate-600 rounded-md px-3 py-2 text-base sm:text-sm text-slate-100 placeholder:text-slate-500 transition-colors focus:outline-none focus:border-blue-400 focus-visible:outline-2 focus-visible:outline-blue-400';

export const LoginPage: React.FC<LoginPageProps> = ({ onLoginSuccess }) => {
  const uid = useId();
  const [tab, setTab] = useState<Tab>('signin');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [showPassword, setShowPassword] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [bootstrapToken, setBootstrapToken] = useState('');
  const [cfg, setCfg] = useState<{
    selfRegistration?: boolean;
    firstRun?: boolean;
    bootstrapRequired?: boolean;
    version?: string;
    appName?: string;
  }>({});

  useEffect(() => {
    apiRequest<typeof cfg>('/config').then(setCfg).catch(() => {});
  }, []);

  const canSignUp = !!(cfg.selfRegistration || cfg.firstRun || cfg.bootstrapRequired);
  const isSignUp = canSignUp && tab === 'signup';

  const reset = (nextTab: Tab) => {
    setTab(nextTab);
    setError(null);
    setUsername('');
    setPassword('');
    setConfirmPassword('');
    setShowPassword(false);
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
        headers: cfg.bootstrapRequired && bootstrapToken
          ? { 'X-Orion-Bootstrap-Token': bootstrapToken.trim() }
          : undefined,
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

  const usernameId = `${uid}-username`;
  const passwordId = `${uid}-password`;
  const confirmId = `${uid}-confirm-password`;
  const bootstrapId = `${uid}-bootstrap-token`;
  const headingId = `${uid}-heading`;

  return (
    <main className="orion-login-bg flex min-h-screen w-full items-center justify-center px-4 py-8">
      <div className="w-full max-w-[400px] space-y-6">
        <header className="flex flex-col items-center gap-2 text-center">
          <div className="flex items-center gap-2.5">
            <span className="inline-flex h-8 w-8 items-center justify-center rounded-md border border-slate-700 bg-slate-900 text-blue-400">
              <Activity className="h-4 w-4" aria-hidden="true" />
            </span>
            <h1 className="font-display text-xl font-semibold tracking-tight text-slate-50">
              ORION
            </h1>
          </div>
          <p className="text-xs font-medium uppercase tracking-[0.14em] text-slate-400">
            Autonomous Incident Response Platform
          </p>
        </header>

        <section
          aria-labelledby={headingId}
          className="orion-pop rounded-lg border border-slate-800 bg-surface p-6 sm:p-7 shadow-sm space-y-5"
        >
          <div className="space-y-1">
            <h2 id={headingId} className="font-display text-base font-semibold text-slate-100">
              {isSignUp ? 'Create account' : 'Sign in to workspace'}
            </h2>
            <p className="text-xs text-slate-400">
              {isSignUp
                ? 'Provision an operator account for this instance.'
                : 'Enter your operator credentials to continue.'}
            </p>
          </div>

          {canSignUp && (
            <div className="grid grid-cols-2 rounded-md border border-slate-800 bg-background p-1 gap-1">
              <button
                type="button"
                onClick={() => reset('signin')}
                aria-pressed={tab === 'signin'}
                className={`min-h-11 rounded px-3 text-sm font-medium transition-colors cursor-pointer ${
                  tab === 'signin'
                    ? 'bg-slate-800 text-slate-50 border border-slate-700'
                    : 'text-slate-400 hover:text-slate-100 border border-transparent'
                }`}
              >
                Sign In
              </button>
              <button
                type="button"
                onClick={() => reset('signup')}
                aria-pressed={tab === 'signup'}
                className={`min-h-11 rounded px-3 text-sm font-medium transition-colors cursor-pointer ${
                  tab === 'signup'
                    ? 'bg-slate-800 text-slate-50 border border-slate-700'
                    : 'text-slate-400 hover:text-slate-100 border border-transparent'
                }`}
              >
                Create Account
              </button>
            </div>
          )}

          <form
            method="post"
            onSubmit={isSignUp ? handleSignUp : handleSignIn}
            aria-labelledby={headingId}
            className="space-y-4"
          >
            <div className="space-y-1.5">
              <label htmlFor={usernameId} className="block text-xs font-medium text-slate-300">
                Username
              </label>
              <input
                id={usernameId}
                name="username"
                type="text"
                className={INPUT_CLS}
                placeholder="operator"
                value={username}
                autoComplete="username"
                autoCorrect="off"
                autoCapitalize="none"
                spellCheck={false}
                enterKeyHint="next"
                onChange={(e) => setUsername(e.target.value)}
                required
              />
            </div>

            <div className="space-y-1.5">
              <label htmlFor={passwordId} className="block text-xs font-medium text-slate-300">
                Password
              </label>
              <div className="relative">
                <input
                  id={passwordId}
                  name={isSignUp ? 'new-password' : 'password'}
                  type={showPassword ? 'text' : 'password'}
                  className={`${INPUT_CLS} pr-11`}
                  placeholder={isSignUp ? 'Minimum 12 characters' : '••••••••••••'}
                  value={password}
                  autoComplete={isSignUp ? 'new-password' : 'current-password'}
                  minLength={isSignUp ? 12 : undefined}
                  enterKeyHint={isSignUp ? 'next' : 'done'}
                  onChange={(e) => setPassword(e.target.value)}
                  required
                />
                <button
                  type="button"
                  onClick={() => setShowPassword((v) => !v)}
                  aria-pressed={showPassword}
                  aria-label={showPassword ? 'Hide password' : 'Show password'}
                  className="absolute right-0 top-0 flex h-full min-w-11 items-center justify-center rounded-r-md text-slate-400 hover:text-slate-100 transition-colors cursor-pointer"
                >
                  {showPassword
                    ? <EyeOff className="h-4 w-4" aria-hidden="true" />
                    : <Eye className="h-4 w-4" aria-hidden="true" />}
                </button>
              </div>
            </div>

            {isSignUp && cfg.bootstrapRequired && (
              <div className="space-y-1.5">
                <label htmlFor={bootstrapId} className="block text-xs font-medium text-slate-300">
                  Bootstrap token
                </label>
                <input
                  id={bootstrapId}
                  name="bootstrapToken"
                  type="password"
                  className={INPUT_CLS}
                  placeholder="ORION_BOOTSTRAP_TOKEN"
                  value={bootstrapToken}
                  autoComplete="off"
                  enterKeyHint="next"
                  onChange={(e) => setBootstrapToken(e.target.value)}
                  required
                />
              </div>
            )}

            {isSignUp && (
              <div className="space-y-1.5">
                <label htmlFor={confirmId} className="block text-xs font-medium text-slate-300">
                  Confirm password
                </label>
                <input
                  id={confirmId}
                  name="confirmPassword"
                  type={showPassword ? 'text' : 'password'}
                  className={INPUT_CLS}
                  placeholder="Repeat password"
                  value={confirmPassword}
                  autoComplete="new-password"
                  enterKeyHint="done"
                  onChange={(e) => setConfirmPassword(e.target.value)}
                  required
                />
              </div>
            )}

            {error && (
              <div
                role="alert"
                className="flex items-start gap-2 rounded-md border border-red-800/70 bg-red-950/60 px-3 py-2.5 text-xs text-red-200"
              >
                <AlertCircle className="mt-0.5 h-4 w-4 shrink-0 text-red-400" aria-hidden="true" />
                <span>{error}</span>
              </div>
            )}

            <button
              type="submit"
              disabled={loading}
              className="w-full min-h-11 rounded-md bg-blue-600 hover:bg-blue-500 active:bg-blue-700 px-4 py-2.5 text-sm font-semibold text-white transition-colors disabled:opacity-50 disabled:cursor-not-allowed cursor-pointer"
            >
              {loading
                ? isSignUp ? 'Creating account…' : 'Signing in…'
                : isSignUp ? 'Create Account' : 'Sign In'}
            </button>
          </form>

          {canSignUp && (
            <p className="text-center text-xs text-slate-400">
              {tab === 'signin' ? (
                <>
                  No account?{' '}
                  <button
                    type="button"
                    onClick={() => reset('signup')}
                    className="font-medium text-blue-400 hover:underline cursor-pointer"
                  >
                    Create one
                  </button>
                </>
              ) : (
                <>
                  Already have an account?{' '}
                  <button
                    type="button"
                    onClick={() => reset('signin')}
                    className="font-medium text-blue-400 hover:underline cursor-pointer"
                  >
                    Sign in
                  </button>
                </>
              )}
            </p>
          )}
        </section>

        <footer className="text-center text-xs text-slate-400">
          {cfg.appName ?? 'ORION'}{cfg.version ? ` v${cfg.version}` : ''}
        </footer>
      </div>
    </main>
  );
};
