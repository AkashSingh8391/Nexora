import axios, { AxiosError } from 'axios';
import { authClient } from '../../lib/api/authClient';
import type {
  AuthError,
  LoginPayload,
  MfaStatus,
  OtpRequest,
  OtpResponse,
  PasswordResetSendResponse,
  PasswordResetVerifyPayload,
  RegisterPayload,
  RegisterResponse,
  SendLoginCodeResponse,
  TokenPair,
  VerifyCodeRequest,
  VerifyMfaPayload,
  VerifyOtpRequest,
  VerifyOtpResponse,
} from './types';

/** Body shape the identity-service error/verify endpoints may return. */
interface ApiBody {
  error?: string;
  message?: string;
  accessToken?: string | null;
  refreshToken?: string | null;
  expiresIn?: number;
}

const BASE = '/api/v1/auth';

export const authApi = {
  login(payload: LoginPayload): Promise<TokenPair> {
    return post<TokenPair>(`${BASE}/login`, payload);
  },

  register(payload: RegisterPayload): Promise<RegisterResponse> {
    return post<RegisterResponse>(`${BASE}/register`, payload);
  },

  refresh(refreshToken: string): Promise<TokenPair> {
    return post<TokenPair>(`${BASE}/refresh`, { refreshToken });
  },

  logout(refreshToken: string, accessToken: string): Promise<void> {
    return axios
      .post(
        `${BASE}/logout`,
        null,
        {
          params: { refreshToken },
          headers: { Authorization: `Bearer ${accessToken}` },
        }
      )
      .then(() => undefined);
  },

  sendOtp(payload: OtpRequest): Promise<OtpResponse> {
    return post<OtpResponse>(`${BASE}/send-otp`, payload);
  },

  verifyOtp(payload: VerifyOtpRequest): Promise<VerifyOtpResponse> {
    return post<VerifyOtpResponse>(`${BASE}/verify`, payload);
  },

  /** Step 1 of the email-code login ("Enter Email"): request a 6-digit code. */
  sendLoginCode(email: string): Promise<SendLoginCodeResponse> {
    return post<SendLoginCodeResponse>(`${BASE}/login-code`, { email });
  },

  /** Step 2 of the email-code login ("Verify Code"): exchange the code for tokens. */
  verifyCode(payload: VerifyCodeRequest): Promise<TokenPair> {
    return post<TokenPair>(`${BASE}/verify-code`, payload);
  },

  // ── MFA (Gap 2: "Require MFA for Firm Admins") ──────────────────────────
  /**
   * Bearer-authed: the Security page toggles MFA with the current session's
   * access token. Rides authClient so the live token is attached; 401 here
   * means the session is dead and the UI surfaces it (no retry — the
   * /api/v1/auth prefix opts authClient out of refresh loops).
   */
  enableMfa(): Promise<MfaStatus> {
    return authClient.post<MfaStatus>(`${BASE}/mfa/enable`).then((r) => r.data);
  },

  /** Bearer-authed; 204 No Content on success. */
  disableMfa(): Promise<void> {
    return authClient.post<void>(`${BASE}/mfa/disable`).then(() => undefined);
  },

  /**
   * Second factor: public endpoint (no access token yet). Exchanges the
   * challenge JWT from a challenge-pair /login + the 6-digit login code
   * for the full token pair.
   */
  verifyMfa(payload: VerifyMfaPayload): Promise<TokenPair> {
    return post<TokenPair>(`${BASE}/mfa/verify`, payload);
  },

  /** Dev-only: complete the temp-password onboarding by setting a permanent password. */
  forcePasswordChange(newPassword: string, challengeToken?: string): Promise<void> {
    return axios.post<void>(`${BASE}/force-password-change`, { newPassword },
      challengeToken ? { headers: { Authorization: `Bearer ${challengeToken}` } } : undefined
    ).then(() => undefined);
  },

  // ── Forgot-password (PRD §5.5: reset via email OTP) ────────────────────
  /** Step 1: request the 6-digit reset code for the account email. */
  sendPasswordReset(email: string): Promise<PasswordResetSendResponse> {
    return post<PasswordResetSendResponse>(`${BASE}/password-reset/send`, { email });
  },

  /** Step 2: exchange code + new password for the reset (all refresh
   *  sessions are revoked server-side; the user then signs in normally). */
  verifyPasswordReset(payload: PasswordResetVerifyPayload): Promise<void> {
    return post<PasswordResetSendResponse>(`${BASE}/password-reset/verify`, payload)
      .then(() => undefined);
  },
};

async function post<T>(url: string, body: unknown): Promise<T> {
  try {
    const { data } = await axios.post<T>(url, body, { withCredentials: false });
    return data;
  } catch (err) {
    const ax = err as AxiosError<ApiBody>;
    const status = ax.response?.status;
    // verify-otp returns 401 with a body on failure; keep it as an error.
    throw toAuthError(ax, status);
  }
}

function toAuthError(ax: AxiosError<ApiBody>, status?: number): AuthError {
  const body = ax.response?.data;
  const code = typeof body?.error === 'string' ? body.error : undefined;
  const message =
    (typeof body?.message === 'string' && body.message) ||
    ax.message ||
    'Request failed';
  return { status, code, message };
}
