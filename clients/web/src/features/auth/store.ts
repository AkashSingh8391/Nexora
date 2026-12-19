import { create } from 'zustand';
import { persist, createJSONStorage } from 'zustand/middleware';
import { authApi } from './api';
import type {
  AuthError,
  LoginPayload,
  RegisterPayload,
  TokenPair,
  UserInfo,
} from './types';

export const WILDCARD = '*';

/**
 * Held while an MFA-challenge login is awaiting the second-factor code.
 * The challenge token is a 5-minute JWT — intentionally NOT persisted, so a
 * reload simply returns the user to the start of sign-in.
 */
export interface MfaChallenge {
  email: string;
  mfaToken: string;
  /** The challenge-pair's user payload (mfaEnabled is true on it). */
  user: UserInfo;
}

/**
 * Dev-only: held while a temp-password login is awaiting a permanent password.
 * The user authenticated with the temporary credential and must set a new one.
 */
export interface TempPasswordChallenge {
  email: string;
  tempToken: string;
  user: UserInfo;
}

export interface AuthState {
  user: UserInfo | null;
  accessToken: string | null;
  refreshToken: string | null;
  permissions: string[];
  status: 'idle' | 'loading';
  error: AuthError | null;
  /** Set when /login returned an MFA challenge pair (mfaEnabled=true). */
  mfaChallenge: MfaChallenge | null;
  /** Set when /login returned a temp-password challenge (mustChangePassword=true). */
  tempPasswordChallenge: TempPasswordChallenge | null;
}

export interface AuthActions {
  login: (payload: LoginPayload) => Promise<boolean>;
  loginWithCode: (email: string, code: string) => Promise<boolean>;
  register: (payload: RegisterPayload) => Promise<boolean>;
  refresh: (token: string) => Promise<boolean>;
  /** Exchange the MFA challenge token + 6-digit code for the real session. */
  completeMfa: (code: string) => Promise<boolean>;
  /** Abandon a pending MFA challenge (user backed out of sign-in). */
  cancelMfa: () => void;
  /** Abandon a pending temp-password challenge. */
  cancelTempPassword: () => void;
  logout: () => Promise<void>;
  clearError: () => void;
  hasPermission: (perm: string) => boolean;
}

export type AuthStore = AuthState & AuthActions;

function parsePermissions(raw: string | null | undefined): string[] {
  if (!raw) return [];
  try {
    const parsed: unknown = JSON.parse(raw);
    if (Array.isArray(parsed)) return parsed.map(String);
    return [String(parsed)];
  } catch {
    return [];
  }
}

/** Persisted session from a normal token pair. */
function sessionFrom(pair: TokenPair) {
  return {
    user: pair.user,
    accessToken: pair.accessToken,
    refreshToken: pair.refreshToken,
    permissions: parsePermissions(pair.user.permissions),
    status: 'idle' as const,
  };
}

