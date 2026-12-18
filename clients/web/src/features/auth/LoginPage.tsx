import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { useNavigate } from 'react-router-dom';
import { useAuthStore } from './store';
import { homePathFor } from './redirect';
import { authApi } from './api';
import type { AuthError } from './types';
import { Alert } from '../../components/ui';
import emailIcon from '../../assets/figma/email.svg';
import arrowIcon from '../../assets/figma/arrow.svg';
import shieldIcon from '../../assets/figma/shield.svg';
import lockIcon from '../../assets/figma/lock.svg';
import './LoginPage.css';
type Step = 1 | 2 | 3 | 4;

function errorState(e: AuthError): { tone: 'error' | 'warning' | 'info'; title: string; body: string } {
  if (e.status === 429 || e.code === 'RATE_LIMITED') {
    return {
      tone: 'warning',
      title: 'Too many attempts',
      body: 'Please wait a moment — sign-in is temporarily rate-limited.',
    };
  }
  const msg = (e.message || '').toLowerCase();
  if (e.status === 409 || e.code === 'CONFLICT') {
    if (msg.includes('suspended') || msg.includes('deactivated')) {
      return {
        tone: 'error',
        title: 'Account deactivated',
        body: 'Your account has been deactivated. Contact your firm admin to regain access.',
      };
    }
    if (msg.includes('awaiting approval')) {
      return {
        tone: 'warning',
        title: 'Awaiting approval',
        body: 'Your account is awaiting approval by your Firm Admin. You will be able to sign in once approved.',
      };
    }
    if (msg.includes('rejected')) {
      return {
        tone: 'error',
        title: 'Invitation rejected',
        body: 'Your invitation was rejected by your Firm Admin. Contact them to request a new invitation.',
      };
    }
  }
  if (e.status === 400 || e.code === 'BAD_REQUEST') {
    if (msg.includes('invalid credentials')) {
      return {
        tone: 'error',
        title: 'Invalid credentials',
        body: 'The email or password you entered is incorrect. Please try again.',
      };
    }
  }
  return {
    tone: 'error',
    title: 'Sign-in failed',
    body: e.message || 'No account found for this email.',
  };
}

/** 6-cell segmented code input with auto-advance + backspace + paste. */
function CodeInput({
  value,
  onChange,
  disabled,
  invalid,
}: {
  value: string[];
  onChange: (next: string[]) => void;
  disabled?: boolean;
  invalid?: boolean;
}) {
  const refs = useRef<Array<HTMLInputElement | null>>([]);

  function commit(next: string[]) {
    onChange(next);
    const filled = next.join('').length;
    refs.current[Math.min(filled, 5)]?.focus();
  }

  return (
    <div className="flex items-center justify-between gap-2">
      {value.map((digit, i) => (
        <input
          key={i}
          ref={(el) => {
            refs.current[i] = el;
          }}
          type="text"
          inputMode="numeric"
          autoComplete="one-time-code"
          maxLength={1}
          disabled={disabled}
          value={digit}
          aria-label={`Digit ${i + 1}`}
          onChange={(e) => {
            const ch = e.target.value.replace(/\D/g, '').slice(-1);
            const next = [...value];
            next[i] = ch;
            commit(next);
          }}
          onKeyDown={(e) => {
            if (e.key === 'Backspace' && !value[i] && i > 0) {
              const next = [...value];
              next[i - 1] = '';
              commit(next);
            }
          }}
          onPaste={(e) => {
            e.preventDefault();
            const digits = e.clipboardData.getData('text').replace(/\D/g, '').slice(0, 6).split('');
            const next = Array.from({ length: 6 }, (_, j) => digits[j] ?? '');
            commit(next);
          }}
          className={`h-14 min-w-0 w-12 rounded-lg border bg-white text-center font-mono text-[25px] font-medium text-[#05042A] outline-none transition-colors focus:border-[#8F41FF] ${
            invalid ? 'border-red-400' : 'border-[#DFD8FF]'
          } ${disabled ? 'opacity-50' : ''}`}
        />
      ))}
    </div>
  );
}

