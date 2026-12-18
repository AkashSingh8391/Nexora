import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import { cleanup, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import ManageStaffAccess from './ManageStaffAccess';

const teamApi = vi.hoisted(() => ({ members: vi.fn() }));
const grantApi = vi.hoisted(() => ({
  listForUser: vi.fn(),
  effective: vi.fn(),
  setPermission: vi.fn(),
}));
const clientsList = vi.hoisted(() => vi.fn());
const authClient = vi.hoisted(() => ({ get: vi.fn() }));

vi.mock('../../lib/api/team', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/team')>();
  return { ...actual, teamApi };
});
vi.mock('../../lib/api/grants', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/grants')>();
  return { ...actual, grantApi };
});
vi.mock('../../lib/api/clients', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/clients')>();
  return { ...actual, clientsList };
});
vi.mock('../../lib/api/authClient', () => ({ authClient }));
vi.mock('../auth/store', () => ({
  useAuthStore: (selector: (s: { user?: { tenantId?: string; firmId?: string; id?: string } }) => unknown) =>
    selector({ user: { tenantId: 't1', firmId: 'f1', id: 'u1' } }),
}));

function renderAccess(memberParam?: string) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter(
    [{ path: '/team/manage-access', element: <ManageStaffAccess /> }],
    { initialEntries: [`/team/manage-access${memberParam ? `?member=${memberParam}` : ''}`] },
  );
  return render(
    <QueryClientProvider client={queryClient}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  );
}

const DANNY = {
  id: 'u-danny',
  email: 'danny@firm.co.uk',
  firstName: 'Danny',
  lastName: null,
  status: 'ACTIVE',
  roleId: 'r-1',
  roleName: 'Staff',
  lastLoginAt: null,
  hasPassword: true,
};

describe('ManageStaffAccess (Firm Admin → staff Read/Write client-file grants)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    teamApi.members.mockResolvedValue([DANNY]);
    grantApi.listForUser.mockResolvedValue([]);
    grantApi.effective.mockResolvedValue([]);
    grantApi.setPermission.mockResolvedValue({ userId: DANNY.id, clientFileId: 'cf-1', permission: 'write' });
    // Firm catalog: two clients, each with a dedicated file + one secondary.
    (clientsList as ReturnType<typeof vi.fn>).mockResolvedValue({
      clients: [
        { id: 'c-1', name: 'Rivermill Trading', clientType: 'LIMITED_COMPANY' },
        { id: 'c-2', name: 'Crestfield Ltd', clientType: 'SOLE_TRADER' },
      ],
      pagination: {} as never,
    });
    authClient.get.mockResolvedValue({
      data: [
        { id: 'cf-1', clientId: 'c-1', name: 'Rivermill Trading' },
        { id: 'cf-2', clientId: 'c-1', name: 'Working papers' },
        { id: 'cf-3', clientId: 'c-2', name: 'Crestfield Ltd' },
      ],
    });
  });

  afterEach(cleanup);

  it('shows a member picker when no ?member= id is given', async () => {
    renderAccess();
    expect(await screen.findByText('Select a staff member…')).toBeInTheDocument();
    expect(grantApi.listForUser).not.toHaveBeenCalled();
  });

  it('narrows files to the selected client and labels current grant levels', async () => {
    grantApi.listForUser.mockResolvedValue([
      {
        id: 'g-1',
        userId: DANNY.id,
        clientFileId: 'cf-2',
        permission: 'read',
        grantedAt: '2026-01-01T00:00:00Z',
        expiresAt: null,
      },
    ]);
    const user = userEvent.setup();
    renderAccess(DANNY.id);

    // Step 1: wait until the client catalog finished loading (the placeholder
    // "Loading clients…" is replaced by "Select a client"), then pick.
    await screen.findByText('Select a client');
    const selects = screen.getAllByRole('combobox');
    const clientSelect = selects[0];
    const fileSelect = selects[1];
    await user.selectOptions(clientSelect, 'c-2');
    expect(within(fileSelect).getAllByRole('option').map((o) => o.textContent)).toContain(
      'Crestfield Ltd',
    );
    expect(within(fileSelect).getAllByRole('option').some((o) => o.textContent?.includes('Rivermill'))).toBe(
      false,
    );

    // Back to client 1, where the existing read grant shows its level.
    await user.selectOptions(clientSelect, 'c-1');
    expect(within(fileSelect).getAllByRole('option').map((o) => o.textContent)).toEqual(
      expect.arrayContaining(['Rivermill Trading', 'Working papers · currently Read']),
    );
  });

  it('Write on ⇒ saves an effective "write" grant; Read off ⇒ revokes', async () => {
    const user = userEvent.setup();
    renderAccess(DANNY.id);

    const selectFile = async (fileId: string, clientOption: string) => {
      const selects = screen.getAllByRole('combobox');
      await user.selectOptions(selects[0], clientOption);
      await user.selectOptions(selects[1], fileId);
    };

    await screen.findByText('Select a client'); // catalog loaded
    // 1) Grant WRITE: select the file, tick Write, then Save.
    await selectFile('cf-3', 'c-2');
    const writeBox = screen.getByRole('checkbox', { name: /Write access/i }) as HTMLInputElement;
    await user.click(writeBox);
    const save = screen.getByRole('button', { name: /Save permissions/i });
    expect(save).toBeEnabled();
    await user.click(save);
    await waitFor(() =>
      expect(grantApi.setPermission).toHaveBeenLastCalledWith(DANNY.id, 'cf-3', 'write'),
    );

    // 2) Revoke: a fresh "none" file — uncheck Read (Write already off) revokes live.
    grantApi.listForUser.mockResolvedValue([
      {
        id: 'g-2',
        userId: DANNY.id,
        clientFileId: 'cf-1',
        permission: 'read',
        grantedAt: '2026-01-01T00:00:00Z',
        expiresAt: null,
      },
    ]);
    await selectFile('cf-1', 'c-1');
    const revoke = screen.getByRole('button', { name: /Revoke access/i });
    await user.click(revoke);
    await waitFor(() =>
      expect(grantApi.setPermission).toHaveBeenLastCalledWith(DANNY.id, 'cf-1', 'none'),
    );
  });

  it('a write grant pins the Read box (read is included in write)', async () => {
    grantApi.listForUser.mockResolvedValue([
      {
        id: 'g-3',
        userId: DANNY.id,
        clientFileId: 'cf-2',
        permission: 'write',
        grantedAt: '2026-01-01T00:00:00Z',
        expiresAt: null,
      },
    ]);
    const user = userEvent.setup();
    renderAccess(DANNY.id);

    await screen.findByText('Select a client'); // catalog loaded
    const selects = screen.getAllByRole('combobox');
    await user.selectOptions(selects[0], 'c-1');
    await user.selectOptions(selects[1], 'cf-2');

    const readBox = screen.getByRole('checkbox', { name: /Read access/i }) as HTMLInputElement;
    const writeBox = screen.getByRole('checkbox', { name: /Write access/i }) as HTMLInputElement;
    expect(readBox.checked).toBe(true);
    expect(writeBox.checked).toBe(true);
    // Pinned: the Read box cannot be unchecked while Write is on.
    expect(readBox.disabled).toBe(true);
  });
});
