// Mirrors the identity-service TokenPair/UserInfo contract.

export type RoleName =
  | 'END_USER'
  | 'FIRM_ADMIN'
  | 'STAFF'
  | 'CLIENT'
  | 'SYSTEM_ADMIN'
  | 'READ_ONLY';

export interface UserInfo {
  id: string;
  email: string;
  firstName: string | null;
  lastName: string | null;
  roleId: string;
  roleName: string;
  /** Raw JSON array of permission strings, e.g. '["firm:read","firm:write"]' or '["*"]'. */
  permissions: string;
  /** Account status: PENDING (verify email) | ACTIVE | SUSPENDED. Drives the shell banner. */
  status?: string;
  /** MFA (Gap 2): true when the account must complete the second-factor step at login. */
  mfaEnabled?: boolean;
  /** Dev-only temp-password onboarding: true when the user must set a permanent password. */
  mustChangePassword?: boolean;
  firmId: string;
  tenantId: string;
}

export interface TokenPair {
  accessToken: string;
  /**
   * Null on an MFA challenge pair: /login returns a short-lived challenge
   * JWT (5 min) and no refresh token until /mfa/verify completes.
   */
  refreshToken: string | null;
  expiresIn: number;
  user: UserInfo;
}

/** Body of POST /api/v1/auth/mfa/verify (public — the challenge token is the gate). */
export interface VerifyMfaPayload {
  email: string;
  /** 6-digit code from the login-code store (the MVP second factor). */
  code: string;
  /** The short-lived challenge JWT returned by /login. */
  mfaToken: string;
}

/** Response of POST /api/v1/auth/mfa/enable. */
export interface MfaStatus {
  status: string;
  message: string;
}

export interface LoginPayload {
  email: string;
  password: string;
}

export interface RegisterPayload {
  onboardingProfile?: Record<string, string>;
  tenantId: string;
  firmName: string;
  adminEmail: string;
  adminPassword: string;
  companyNumber?: string;
  city?: string;
  postcode?: string;
  country?: string;
}

export interface RegisterResponse {
  firmId: string;
  userId: string;
  roleId: string;
  message: string;
}

export interface SendLoginCodeResponse {
  expiresIn: number;
  masked: string;
  /** Dev-only: the OTP code echoed so it can be displayed in the UI. */
  debugCode?: string | null;
  error?: string | null;
}

export interface VerifyCodeRequest {
  email: string;
  code: string;
}

export interface OtpRequest {
  phone: string;
}

export interface OtpResponse {
  expiresIn: number;
  masked: string;
  error?: string | null;
}

export interface VerifyOtpRequest {
  phone: string;
  code: string;
}

export interface VerifyOtpResponse {
  accessToken: string | null;
  refreshToken: string | null;
  expiresIn: number;
  error?: string | null;
}

/** Forgot-password (PRD §5.5): response of POST /api/v1/auth/password-reset/send|resend. */
export interface PasswordResetSendResponse {
  masked: string;
  expiresIn: number;
  error?: string | null;
}

/** Request body of POST /api/v1/auth/password-reset/verify — the new
 *  password travels with the code (single-use 5-min code, no ticket step). */
export interface PasswordResetVerifyPayload {
  email: string;
  code: string;
  newPassword: string;
}

export interface AuthError {
  status?: number;
  code?: string;
  message: string;
}
