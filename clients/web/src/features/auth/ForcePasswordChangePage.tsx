import { useState, type FormEvent } from 'react';
import { useNavigate } from 'react-router-dom';
import { authApi } from './api';
import { useAuthStore } from './store';
import { Button, Input } from '../../components/ui';

type Step = 'form' | 'success';

export default function ForcePasswordChangePage() {
  const navigate = useNavigate();
  const tempChallenge = useAuthStore((s) => s.tempPasswordChallenge);
  const [step, setStep] = useState<Step>('form');
  const [password, setPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);

  const pwIssues = (() => {
    if (!password) return null;
    if (password.length < 10) return 'Password must be at least 10 characters';
    if (password.length > 128) return 'Password must be under 128 characters';
    if (!/[A-Z]/.test(password)) return 'Must contain at least one uppercase letter';
    if (!/[a-z]/.test(password)) return 'Must contain at least one lowercase letter';
    if (!/[0-9]/.test(password)) return 'Must contain at least one number';
    return null;
  })();

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    setError(null);
    if (pwIssues) {
      setError(pwIssues);
      return;
    }
    if (password !== confirmPassword) {
      setError('Passwords do not match');
      return;
    }

    setLoading(true);
    try {
      await authApi.forcePasswordChange(password, tempChallenge?.tempToken);
      setStep('success');
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : 'Failed to update password. Please try again.');
    } finally {
      setLoading(false);
    }
  };

  if (step === 'success') {
    return (
      <div className="min-h-screen flex items-center justify-center bg-surface px-4">
        <div className="text-center py-6 space-y-4">
          <h2 className="text-emerald-600 font-medium text-lg">Password updated!</h2>
          <p className="text-sm text-slate-500">Your account is now fully set up. You can sign in with your new password.</p>
          <button
            onClick={() => navigate('/login')}
            className="px-6 py-2 bg-violet-600 text-white rounded-md hover:bg-violet-700"
          >
            Go to Sign In
          </button>
        </div>
      </div>
    );
  }

  return (
    <div className="min-h-screen flex items-center justify-center bg-surface px-4">
      <div className="w-full max-w-md">
        <h1 className="text-2xl font-bold text-center mb-6">Set Your Password</h1>
        <p className="text-sm text-slate-600 text-center mb-6">
          You're almost done! Choose a permanent password for your account.
        </p>

        <form onSubmit={handleSubmit} className="space-y-4">
          <Input
            label="New Password"
            type="password"
            placeholder="Min 10 characters"
            value={password}
            onChange={(e) => { setPassword(e.target.value); setError(null); }}
          />
          <Input
            label="Confirm Password"
            type="password"
            placeholder="Repeat password"
            value={confirmPassword}
            onChange={(e) => { setConfirmPassword(e.target.value); setError(null); }}
          />

          {pwIssues && <p className="text-xs text-red-600">{pwIssues}</p>}
          {error && <p className="text-xs text-red-600">{error}</p>}

          <Button
            type="submit"
            variant="primary"
            className="w-full"
            loading={loading}
            disabled={!password || !confirmPassword || !!pwIssues}
          >
            Set Password
          </Button>
        </form>
      </div>
    </div>
  );
}
