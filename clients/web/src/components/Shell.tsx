import { NavLink, Outlet } from 'react-router-dom';
import { useAuthStore } from '../features/auth/store';
import { Alert, Banner, Badge, roleTone } from './ui';

interface NavItem {
  to: string;
  label: string;
  /** Permission string that gates this item; when set, the item is hidden unless the user holds it (or '*'). */
  requires?: string;
}

interface NavGroup {
  title?: string;
  /** Group header only renders when at least one item passes its gate. */
  items: NavItem[];
}

/**
 * Role-based navigation: each item carries its own permission gate, and the
 * group header only appears when the role can see ≥1 item in it.
 *  - client / READ_ONLY  → WORKSPACE only (Dashboard, Files)
 *  - PARTNER/ACCOUNTANT  → WORKSPACE (files writers see Design System)
 *  - ADMIN (user:manage) → everything, incl. Team, Audit, Settings groups
 */
const NAV_GROUPS: NavGroup[] = [
  {
    items: [
      { to: '/dashboard', label: 'Dashboard' },
      { to: '/files', label: 'Files' },
    ],
  },
  {
    title: 'Administration',
    items: [
      { to: '/team', label: 'Team', requires: 'user:manage' },
      { to: '/audit', label: 'Audit', requires: 'user:manage' },
      { to: '/settings', label: 'Settings', requires: 'firm:write' },
    ],
  },
  {
    title: 'Resources',
    items: [{ to: '/design-system', label: 'Design System', requires: 'files:write' }],
  },
];

function statusTone(status?: string): 'success' | 'warning' | 'danger' | 'default' {
  if (status === 'ACTIVE') return 'success';
  if (status === 'PENDING') return 'warning';
  if (status === 'SUSPENDED') return 'danger';
  return 'default';
}

export default function Shell() {
  const user = useAuthStore((s) => s.user);
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const logout = useAuthStore((s) => s.logout);
  const status = useAuthStore((s) => s.status);

  const visibleGroups = NAV_GROUPS.map((g) => ({
    ...g,
    items: g.items.filter((item) => (item.requires ? hasPermission(item.requires) : true)),
  })).filter((g) => g.items.length > 0);

  const name = user
    ? [user.firstName, user.lastName].filter(Boolean).join(' ') || user.email
    : null;

  return (
    <div className="flex min-h-screen">
      <aside className="flex w-60 flex-col border-r border-slate-200 bg-white">
        <div className="border-b border-slate-200 px-4 py-4">
          <div className="text-base font-semibold text-brand-900">Haawks Decloud</div>
          <div className="mt-1 text-xs text-slate-500">Smart Drive</div>
        </div>

        <nav className="flex-1 px-2 py-3">
          {visibleGroups.map((group, gi) => (
            <div key={group.title ?? `g${gi}`} className={gi > 0 ? 'mt-3' : ''}>
              {group.title ? (
                <p className="px-3 pb-1 pt-1 text-[11px] font-semibold uppercase tracking-wider text-slate-400">
                  {group.title}
                </p>
              ) : null}
              {group.items.map((item) => (
                <NavLink
                  key={item.to}
                  to={item.to}
                  className={({ isActive }) =>
                    `flex items-center rounded-md px-3 py-2 text-sm ${
                      isActive
                        ? 'bg-brand-50 font-medium text-brand-900'
                        : 'text-slate-600 hover:bg-slate-100'
                    }`
                  }
                >
                  {item.label}
                </NavLink>
              ))}
            </div>
          ))}
          {visibleGroups.length === 0 ? (
            <p className="px-3 py-2 text-xs text-slate-400">No access</p>
          ) : null}
        </nav>

        <div className="border-t border-slate-200 px-4 py-3 text-xs text-slate-500">
          <div className="flex items-center justify-between gap-2">
            <span className="truncate font-medium text-slate-700">{name ?? 'Unknown'}</span>
            {user ? <Badge tone={roleTone(user.roleName)}>{user.roleName}</Badge> : null}
          </div>
          {user?.status ? (
            <div className="mt-2 flex items-center gap-1.5">
              <Badge tone={statusTone(user.status)}>{user.status}</Badge>
              <span className="text-[11px] text-slate-400">
                {user.status === 'PENDING' ? 'verify email to activate' : user.status === 'SUSPENDED' ? 'contact your firm admin' : 'account active'}
              </span>
            </div>
          ) : null}
          <button
            type="button"
            onClick={() => void logout()}
            className="mt-2 w-full rounded-md px-2 py-1 text-left text-xs text-slate-500 hover:bg-slate-100"
          >
            Sign out
          </button>
        </div>
      </aside>

      <main className="flex-1 overflow-x-auto">
        <div className="mx-auto max-w-4xl px-6 py-6">
          {user?.status === 'PENDING' ? (
            <div className="mb-4">
              <Banner
                tone="warning"
                title="Verify your email to activate your account"
                dismissible
              >
                Your account is created but not yet active. Confirm the link in your inbox —
                access stays limited until then.
              </Banner>
            </div>
          ) : null}
          {user?.status === 'SUSPENDED' ? (
            <div className="mb-4">
              <Banner tone="danger" title="This account is suspended">
                Contact your firm admin to be reactivated.
              </Banner>
            </div>
          ) : null}
          {status === 'loading' ? <Alert tone="info">Refreshing session…</Alert> : <Outlet />}
        </div>
      </main>
    </div>
  );
}
