import { del, get, post } from './http';

/**
 * Mirrors identity-service's DeviceController (`/api/v1/devices`). All
 * routes are BFF-pattern: the JWT filter publishes the trusted user context,
 * so the caller only ever sees / can manage their own devices. The Vite dev
 * proxy routes `/api/v1/devices` to the identity service, so these relative
 * URLs just work.
 */
const BASE = '/api/v1/devices';

/** A row as returned by GET /devices. */
export interface Device {
  id: string;
  deviceName: string;
  deviceType: string;
  lastUsedAt: string;
  createdAt: string;
}

/** The auto-lock timer payload (GET / POST /devices/auto-lock). 0 = off. */
export interface AutoLock {
  autoLockMinutes: number;
}

export const deviceApi = {
  /** Active (non-revoked) devices for the current user. */
  list: () => get<Device[]>(BASE),

  /** Revoke / end a device session (204 No Content on success). */
  revoke: (deviceId: string) => del<void>(`${BASE}/${deviceId}`),

  /** The caller's auto-lock timer in minutes (0 = disabled). */
  getAutoLock: () => get<AutoLock>(`${BASE}/auto-lock`),

  /** Set the caller's auto-lock timer. 0 disables; the backend clamps to [0,480]. */
  setAutoLock: (minutes: number) =>
    post<AutoLock>(`${BASE}/auto-lock`, { autoLockMinutes: minutes }),
};