export default function LoginPage({ preview }: { preview?: 'login' | 'password' | 'verify-email' | 'verify-mfa' | 'forgot-password' }) {
  const navigate = useNavigate();
  const login = useAuthStore((s) => s.login);
  const loginWithCode = useAuthStore((s) => s.loginWithCode);
  const completeMfa = useAuthStore((s) => s.completeMfa);
  const cancelMfa = useAuthStore((s) => s.cancelMfa);
  const cancelTempPassword = useAuthStore((s) => s.cancelTempPassword);
  const mfaChallenge = useAuthStore((s) => s.mfaChallenge);
  const tempPasswordChallenge = useAuthStore((s) => s.tempPasswordChallenge);
  const status = useAuthStore((s) => s.status);
  const error = useAuthStore((s) => s.error);
  const clearError = useAuthStore((s) => s.clearError);

  // A pending MFA challenge resumes at the code step; temp-password goes
  // straight to /force-password-change (no OTP step). The forgot-password
  // design frame opens directly on the reset-code step (4).
  const [step, setStep] = useState<Step>(() => {
    if (preview === 'password') return 2;
    if (preview === 'forgot-password') return 4;
    if (preview && preview !== 'login') return 3;
    const stored = useAuthStore.getState();
    if (stored.mfaChallenge) return 3;
    return 1;
  });
  const [otpDebugCode, setOtpDebugCode] = useState<string | null>(null);
  const [sending, setSending] = useState(false);
  const [resendAt, setResendAt] = useState(
    preview === 'verify-email' || preview === 'forgot-password' ? Date.now() + 45000 : 0,
  );
  const [now, setNow] = useState(Date.now);
  const resendSeconds = Math.max(0, Math.ceil((resendAt - now) / 1000));
  useEffect(() => {
    if (!resendAt) return;
    const timer = window.setInterval(() => {
      const current = Date.now();
      setNow(current);
      if (current >= resendAt) window.clearInterval(timer);
    }, 1000);
    return () => window.clearInterval(timer);
  }, [resendAt]);
  // /designs/login and /designs/password mirror their Figma frames: the
  // login frame shows an empty field with the sarah.m placeholder, the
  // password frame echoes "sarah.m@brightview.co.uk". The verify previews
  // keep a prefilled address so their echoed state is testable.
  const [email, setEmail] = useState(
    preview === 'login'
      ? ''
      : preview === 'verify-mfa' || preview === 'password' || preview === 'forgot-password'
        ? 'sarah.m@brightview.co.uk'
        : preview
          ? 'example@gmail.com'
          : useAuthStore.getState().mfaChallenge?.email
            ?? useAuthStore.getState().tempPasswordChallenge?.email
            ?? '',
  );
  const [password, setPassword] = useState('');
  const [showPassword, setShowPassword] = useState(false);
  const [cells, setCells] = useState<string[]>(Array(6).fill(''));
  const [cooldown, setCooldown] = useState(0);
  /**
   * Preview (design) mode shows a dummy code in the "no email provider"
   * dev box so the verify screens render like the Figma mocks; the real
   * flow gets the backend's debugCode instead (identity-service debug).
   */
  const dummyDevCode = () => String(Math.floor(100000 + Math.random() * 900000));
  const [devCode, setDevCode] = useState<string | null>(
    preview === 'verify-email' || preview === 'verify-mfa' ? dummyDevCode() : null,
  );
  const [sendError, setSendError] = useState<AuthError | null>(null);

  // ── Forgot-password flow (PRD §5.5: reset via email OTP) ────────────────
  // step 4: email prefilled from step 2 (or the preview frame) → send the
  // 6-digit reset code (step 3 UI with reset messaging) → verify + set the
  // new password → "Sign in with your new password".
  const [resetDone, setResetDone] = useState(false);
  const [resetPassword, setResetPassword] = useState('');
  const [resetConfirm, setResetConfirm] = useState('');

  const isRateLimited = error?.status === 429 || error?.code === 'RATE_LIMITED';

  // 429 → 30s lock (mirrors the backend cooldown window; the design shows 0:30).
  useEffect(() => {
    if (!isRateLimited) return;
    setCooldown(30);
    const t = setInterval(() => setCooldown((c) => (c <= 1 ? 0 : c - 1)), 1000);
    return () => clearInterval(t);
  }, [isRateLimited]);

  const busy = status === 'loading';
  const locked = isRateLimited && cooldown > 0;
  const code = cells.join('');
  const mapped = error ? errorState(error) : null;

  /** Where a signed-in user lands: platform staff in the ops console, the
   *  STAFF role in its own dashboard, the rest in the firm workspace.
   *  Reads the role the store just updated. */
  const homePath = () => homePathFor(useAuthStore.getState().user?.roleName);

  /** Step 1 → 2: the Figma flow moves to the password screen (no code is
   *  requested yet — OTP is only offered as the "Log in with OTP" fallback). */
  async function onSendCode(e: FormEvent) {
    e.preventDefault();
    if (!email.trim()) {
      setSendError({ status: 400, code: 'BAD_REQUEST', message: 'Enter your email to continue' });
      return;
    }
    if (!preview) clearError();
    setSendError(null);
    setCells(Array(6).fill(''));
    setStep(2);
  }

  /**
   * Step 2 → success: posts to /login. MFA-gated accounts get a challenge
   * pair (no refresh token) and must complete the OTP step. Temp-password
   * onboarding accounts also get a challenge pair but skip OTP entirely —
   * they go straight to /force-password-change.
   */
  async function onPassword(e: FormEvent) {
    e.preventDefault();
    if (!preview) clearError();
    setSendError(null);
    if (busy) return;
    if (preview) {
      navigate(preview === 'verify-mfa' ? '/designs/staff-home' : '/designs/dashboard');
      return;
    }
    const ok = await login({ email: email.trim(), password });
    if (!ok) return;
    const challenge = useAuthStore.getState().mfaChallenge;
    const tempChallenge = useAuthStore.getState().tempPasswordChallenge;
    if (tempChallenge) {
      // Temp-password onboarding: skip OTP, go straight to password change.
      navigate('/force-password-change');
      return;
    }
    if (challenge) {
      // MFA: request the login code and move to code step.
      setCells(Array(6).fill(''));
      try {
        const res = await authApi.sendLoginCode(challenge.email);
        setDevCode(res.debugCode ?? null);
        setStep(3);
      } catch (err) {
        cancelMfa();
        setSendError(err as AuthError);
      }
      return;
    }
    navigate(homePath());
  }

  /** "Log in with OTP" fallback (Figma 328:985): request the code and move to
   *  the code screen. */
  async function onSwitchOtp() {
    if (sending || resendSeconds) return;
    setSending(true);
    if (!preview) clearError();
    setSendError(null);
    try {
      if (preview) {
        setDevCode(dummyDevCode());
      } else {
        const res = await authApi.sendLoginCode(email.trim());
        setOtpDebugCode(res.debugCode ?? null);
      }
      setCells(Array(6).fill(''));
      setStep(3);
      setNow(Date.now());
      setResendAt(Date.now() + 45000);
    } catch (err) {
      setSendError(err as AuthError);
    } finally {
      setSending(false);
    }
  }

  /** "Forgot your password?" (PRD §5.5): email is prefilled from step 2 →
   *  request the reset code and reuse the step-3 code UI with reset
   *  messaging. A design preview skips the send call entirely. */
  function startPasswordReset(e: FormEvent) {
    e.preventDefault();
    e.stopPropagation();
    setSendError(null);
    setCells(Array(6).fill(''));
    setDevCode(null);
    setOtpDebugCode(null);
    setResetPassword('');
    setResetConfirm('');
    setResetDone(false);
    if (preview) {
      setDevCode(dummyDevCode());
      setStep(4);
      return;
    }
    setStep(4);
    void (async () => {
      setSending(true);
      try {
        await authApi.sendPasswordReset(email.trim());
        setNow(Date.now());
        setResendAt(Date.now() + 45000);
      } catch (err) {
        setSendError(err as AuthError);
      } finally {
        setSending(false);
      }
    })();
  }

  /** Verify the reset code + set the new password (one call — the backend
   *  pairs them; all refresh sessions are revoked server-side). */
  async function onResetVerify(e: FormEvent) {
    e.preventDefault();
    if (busy || sending) return;
    if (code.length !== 6) return;
    if (resetPassword.length < 10) {
      setSendError({ status: 400, code: 'BAD_REQUEST', message: 'Password must be at least 10 characters' });
      return;
    }
    if (resetPassword !== resetConfirm) {
      setSendError({ status: 400, code: 'BAD_REQUEST', message: 'Passwords do not match' });
      return;
    }
    setSendError(null);
    if (preview) {
      setResetDone(true);
      return;
    }
    setSending(true);
    try {
      await authApi.verifyPasswordReset({ email: email.trim(), code, newPassword: resetPassword });
      setResetDone(true);
    } catch (err) {
      setSendError(err as AuthError);
    } finally {
      setSending(false);
    }
  }

  const onVerify = useCallback(
    async (e?: FormEvent) => {
      e?.preventDefault();
      if (!preview) clearError();
      if (code.length !== 6) return;
      if (preview) { navigate(preview === 'verify-mfa' ? '/designs/staff-home' : '/designs/dashboard'); return; }
      if (mfaChallenge) {
        // MFA path: exchange the challenge token + code for the real session.
        const ok = await completeMfa(code);
        if (ok) navigate(homePathFor(useAuthStore.getState().user?.roleName));
        return;
      }
      // Regular email-code sign-in: exchange code for tokens, go home.
      const ok = await loginWithCode(email.trim(), code);
      if (ok) navigate(homePath());
    },
    [code, email, loginWithCode, completeMfa, mfaChallenge, navigate, clearError, preview]
  );

  async function onResend() {
    if (sending || resendSeconds) return;
    setSending(true);
    if (!preview) clearError();
    setSendError(null);
    try {
      if (step === 4) {
        // Reset-code resend → the password-reset endpoint, not login-code.
        if (preview) {
          setDevCode(dummyDevCode());
        } else {
          await authApi.sendPasswordReset(email.trim());
        }
      } else {
        const res = preview ? {debugCode:null} : await authApi.sendLoginCode(email.trim());
        setDevCode(res.debugCode ?? null);
      }
      setNow(Date.now());
      setResendAt(Date.now() + 45000);
    } catch (err) {
      setSendError(err as AuthError);
    } finally {
      setSending(false);
    }
  }

  const sendMapped = sendError ? errorState(sendError) : null;

  return (
    <main className="login-page">
      {step === 2 || step === 4 ? (
        <button
          type="button"
          className="login-back"
          onClick={() => {
            if (preview) {
              navigate('/designs/login');
            } else {
              setStep(1);
              setPassword('');
            }
          }}
        >
          &larr; Change email
        </button>
      ) : (
        <a className="login-back" href={preview ? '/designs/login' : '/'}>
          &larr; Back to home
        </a>
      )}
      <div className="login-layout">
        <section className="login-brand">
          <div className="login-logo" role="img" aria-label="Haawks Decloud" />
          <div className="login-intro">
            <h1>UK-domiciled, encrypted,<br />audit-ready cloud storage</h1>
            <p>A client-focused, compliance-driven alternative to generic cloud storage for accountancy firms.</p>
          </div>
          <div className="login-illustration" aria-hidden="true" />
        </section>
        <section className={
          step === 2
            ? 'login-card login-pw-card'
            : step === 3 || step === 4
              ? 'login-card verify-card'
              : 'login-card'
        }>
          {preview === 'verify-mfa' ? <p className="mfa-badge">Two-factor authentication</p> : step === 1 ? (
            /* Figma 313:1953/313:1956: [① Enter Email] ——— [② Log in] */
            <ol className="login-progress" aria-label="Sign-in progress">
              <li aria-current="step"><span>1</span>Enter Email</li>
              <li><span>2</span>Log in</li>
            </ol>
          ) : (
            /* Full stepper (Figma 338:680): [✓ Enter Email] —connector— [② Log in] */
            <div className="login-progress-compact" aria-label="Sign-in progress">
              <span>
                {/* Figma 338:683: white check stroke inside the #6c42f5 badge */}
                <b className="badge-done" aria-hidden="true">
                  <svg width="14" height="14" viewBox="0 0 14 14" fill="none" xmlns="http://www.w3.org/2000/svg">
                    <path d="M2.5 7.4l3.2 3.2L11.5 4" stroke="white" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" />
                  </svg>
                </b>
                <span>Enter Email</span>
              </span>
              <i className="connector" aria-hidden="true" />
              <span aria-current={step === 4 ? undefined : 'step'}><b>2</b><span>Log in</span></span>
              {step === 4 ? (
                <>
                  <i className="connector" aria-hidden="true" />
                  <span aria-current="step"><b>3</b><span>Reset</span></span>
                </>
              ) : null}
            </div>
          )}
          {step === 1 ? (
            <>
              <h2>Sign in to Haawks Decloud</h2>
              <p className="login-description">Enter your work email to continue.</p>
              {sendMapped ? (
                <div className="mt-4">
                  <Alert tone={sendMapped.tone}>
                    <p className="font-medium">{sendMapped.title}</p>
                    <p className="mt-1 text-sm">{sendMapped.body}</p>
                  </Alert>
                </div>
              ) : null}

              <form onSubmit={onSendCode} className="login-email-form">
                <label htmlFor="login-email">Email address</label>
                <div className="login-email-field">
                  <img src={emailIcon} alt="" />
                  <input id="login-email" type="email" autoComplete="email" required value={email}
                    onChange={(e) => setEmail(e.target.value)} placeholder="sarah.m@brightview.co.uk" />
                </div>
                <button type="submit" className="login-submit">
                  Log in <img src={arrowIcon} alt="" />
                </button>
              </form>
            </>
          ) : step === 2 ? (
            /* Password step — Figma "Firm admin · Log in with password" (334:745) */
            <>
              <h2>Enter your password</h2>
              <p className="login-email-echo">{email}</p>

              {mapped ? (
                <div className="mt-4">
                  <Alert tone={mapped.tone}>
                    <p className="font-medium">{mapped.title}</p>
                    <p className="mt-1 text-sm">{mapped.body}</p>
                  </Alert>
                </div>
              ) : null}

              <form onSubmit={onPassword} className="login-password-form">
                <label htmlFor="login-password">Password</label>
                <span className="login-password-field">
                  <img src={lockIcon} alt="" />
                  <input
                    id="login-password"
                    type={showPassword ? 'text' : 'password'}
                    autoComplete="current-password"
                    required
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                    placeholder="Password"
                  />
                  {/* Show/hide password toggle */}
                  <button
                    type="button"
                    className="login-password-eye"
                    aria-label={showPassword ? 'Hide password' : 'Show password'}
                    onClick={() => setShowPassword((v) => !v)}
                  >
                    {showPassword ? (
                      <svg width="20" height="20" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">
                        <path d="M3 3l18 18" stroke="#7A788C" strokeWidth="1.8" strokeLinecap="round" />
                        <path d="M10.6 10.6a2.4 2.4 0 003.4 3.4M6.5 6.8C4.3 8.2 2.9 10 2 12c1.6 3.6 5 6 8.5 6 1.4 0 2.8-.4 4-1.1m2.6-2.6c.7-.6 1.3-1.3 1.9-2.1 1.2-1.4 2-3.2 2.1-5-1.6-3.6-5-6-8.5-6-1.4 0-2.8.4-4 1.1" stroke="#7A788C" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" />
                      </svg>
                    ) : (
                      <svg width="20" height="20" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">
                        <path d="M2.5 12C4.2 8.4 7.5 5.5 12 5.5s7.8 2.9 9.5 6.5c-1.7 3.6-5 6.5-9.5 6.5S4.2 15.6 2.5 12z" stroke="#7A788C" strokeWidth="1.8" strokeLinejoin="round" />
                        <circle cx="12" cy="12" r="3" stroke="#7A788C" strokeWidth="1.8" />
                      </svg>
                    )}
                  </button>
                </span>
                <button type="submit" disabled={busy || password.length === 0} className="login-submit">
                  {busy ? 'Signing in…' : 'Log in'}
                </button>
                <span className="login-or-divider" aria-hidden="true">
                  <i />or<i />
                </span>
                <button type="button" className="login-otp-switch" disabled={busy || sending} onClick={onSwitchOtp}>
                  Log in with OTP
                </button>
                <p className="login-otp-helper">Use a one-time code sent to your email instead.</p>
                {/* PRD §5.5: forgot-password — resets via the email OTP, no
                    current-password proof. The email prefills from this step. */}
                <button
                  type="button"
                  className="login-otp-switch"
                  disabled={busy || sending || !email.trim()}
                  onClick={startPasswordReset}
                >
                  Forgot your password?
                </button>
              </form>
            </>
          ) : (
            <>
              {/* MFA sign-in challenge (step 3) vs. password reset (step 4):
                  same code-input UI, different messaging. */}
              <h2>
                {step === 4
                  ? 'Reset your password'
                  : preview === 'verify-mfa' || mfaChallenge ? 'Verify your sign-in' : 'Verify your email'}
              </h2>
              <p className="login-description">
                {step === 4 ? (
                  <>Reset the password for <strong>{email}</strong> — enter the 6-digit code from the reset email, then choose a new password.</>
                ) : preview === 'verify-mfa' || mfaChallenge ? (
                  'Enter the 6-digit code sent to ' + email + ' to complete two-factor authentication.'
                ) : (
                  <>'Enter the 6-digit verification code sent to'<br/><strong>{email}</strong></>
                )}
              </p>

              {devCode ? (
                <p className="mt-3 rounded-lg bg-slate-50 px-3 py-2 font-mono text-xs text-slate-500">
                  dev (no email provider): your code is <span className="font-bold text-slate-800">{devCode}</span>
                </p>
              ) : null}

              {mapped ? (
                <div className="mt-4">
                  <Alert tone={mapped.tone}>
                    <p className="font-medium">{mapped.title}</p>
                    <p className="mt-1 text-sm">{mapped.body}</p>
                    {isRateLimited && cooldown > 0 ? (
                      <p className="mt-1 text-xs opacity-80">
                        Try again in <span className="font-mono">0:{String(cooldown).padStart(2, '0')}</span>
                      </p>
                    ) : null}
                  </Alert>
                </div>
              ) : null}

              {sendMapped ? (
                <div className="mt-4">
                  <Alert tone={sendMapped.tone}>
                    <p className="text-sm">{sendMapped.body}</p>
                  </Alert>
                </div>
              ) : null}

              <form onSubmit={step === 4 ? onResetVerify : onVerify} className="mt-5 space-y-4">
                <p className="font-semibold">{step === 4 ? 'Reset code' : 'Verification code'}</p>
                <CodeInput value={cells} onChange={setCells} disabled={locked} invalid={Boolean(error)} />

                {/* Dev-only: show the OTP code for easy copy-paste */}
                {otpDebugCode && !locked && (
                  <div className="mt-3 p-3 bg-violet-50 border border-violet-200 rounded-md">
                    <p className="text-xs text-violet-700 font-medium mb-1">Dev mode — your verification code:</p>
                    <p className="text-2xl font-mono font-bold text-violet-900 tracking-widest">{otpDebugCode}</p>
                  </div>
                )}

                {/* Step 4: the new password is set in the same call as the
                    code verify — no ticket step, all sessions revoke after. */}
                {step === 4 ? (
                  resetDone ? (
                    <div className="mt-4 rounded-lg bg-emerald-50 border border-emerald-200 px-3 py-2">
                      <p className="text-sm font-medium text-emerald-800">Password updated.</p>
                      <p className="text-xs text-emerald-700">You can now sign in with your new password.</p>
                      <button
                        type="button"
                        className="login-submit mt-3"
                        onClick={() => {
                          setStep(2);
                          setResetDone(false);
                          setResetPassword('');
                          setResetConfirm('');
                          setPassword(resetPassword);
                        }}
                      >
                        Sign in
                      </button>
                    </div>
                  ) : (
                    <>
                      <div>
                        <label htmlFor="reset-password">New password</label>
                        <input
                          id="reset-password"
                          type="password"
                          autoComplete="new-password"
                          minLength={10}
                          value={resetPassword}
                          onChange={(e) => setResetPassword(e.target.value)}
                          placeholder="At least 10 characters"
                          className="mt-1 w-full rounded-lg border border-[#DFD8FF] bg-white px-3 py-2.5 text-[15px] outline-none transition-colors focus:border-[#8F41FF]"
                        />
                      </div>
                      <div>
                        <label htmlFor="reset-password-confirm">Confirm new password</label>
                        <input
                          id="reset-password-confirm"
                          type="password"
                          autoComplete="new-password"
                          value={resetConfirm}
                          onChange={(e) => setResetConfirm(e.target.value)}
                          placeholder="Repeat the new password"
                          className="mt-1 w-full rounded-lg border border-[#DFD8FF] bg-white px-3 py-2.5 text-[15px] outline-none transition-colors focus:border-[#8F41FF]"
                        />
                      </div>
                    </>
                  )
                ) : null}

                <button
                  type="submit"
                  disabled={
                    busy || sending || locked
                    || code.length !== 6
                    || (step === 4 && !resetDone && (resetPassword.length < 10 || resetPassword !== resetConfirm))
                  }
                  className="login-submit"
                >
                  {busy || sending
                    ? 'Working…'
                    : locked
                      ? `Wait 0:${String(cooldown).padStart(2, '0')}`
                      : step === 4
                        ? 'Verify code & set password'
                        : preview === 'verify-mfa' || mfaChallenge
                          ? 'Verify and sign in'
                          : 'Verify and continue'}
                </button>

                <div className="flex items-center justify-between text-[14px]">
                  <button
                    type="button"
                    onClick={() => {
                      if (preview) { navigate('/designs/login'); return; }
                      if (mfaChallenge) cancelMfa();
                      if (tempPasswordChallenge) cancelTempPassword();
                      setStep(1);
                      setResetDone(false);
                      setCells(Array(6).fill(''));
                    }}
                    className="font-semibold hover:underline"
                  >
                    ← Use a different email
                  </button>
                  {!resetDone ? (
                    <button
                      type="button"
                      onClick={onResend}
                      disabled={locked || sending || resendSeconds > 0}
                      className="font-semibold hover:underline disabled:opacity-50"
                      style={{ color: '#8F41FF' }}
                    >
                      {resendSeconds ? 'Resend in ' + resendSeconds + ' seconds' : 'Resend code'}
                    </button>
                  ) : null}
                </div>
              </form>
            </>
          )}

          {step === 1 ? (
            <aside className="login-security">
              <img src={shieldIcon} alt="" />
              <p>You can log in with your password or a one-time code sent by email.</p>
            </aside>
          ) : step === 3 || step === 4 ? (
            /* The Figma password card (334:745) ends after the OTP pill. */
            <aside className="login-security">
              <img src={shieldIcon} alt="" />
              <p>{step === 4
                ? (resetDone
                  ? 'All sessions on other devices were signed out when you reset the password.'
                  : 'If the code expires, request a new one — it stays valid for 5 minutes.')
                : preview === 'verify-mfa' || mfaChallenge
                  ? 'If the code expires, request a new one — the challenge stays valid for 5 minutes.'
                  : <>We keep your account and data secure with <span>email verification and enterprise-grade security.</span></>}</p>
            </aside>
          ) : null}
        </section>
      </div>
      {/* Figma 313:1980: centered white pill — resumes the saved registration
          draft (Onboarding auto-loads haawks.registration.draft.v1). */}
      <footer className="login-registration">
        <a
          className="login-resume-pill"
          href={preview ? '/designs/firm-details' : '/register'}
        >
          New Here? <span className="login-reg-link">Register Your Firm</span> <span aria-hidden="true">&rarr;</span>
        </a>
      </footer>
    </main>
  );
}
