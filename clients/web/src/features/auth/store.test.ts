import { beforeEach, describe, expect, it, vi } from 'vitest';
import { useAuthStore, WILDCARD } from './store';
import * as api from './api';

/**
 * §15.2 test baseline: first real test — the permission model that drives
 * the role-adaptive dashboard and permission-gated nav.
 */
describe('auth store permissions', () => {
  beforeEach(() => {
    useAuthStore.setState({
      user: null,
      accessToken: null,
      refreshToken: null,
      permissions: [],
      status: 'idle',
      error: null,
    });
  });

  it('wildcard grants every permission', () => {
    useAuthStore.setState({ permissions: [WILDCARD] });
    expect(useAuthStore.getState().hasPermission('user:manage')).toBe(true);
    expect(useAuthStore.getState().hasPermission('firm:write')).toBe(true);
    expect(useAuthStore.getState().hasPermission('anything:at-all')).toBe(true);
  });

  it('no wildcard: only listed permissions pass', () => {
    useAuthStore.setState({ permissions: ['files:read', 'files:write'] });
    expect(useAuthStore.getState().hasPermission('files:write')).toBe(true);
    expect(useAuthStore.getState().hasPermission('user:manage')).toBe(false);
  });

  it('empty permissions grant nothing', () => {
    useAuthStore.setState({ permissions: [] });
    expect(useAuthStore.getState().hasPermission('files:read')).toBe(false);
  });

  it('loginWithCode sets the session on success', async () => {
    const spy = vi
      .spyOn(api.authApi, 'verifyCode')
      .mockResolvedValueOnce({
        accessToken: 'at',
        refreshToken: 'rt',
        expiresIn: 900,
        user: {
          id: 'u1',
          email: 'a@b.co',
          firstName: null,
          lastName: null,
          roleId: 'r1',
          roleName: 'PARTNER',
          permissions: '["files:read","files:write"]',
          firmId: 'f1',
          tenantId: 't1',
        },
      } as never);

    const ok = await useAuthStore.getState().loginWithCode('a@b.co', '123456');
    expect(ok).toBe(true);
    expect(spy).toHaveBeenCalledWith({ email: 'a@b.co', code: '123456' });
    const s = useAuthStore.getState();
    expect(s.accessToken).toBe('at');
    expect(s.permissions).toEqual(['files:read', 'files:write']);
    spy.mockRestore();
  });

  it('loginWithCode records the error on failure', async () => {
    const spy = vi
      .spyOn(api.authApi, 'verifyCode')
      .mockRejectedValueOnce({ status: 400, message: 'Invalid or expired code' });

    const ok = await useAuthStore.getState().loginWithCode('a@b.co', '000000');
    expect(ok).toBe(false);
    expect(useAuthStore.getState().error?.message).toBe('Invalid or expired code');
    spy.mockRestore();
  });
});