export const useAuthStore = create<AuthStore>()(
  persist(
    (set, get) => ({
      user: null,
      accessToken: null,
      refreshToken: null,
      permissions: [],
      status: 'idle',
      error: null,
      mfaChallenge: null,
      tempPasswordChallenge: null,

      hasPermission: (perm) => {
        const perms = get().permissions;
        return perms.includes(WILDCARD) || perms.includes(perm);
      },

      login: async (payload) => {
        set({ status: 'loading', error: null });
        try {
          const pair: TokenPair = await authApi.login(payload);
          // Temp-password onboarding challenge: mustChangePassword=true,
          // no refresh token. Stash separately from MFA so the OTP verify
          // step uses /verify-code (not /mfa/verify).
          if (pair.refreshToken === null && pair.user.mustChangePassword) {
            set({
              user: null,
              accessToken: null,
              refreshToken: null,
              tempPasswordChallenge: {
                email: payload.email,
                tempToken: pair.accessToken,
                user: pair.user,
              },
              status: 'idle',
            });
            return true;
          }
          // MFA challenge pair (mfaEnabled=true).
          if (pair.refreshToken === null) {
            set({
              user: null,
              accessToken: null,
              refreshToken: null,
              mfaChallenge: {
                email: payload.email,
                mfaToken: pair.accessToken,
                user: pair.user,
              },
              status: 'idle',
            });
            return true;
          }
          set({ ...sessionFrom(pair), mfaChallenge: null, tempPasswordChallenge: null });
          return true;
        } catch (e) {
          set({ status: 'idle', error: (e as AuthError) ?? null, mfaChallenge: null, tempPasswordChallenge: null });
          return false;
        }
      },

      loginWithCode: async (email, code) => {
        set({ status: 'loading', error: null });
        try {
          const pair: TokenPair = await authApi.verifyCode({ email, code });
          if (pair.refreshToken === null && pair.user.mustChangePassword) {
            set({
              user: null,
              accessToken: null,
              refreshToken: null,
              tempPasswordChallenge: { email, tempToken: pair.accessToken, user: pair.user },
              status: 'idle',
            });
            return true;
          }
          if (pair.refreshToken === null) {
            set({
              user: null,
              accessToken: null,
              refreshToken: null,
              mfaChallenge: { email, mfaToken: pair.accessToken, user: pair.user },
              status: 'idle',
            });
            return true;
          }
          set({ ...sessionFrom(pair), mfaChallenge: null, tempPasswordChallenge: null });
          return true;
        } catch (e) {
          set({ status: 'idle', error: (e as AuthError) ?? null, mfaChallenge: null, tempPasswordChallenge: null });
          return false;
        }
      },

      completeMfa: async (code) => {
        const challenge = get().mfaChallenge;
        if (!challenge) return false;
        set({ status: 'loading', error: null });
        try {
          const pair: TokenPair = await authApi.verifyMfa({
            email: challenge.email,
            code,
            mfaToken: challenge.mfaToken,
          });
          set({
            ...sessionFrom(pair),
            mfaChallenge: null,
            tempPasswordChallenge: null,
          });
          return true;
        } catch (e) {
          set({ status: 'idle', error: (e as AuthError) ?? null });
          return false;
        }
      },

      cancelMfa: () => set({ mfaChallenge: null, error: null, status: 'idle' }),
      cancelTempPassword: () => set({ tempPasswordChallenge: null, error: null, status: 'idle' }),

      register: async (payload) => {
        set({ status: 'loading', error: null });
        try {
          await authApi.register(payload);
          set({ status: 'idle' });
          return true;
        } catch (e) {
          set({ status: 'idle', error: (e as AuthError) ?? null });
          return false;
        }
      },

      refresh: async (token) => {
        try {
          const pair = await authApi.refresh(token);
          set({
            user: pair.user,
            accessToken: pair.accessToken,
            refreshToken: pair.refreshToken,
            permissions: parsePermissions(pair.user.permissions),
          });
          return true;
        } catch {
          return false;
        }
      },

      logout: async () => {
        const { accessToken, refreshToken } = get();
        if (accessToken && refreshToken) {
          void authApi.logout(refreshToken, accessToken).catch(() => undefined);
        }
        set({
          user: null,
          accessToken: null,
          refreshToken: null,
          permissions: [],
          status: 'idle',
          error: null,
          mfaChallenge: null,
          tempPasswordChallenge: null,
        });
      },

      clearError: () => set({ error: null }),
    }),
    {
      name: 'nexora-auth',
      storage: createJSONStorage(() => localStorage),
      partialize: (s) => ({
        user: s.user,
        accessToken: s.accessToken,
        refreshToken: s.refreshToken,
        permissions: s.permissions,
      }),
    }
  )
);

export function useIsAuthenticated(): boolean {
  const accessToken = useAuthStore((s) => s.accessToken);
  const user = useAuthStore((s) => s.user);
  return Boolean(accessToken && user);
}
