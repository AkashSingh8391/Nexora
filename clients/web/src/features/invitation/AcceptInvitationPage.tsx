import { useState, useEffect } from 'react';
import { useSearchParams, Navigate } from 'react-router-dom';
import { invitationApi, type ValidateInvitationResponse, type AcceptInvitationResponse } from '@/lib/api/team';
import { useAuthStore } from '@/features/auth/store';
import { homePathFor } from '@/features/auth/redirect';
import { Button, Card, Input, Badge } from '@/components/ui';

type Step = 'validate' | 'create-account' | 'verify-email' | 'success';

export default function AcceptInvitationPage() {
  const [searchParams] = useSearchParams();
  const token = searchParams.get('token');
  const [step, setStep] = useState<Step>('validate');
  const [data, setData] = useState<ValidateInvitationResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [invalid, setInvalid] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [firstName, setFirstName] = useState('');
  const [lastName, setLastName] = useState('');
  const [password, setPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [pwError, setPwError] = useState<string | null>(null);
  const [verificationCode, setVerificationCode] = useState('');
  const [verifyError, setVerifyError] = useState<string | null>(null);
  const [maskedEmail, setMaskedEmail] = useState('');

  const isAuthed = useAuthStore((s) => Boolean(s.accessToken && s.user));

  useEffect(() => {
    if (!token) {
      setInvalid(true);
      setError('No invitation token provided.');
      setLoading(false);
      return;
    }
    let cancelled = false;
    invitationApi.validate(token)
      .then((res) => {
        if (cancelled) return;
        if (res.valid) {
          setData(res);
          setStep('create-account');
        } else {
          setInvalid(true);
          setError(res.message || 'Invalid invitation.');
        }
        setLoading(false);
      })
      .catch((err) => {
        if (cancelled) return;
        setInvalid(true);
        const detail = err?.response?.data?.message
          || err?.response?.data?.error
          || err?.message
          || 'Could not validate invitation. Please try again or contact your Firm Admin.';
        console.error('Invitation validation error:', err);
        setError(detail);
        setLoading(false);
      });
    return () => { cancelled = true; };
  }, [token]);

  const pwIssues = (() => {
    if (!password) return null;
    if (password.length < 10) return 'Password must be at least 10 characters';
    if (password.length > 128) return 'Password must be under 128 characters';
    if (!/[A-Z]/.test(password)) return 'Must contain at least one uppercase letter';
    if (!/[a-z]/.test(password)) return 'Must contain at least one lowercase letter';
    if (!/[0-9]/.test(password)) return 'Must contain at least one number';
    return null;
  })();

  const handleCreateAccount = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    if (pwIssues) { setPwError(pwIssues); return; }
    if (password !== confirmPassword) { setPwError('Passwords do not match'); return; }
    if (!token) return;

    setSubmitting(true);
    try {
      const res = await invitationApi.accept({
        token,
        password,
        firstName: firstName || undefined,
        lastName: lastName || undefined,
      }) as AcceptInvitationResponse & { email?: string };
      if (res.success) {
        // Account created, now send verification code
        if (data?.email) {
          try {
            const verifyResult = await invitationApi.sendVerificationCode(data.email);
            setMaskedEmail(verifyResult.masked);
            setStep('verify-email');
          } catch {
            setError('Could not send verification code. Please try again.');
          }
        } else {
          setStep('success');
        }
      } else {
        setInvalid(true);
        setError(res.message);
      }
    } catch (err: unknown) {
      setInvalid(true);
      setError(err instanceof Error ? err.message : 'Something went wrong.');
    } finally {
      setSubmitting(false);
    }
  };

  const handleVerifyEmail = async (e: React.FormEvent) => {
    e.preventDefault();
    setVerifyError(null);
    if (!verificationCode || verificationCode.length !== 6) {
      setVerifyError('Please enter the 6-digit code');
      return;
    }

    setSubmitting(true);
    try {
      const res = await invitationApi.verifyEmailCode({
        email: data?.email || '',
        code: verificationCode,
      });
      if (res.status === 'ACTIVE') {
        setStep('success');
      } else {
        setVerifyError('Invalid or expired code. Please try again.');
      }
    } catch (err: unknown) {
      setVerifyError(err instanceof Error ? err.message : 'Verification failed. Please try again.');
    } finally {
      setSubmitting(false);
    }
  };

  const handleResendCode = async () => {
    setVerifyError(null);
    try {
      const result = await invitationApi.sendVerificationCode(data?.email || '');
      setMaskedEmail(result.masked);
    } catch {
      setVerifyError('Could not resend code. Please try again.');
    }
  };

  if (!token) {
    return <Navigate to="/login" replace />;
  }
  if (isAuthed) {
    // Role-aware home: STAFF → /staff, SYSTEM_ADMIN → /admin, else /dashboard.
    return <Navigate to={homePathFor(useAuthStore.getState().user?.roleName)} replace />;
  }

  return (
    <div className="min-h-screen flex items-center justify-center bg-surface px-4">
      <Card className="w-full max-w-md" heading="Accept Invitation">
        {loading && (
          <div className="flex justify-center py-8">
            <div className="w-8 h-8 border-4 border-line border-t-violet rounded-full animate-spin" />
          </div>
        )}

        {/* Step 1: Create Account */}
        {!loading && step === 'create-account' && !invalid && data && (
          <form onSubmit={handleCreateAccount} className="space-y-4">
            <div className="rounded-md border border-line bg-surface-subtle/60 p-3 space-y-1">
              <p className="text-xs font-medium text-ink">Firm</p>
              <p className="text-sm text-slate-600">{data.firmName}</p>
              <p className="text-xs font-medium text-ink mt-2">Assigned Role</p>
              <Badge tone="info">{data.roleName}</Badge>
              <p className="text-xs font-medium text-ink mt-2">Invited Email</p>
              <p className="text-sm text-slate-600 font-mono">{data.email}</p>
            </div>

            <Input
              label="Full Name (optional)"
              placeholder="Your name"
              value={firstName}
              onChange={(e) => setFirstName(e.target.value)}
            />
            <Input
              label="Last Name (optional)"
              placeholder="Last name"
              value={lastName}
              onChange={(e) => setLastName(e.target.value)}
            />
            <Input
              label="Password"
              type="password"
              placeholder="Min 10 characters"
              value={password}
              onChange={(e) => { setPassword(e.target.value); setPwError(null); }}
            />
            <Input
              label="Confirm Password"
              type="password"
              placeholder="Repeat password"
              value={confirmPassword}
              onChange={(e) => setConfirmPassword(e.target.value)}
            />

            {pwError && <p className="text-xs text-red-600">{pwError}</p>}

            <Button
              type="submit"
              variant="primary"
              className="w-full"
              loading={submitting}
              disabled={!password || !confirmPassword || !!pwError}
            >
              Create Account
            </Button>
          </form>
        )}

        {/* Step 2: Verify Email */}
        {!loading && step === 'verify-email' && (
          <form onSubmit={handleVerifyEmail} className="space-y-4">
            <div className="rounded-md border border-violet-200 bg-violet-50 p-4 space-y-2">
              <p className="text-sm font-medium text-violet-900">Verify your email</p>
              <p className="text-xs text-violet-700">
                We sent a 6-digit code to <span className="font-mono font-medium">{maskedEmail}</span>.
                Enter it below to activate your account.
              </p>
            </div>

            <Input
              label="Verification Code"
              type="text"
              placeholder="123456"
              maxLength={6}
              value={verificationCode}
              onChange={(e) => {
                setVerificationCode(e.target.value.replace(/\D/g, ''));
                setVerifyError(null);
              }}
            />

            {verifyError && <p className="text-xs text-red-600">{verifyError}</p>}

            <Button
              type="submit"
              variant="primary"
              className="w-full"
              loading={submitting}
              disabled={verificationCode.length !== 6}
            >
              Verify Email
            </Button>

            <Button
              type="button"
              variant="ghost"
              className="w-full"
              onClick={handleResendCode}
              disabled={submitting}
            >
              Resend Code
            </Button>
          </form>
        )}

        {/* Success */}
        {!loading && step === 'success' && (
          <div className="text-center py-6 space-y-4">
            <div className="w-16 h-16 bg-emerald-100 rounded-full flex items-center justify-center mx-auto">
              <svg className="w-8 h-8 text-emerald-600" fill="none" stroke="currentColor" viewBox="0 0 24 24">
                <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={2} d="M5 13l4 4L19 7" />
              </svg>
            </div>
            <p className="text-emerald-600 font-medium text-lg">Account activated!</p>
            <p className="text-sm text-slate-500">
              Your account is now active. You can sign in with your credentials.
            </p>
            <Button variant="primary" className="w-full" onClick={() => (window.location.href = '/login')}>
              Go to Sign In
            </Button>
          </div>
        )}

        {/* Invalid */}
        {!loading && invalid && (
          <div className="text-center py-6 space-y-4">
            <p className="text-red-600 font-medium">Cannot Accept Invitation</p>
            <p className="text-sm text-slate-500">{error}</p>
            <Button variant="ghost" className="w-full" onClick={() => (window.location.href = '/login')}>
              Go to Sign In
            </Button>
          </div>
        )}
      </Card>
    </div>
  );
}
