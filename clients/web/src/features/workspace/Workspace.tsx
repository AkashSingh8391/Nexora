import WorkspaceSearch from './WorkspaceSearch';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Link, Navigate, Outlet, useLocation, useNavigate } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Art, Brand } from '../onboarding/Onboarding';
import { useAuthStore } from '../auth/store';
import { authApi } from '../auth/api';
import { teamApi } from '../../lib/api/team';
import { authClient } from '../../lib/api/authClient';
import { grantApi } from '../../lib/api/grants';
import { deviceApi } from '../../lib/api/devices';
import { apiErrorDetail, apiStatusOf, apiRefOf } from '../../lib/api/error';
import { ErrorNotice, Modal } from '../../components/ui';
import SelectFilesModal from './SelectFilesModal';
import './firm-dashboard.css';

const demoFirm = 'Brightview & Co. Accountants';
const sampleClients = ['Rivermill Trading', 'Crestfield Ltd', 'Maple Retail LLP'];
const sampleDocs = [
  ['VAT return Q3.pdf', sampleClients[0], 'Microsoft 365', '18 Nov 2026'],
  ['Payroll summary.xlsx', sampleClients[1], 'Xero', '18 Nov 2026'],
  ['Year-end accounts.pdf', sampleClients[2], 'Upload', '17 Nov 2026'],
  ['Engagement letter.pdf', 'Brightview Ltd', 'Client Exchange', '17 Nov 2026'],
  ['October receipts.zip', sampleClients[1], 'Google Drive', '16 Nov 2026'],
];
const sampleMembers = [
  ['sarah', 'Sarah Mitchell', 'Firm Admin', 'All client files', 'Active', 'sarah.m@brightview.co.uk'],
  ['daniel', 'Daniel Hughes', 'Staff', 'Year-end accounts group', 'Active', 'daniel.h@brightview.co.uk'],
  ['amelia', 'Amelia Patel', 'Staff', 'Payroll group', 'Active', 'amelia.p@brightview.co.uk'],
  ['oliver', 'Oliver Bennett', 'Staff', 'No client access', 'Invited', 'oliver.b@brightview.co.uk'],
];
const paths: Record<string, string> = {
  dashboard: '/dashboard',
  drive: '/files',
  team: '/team',
  inbox: '/inbox',
  reporting: '/reporting',
  settings: '/settings',
  // Sprint 5: the firm's document sources (connectors + backfill + ZIP
  // import) — a live page on the connector-service facade.
  connections: '/connections',
  // Figma "Empty workspace states" pages: Clients + the media trio each
  // have their own live page now (FirmClients / FirmMedia), not the Drive.
  clients: '/clients',
  videos: '/videos',
  photos: '/photos',
  audio: '/audio',
  // Same layer: the four previously-inert rows now have empty-state pages
  // (FirmMisc) — Team Chat / Client Exchange / Shared Links / Recycle Bin.
  'team-chat': '/team-chat',
  'client-exchange': '/client-exchange',
  'shared-links': '/shared-links',
  'recycle-bin': '/recycle-bin',
  'account-security': '/account/security',
  // Sprint 3: the staff "Home" row opens the dedicated staff dashboard
  // (/staff), not the firm dashboard.
  'staff-home': '/staff',
  // Sprint 6 (F3): the staff document search + capture-log feed.
  'staff-search': '/staff/search',
  'staff-access': '/team/access',
  // Firm Admin → Staff Management: per-member Read/Write client-file
  // permissions (select client → file, independent toggles, save/revoke).
  'manage-access': '/team/manage-access',
  'invite-staff': '/team/invite',
};
function route(name: string, preview: boolean) {
  return preview ? '/designs/' + name : paths[name] || '/dashboard';
}
function initials(name: string) {
  return name
    .split(/\s+/)
    .slice(0, 2)
    .map((word) => word[0])
    .join('')
    .toUpperCase();
}
export function WorkspaceShell({
  preview = false,
  staff = false,
  children,
  screen = '',
}: {
  preview?: boolean;
  staff?: boolean;
  children?: ReactNode;
  screen?: string;
}) {
  const user = useAuthStore((s) => s.user);
  const can = useAuthStore((s) => s.hasPermission);
  const logout = useAuthStore((s) => s.logout);
  const location = useLocation();
  const navigate = useNavigate();
  // Top-right profile dropdown (name + role + Log out).
  const [profileOpen, setProfileOpen] = useState(false);
  const profileRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!profileOpen) return;
    const onDown = (e: MouseEvent) => {
      if (profileRef.current && !profileRef.current.contains(e.target as Node)) setProfileOpen(false);
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setProfileOpen(false);
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [profileOpen]);
  const isStaff = preview ? staff : !can('user:manage');
  const firm = useQuery({
    queryKey: ['firm', user?.tenantId, user?.firmId],
    enabled: !preview && !!user && can('firm:read'),
    queryFn: async () =>
      (
        await authClient.get<{ name: string; email?: string }>('/api/v1/firms/' + user!.firmId)
      ).data,
  });
  const firmName = preview ? demoFirm : firm.data?.name || 'Firm workspace';
  const name = preview
    ? isStaff
      ? 'Oliver Bennett'
      : 'Sarah Mitchell'
    : [user?.firstName, user?.lastName].filter(Boolean).join(' ') ||
      // Seeded accounts have no first/last name — the rail footer shows the
      // email's local part, not the full address.
      user?.email?.split('@')[0] || 'Account';
  // Figma "Workspace · Empty Dashboard" sidebar (237:3058): 14 rows in this
  // exact order, the media trio indented under Smart Drive, Mailbox after
  // Tasks. Every row has a live key now — chat / exchange / links / recycle
  // resolve to the "Empty workspace states" pages in FirmMisc.
  const nav: Array<[string | null, string, string, boolean?]> = isStaff
    ? [
        // Sprint 3 — the staff dashboard workflow (Dashboard → My Clients →
        // Client Files → Documents → upload/preview/download/manage). Every
        // row targets a live page already scoped to the caller's grants:
        // the dashboard is /staff, "My Clients" is the personal clients view
        // (STAFF opens on the "My clients" tab), "Client Files" +
        // "Document Management" both live in Smart Drive (/files) where the
        // backend shows only the files the caller is granted.
        ['staff-home', 'Dashboard', 'home.svg'],
        ['drive', 'My files', 'folder.svg'],
        ['reporting', 'My tasks', 'report.svg'],
        ['inbox', 'Mailbox', 'mail.svg'],
        ['team-chat', 'Team chat', 'chat.svg'],
        // Sprint 6 (F3): the staff document search + capture-log feed.
        ['staff-search', 'Search', 'search.svg'],
        ['account-security', 'Account security', 'account.svg'],
      ]
    : [
        ['dashboard', 'Dashboard', 'dashboard.svg'],
        ['team', 'Team & Work Groups', 'team.svg'],
        ['clients', 'Clients', 'building.svg'],
        ['drive', 'Smart Drive', 'folder.svg'],
        ['videos', 'Videos', 'video.svg', true],
        ['photos', 'Photos / Images', 'photo.svg', true],
        ['audio', 'Audio', 'audio.svg', true],
        ['reporting', 'Tasks', 'report.svg'],
        ['inbox', 'Mailbox', 'mail.svg'],
        ['team-chat', 'Team Chat', 'chat.svg'],
        ['client-exchange', 'Client Exchange', 'exchange.svg'],
        ['shared-links', 'Shared Links', 'link.svg'],
        ['recycle-bin', 'Recycle Bin', 'recycle.svg'],
        // Sprint 5: the firm's document sources (connect / backfill /
        // import) — the new live row; the Figma 14 above keep their order.
        ['connections', 'Connections', 'connections.svg'],
        ['settings', 'Settings', 'account.svg'],
      ];

  // Platform staff have no firm workspace (PRD privacy boundary) — a direct
  // URL to one (e.g. /dashboard after a refresh) lands them in the console.
  if (!preview && user?.roleName === 'SYSTEM_ADMIN') {
    return <Navigate to="/admin" replace />;
  }

  // Live-mode active highlight: only keys with their OWN route light up.
  const LIVE_ACTIVE = new Set([
    'dashboard',
    'drive',
    'clients',
    'videos',
    'photos',
    'audio',
    'team',
    'inbox',
    'reporting',
    'team-chat',
    'client-exchange',
    'shared-links',
    'recycle-bin',
    'connections',
    'settings',
    'account-security',
    'staff-home',
    'staff-search',
  ]);
  // Footer role label: FIRM_ADMIN → "Firm Admin" (the Figma layer shows the
  // human name under the avatar, not the raw SCREAMING_SNAKE code).
  const roleLabel = preview
    ? isStaff
      ? 'Staff'
      : 'Firm Admin'
    : user?.roleName
      ? user.roleName.split('_').map((w) => w[0] + w.slice(1).toLowerCase()).join(' ')
      : '';
  return (
    <div className="flow ws">
      <aside className="ws-sidebar">
        <Brand />
        <nav aria-label="Workspace">
          <small>{firmName}</small>
          {nav.map(([key, label, icon, indented]) => {
            const active = key
              ? preview
                ? screen === key ||
                  (key === 'team' && ['invite-staff', 'staff-access'].includes(screen)) ||
                  (key === 'staff-home' && screen === 'assigned-clients')
                : LIVE_ACTIVE.has(key) && (key === 'staff-home'
                    ? location.pathname.replace(/\/$/, '') === route(key, false)
                    : location.pathname.startsWith(route(key, false)))
              : false;
            const rowClass = ['ws-nav-item', indented ? 'indented' : '', active ? 'active' : '']
              .filter(Boolean)
              .join(' ');
            return key ? (
              <Link key={label} className={rowClass} to={route(key, preview)} title={label}>
                <Art name={icon} />
                <span>{label}</span>
              </Link>
            ) : (
              /* Inert rows (Team Chat / Client Exchange / Shared Links /
                 Recycle Bin): the Figma pages exist, the features don't yet —
                 they render exactly as designed, disabled. */
              <span key={label} className={rowClass + ' inert'} title={label} aria-disabled="true">
                <Art name={icon} />
                <span>{label}</span>
              </span>
            );
          })}
          {/* "More" dropdown — commented out: the Figma sidebar (237:3058)
              has no live-only entries, so the rail shows the 14 design rows
              only. Kept as a comment so it can be restored if needed.
          {!preview && (
            <details className="ws-more">
              <summary>More</summary>
              {[
                ['/files', 'Files', ''],
                ['/account/security', 'Account security', ''],
                ['/dashboard/activity', 'Account overview', ''],
                ['/audit', 'Audit', 'user:manage'],
                ['/design-system', 'Design system', 'files:write'],
              ]
                .filter(([, label, perm]) => (!perm || can(perm)) && !nav.some((n) => n[1] === label))
                .map(([url, label]) => (
                  <Link key={url} to={url}>
                    {label}
                  </Link>
                ))}
            </details>
          )} */}
        </nav>
        {/* Figma 237:3058 footer: 33px round #f0ebff avatar (initials
            #6339f4), name 13 w700 #211d36, role 11 w500 #625e74. */}
        <div className="ws-user">
          <span className="ws-avatar" aria-hidden="true">
            {initials(name)}
          </span>
          <div className="ws-user-text">
            <b>{name}</b>
            <p>{roleLabel}</p>
          </div>
        </div>
      </aside>
      <div className="ws-main">
        <header className="ws-bar">
          <div className="ws-bar-title">
            <b>{firmName}</b>
            {preview && <span className="pill green">Verified firm</span>}
            {!preview && user?.status && <span className="pill">{user.status}</span>}
          </div>
          <WorkspaceSearch key={JSON.stringify([location.key, user?.tenantId, user?.firmId, user?.id, preview])}
            initial={new URLSearchParams(location.search).get('q') ?? ''} preview={!!preview} />
          <div className="ws-bar-actions">
            {isStaff && (
              <Link to="/files" className="ws-bar-upload">Upload</Link>
            )}
            <button type="button" className="ws-bar-help" title="Help & Support">
              <Art name="help.svg" />
              <span>Help &amp; Support</span>
            </button>
            <button type="button" className="ws-bar-bell" title="Notifications" aria-label="Notifications">
              <Art name="bell.svg" />
            </button>
            <div className="ws-bar-sub">
              <b>Free trial</b>
              <span>7 days remaining</span>
            </div>
            {/* Account dropdown: the top-right profile avatar opens a menu
                with the signed-in name + role and the logout action — this
                replaced the old sidebar-footer "Sign out" link. */}
            <div className="ws-profile-menu" ref={profileRef}>
              <button
                type="button"
                className="ws-bar-profile"
                title="Account menu"
                aria-label="Account menu"
                aria-expanded={profileOpen}
                onClick={() => setProfileOpen((v) => !v)}
              >
                <Art name="user-header.svg" />
              </button>
              {profileOpen && (
                <div className="ws-profile-pop" role="menu">
                  <p className="ws-profile-name">{name}</p>
                  <p className="ws-profile-role">{roleLabel}</p>
                  {preview ? (
                    /* Design flow: the mock "signs out" back to the login screen. */
                    <Link role="menuitem" to="/designs/login" onClick={() => setProfileOpen(false)}>
                      Log out
                    </Link>
                  ) : (
                    <button
                      type="button"
                      role="menuitem"
                      onClick={() => {
                        setProfileOpen(false);
                        void logout().then(() => navigate('/login'));
                      }}
                    >
                      Log out
                    </button>
                  )}
                </div>
              )}
            </div>
          </div>
        </header>
        <main className="ws-content">
          {!preview && user?.status === 'PENDING' && (
            <p className="notice">Verify your email to activate your account.</p>
          )}
          {children || <Outlet />}
        </main>
      </div>
    </div>
  );
}
function Header({ title, hint, action }: { title: string; hint: string; action?: ReactNode }) {
  return (
    <header className="ws-heading">
      <div>
        <h1>{title}</h1>
        <p>{hint}</p>
      </div>
      {action}
    </header>
  );
}
function Panel({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section className="ws-panel">
      <h2>{title}</h2>
      {children}
    </section>
  );
}
function Table({ head, rows }: { head: string[]; rows: ReactNode[][] }) {
  return (
    <div className="table-wrap">
      <table>
        <thead>
          <tr>
            {head.map((x) => (
              <th key={x}>{x}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((row, i) => (
            <tr key={i}>
              {row.map((cell, j) => (
                <td key={j}>{cell}</td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
      {!rows.length && <p className="table-empty">No matching records.</p>}
    </div>
  );
}
function FileName({ name }: { name: string }) {
  return (
    <span className="with-icon">
      <Art name="document.svg" />
      {name}
    </span>
  );
}
interface ClientFile {
  id: string;
  clientId: string;
  name: string;
  matterRef: string;
  createdAt: string;
}
export function Documents({
  preview = false,
  dashboard = false,
}: {
  preview?: boolean;
  dashboard?: boolean;
}) {
  const user = useAuthStore((s) => s.user);
  const can = useAuthStore((s) => s.hasPermission);
  const [search, setSearch] = useState('');
  const [folder, setFolder] = useState('');
  const [source, setSource] = useState('');
  const [uploads, setUploads] = useState<string[][]>([]);
  const [uploadOpen, setUploadOpen] = useState(false);
  const files = useQuery({
    queryKey: ['client-files', user?.tenantId, user?.firmId, user?.id],
    enabled: !preview && can('user:manage'),
    queryFn: async () =>
      (
        await authClient.get<ClientFile[]>('/api/v1/client-files')
      ).data,
  });
  const rows = preview
    ? [...uploads, ...sampleDocs]
    : (files.data || []).map((f) => [
        f.name,
        f.matterRef,
        'Client file',
        new Date(f.createdAt).toLocaleDateString('en-GB'),
      ]);
  const clients = preview ? sampleClients : [...new Set(rows.map((r) => r[1]))];
  const filtered = rows.filter(
    (r) =>
      (!folder || folder === r[1]) &&
      (!source || source === r[2]) &&
      r.join(' ').toLowerCase().includes(search.toLowerCase()),
  );
  if (!preview && !can('user:manage')) return <StaffHome />;
  const table = (
    <Panel title={dashboard ? 'Recent documents' : 'Documents'}>
      <Table
        head={
          dashboard
            ? ['Document', 'Client', 'Updated']
            : ['Document', 'Client', 'Source', 'Last updated']
        }
        rows={(dashboard ? rows.slice(0, 4) : filtered).map((r) => [
          <FileName name={r[0]} />,
          r[1],
          ...(dashboard ? [] : [r[2]]),
          r[3],
        ])}
      />
    </Panel>
  );
  return (
    <>
      <Header
        title={dashboard ? 'Dashboard' : 'Smart Drive'}
        hint={
          dashboard
            ? 'Your firm’s documents, recent work and items awaiting review.'
            : 'Browse and search the documents your firm gives you access to.'
        }
        action={
          !dashboard &&
          preview && (
            <button className="primary file-upload" onClick={() => setUploadOpen(true)}>
              <Art name="upload.svg" />
              Upload files
            </button>
          )
        }
      />
      {files.isError && !preview && (
        <ErrorNotice
          className="mb-4"
          title="Could not load client files"
          message={apiErrorDetail(files.error)}
          code={apiStatusOf(files.error)}
          correlationId={apiRefOf(files.error)}
          onRetry={() => void files.refetch()}
        />
      )}
      {files.isFetching && !preview && <p role="status">Loading client files…</p>}
      {dashboard ? (
        <>
          <div className="metrics">
            {['Documents', 'Client files', 'Awaiting review', 'Pending signatures'].map((label, i) => (
              <article key={label}>
                <Art name={['document.svg', 'metric-folder.svg', 'clock.svg', 'check.svg'][i]} />
                {label}
                <strong>
                  {
                    (preview
                      ? ['1,248', '150', '8', '12']
                      : ['—', files.isSuccess ? rows.length : '—', '—', '—'])[i]
                  }
                </strong>
                <small>
                  {
                    [
                      'Across your client files',
                      'In your firm’s workspace',
                      'Captured items to check',
                      'Requests awaiting a signer',
                    ][i]
                  }
                </small>
              </article>
            ))}
          </div>
          <div className="ws-columns">
            {table}
            <Panel title="Needs attention">
              {['Review queue', 'Signatures', 'Client requests'].map((title, i) => (
                <div key={title} className="info-line">
                  <b>{title}</b>
                  <p>
                    {preview
                      ? [
                          '8 documents need a filing decision.',
                          '12 requests are awaiting a signer.',
                          '5 checklist items are overdue.',
                        ][i]
                      : 'No activity available.'}
                  </p>
                </div>
              ))}
              {!preview && <Link to="/dashboard/activity">Account overview →</Link>}
            </Panel>
          </div>
        </>
      ) : (
        <>
          {/* Figma "Firm Workspace — Smart Drive" (52:155) search row:
              587px document search + "All sources" chip + Browse clients,
              same fd-sd-* tokens as the live Smart Drive page. */}
          <div className="fd-sd-search">
            <div className="fd-sd-search-input">
              <Art name="search.svg" className="fd-sd-search-icon" />
              <input
                type="search"
                aria-label="Search documents"
                placeholder="Search by document name, client or content"
                value={search}
                onChange={(e) => setSearch(e.target.value)}
              />
            </div>
            <select
              aria-label="Document source"
              value={source}
              onChange={(e) => setSource(e.target.value)}
            >
              <option value="">All sources</option>
              {[...new Set(rows.map((r) => r[2]))].map((s) => (
                <option key={s}>{s}</option>
              ))}
            </select>
            <Link to={route('clients', preview)} className="fd-sd-browse">
              Browse clients
            </Link>
          </div>
          <div className="folders" aria-label="Client folders">
            {clients.map((c) => (
              <button
                aria-pressed={folder === c}
                onClick={() => setFolder(folder === c ? '' : c)}
                key={c}
              >
                <Art name="folder.svg" />
                {c}
              </button>
            ))}
          </div>
          {table}
        </>
      )}

      <SelectFilesModal
        open={uploadOpen}
        onClose={() => setUploadOpen(false)}
        onFilesSelected={(files) => {
          setUploads((old) => [
            ...Array.from(files).map((f) => [
              f.name,
              'Uploads',
              'Upload',
              new Date().toLocaleDateString('en-GB'),
            ]),
            ...old,
          ]);
        }}
      />
    </>
  );
}

export function Team({ preview = false, invite = false }: { preview?: boolean; invite?: boolean }) {
  const user = useAuthStore((s) => s.user);
  const qc = useQueryClient();
  const navigate = useNavigate();
  const [search, setSearch] = useState('');
  const [email, setEmail] = useState('');
  const [firstName, setFirstName] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [added, setAdded] = useState<string[][]>([]);
  const key = ['workspace-members', user?.tenantId, user?.firmId, user?.id];
  const members = useQuery({ queryKey: key, queryFn: teamApi.members, enabled: !preview });
  const roles = useQuery({
    queryKey: ['workspace-roles', user?.firmId, user?.id],
    queryFn: teamApi.roles,
    enabled: !preview && invite,
  });
  const staffRole = roles.data?.find((r) => r.name === 'STAFF' && r.isSystem);
  const rows = preview
    ? [...sampleMembers, ...added]
    : (members.data || []).map((m) => [
        m.id,
        [m.firstName, m.lastName].filter(Boolean).join(' ') || m.email,
        m.roleName || 'Staff',
        '—',
        m.status,
        m.email,
      ]);
  const close = () => navigate(route('team', preview));
  async function send(e: React.FormEvent) {
    e.preventDefault();
    if (busy) return;
    setError('');
    setBusy(true);
    try {
      if (preview) {
        const name = firstName.trim() || email;
        setAdded((old) => [...old, [email, name, 'Staff', 'No client access', 'Invited', email]]);
      } else {
        if (roles.isError)
          throw new Error('Could not load the role catalog — check the connection and try again.');
        if (roles.isLoading)
          throw new Error('Please wait a moment while roles finish loading, then send the invitation.');
        if (!staffRole)
          throw new Error('Select a configured role in Manage roles to invite this member.');
        await teamApi.addMember({
          email,
          roleId: staffRole.id,
          firstName: firstName.trim() || undefined,
        });
        await qc.invalidateQueries({ queryKey: key });
        await qc.invalidateQueries({ queryKey: ['team-members'] });
      }
      setEmail('');
      setFirstName('');
      close();
    } catch (err) {
      // apiErrorDetail returns the server message (with the correlation ref
      // appended on 500s) for ApiError, and the thrown local message for the
      // validation throws above. Never shows a raw stack.
      setError(apiErrorDetail(err));
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <Header
        title="Team"
        hint="Manage staff invitations, roles and access to client files."
        action={
          <Link className="primary" to={route('invite-staff', preview)}>
            ＋ Invite staff
          </Link>
        }
      />
      <input
        className="search"
        type="search"
        placeholder="Search members by name or email"
        aria-label="Search members"
        value={search}
        onChange={(e) => setSearch(e.target.value)}
      />
      {members.isError && !preview && (
        <ErrorNotice
          className="mb-4"
          title="Could not load members"
          message={apiErrorDetail(members.error)}
          code={apiStatusOf(members.error)}
          correlationId={apiRefOf(members.error)}
          onRetry={() => void members.refetch()}
        />
      )}
      <Panel title="Firm members">
        <Table
          head={['Member', 'Role', 'Client access', 'Status', 'Manage Access']}
          rows={rows
            .filter((r) => (r[1] + r[5]).toLowerCase().includes(search.toLowerCase()))
            .map((r) => [
              <Link
                className="with-icon"
                to={route('staff-access', preview) + '?member=' + encodeURIComponent(r[0])}
              >
                <span className="monogram">{initials(r[1])}</span>
                {r[1]}
              </Link>,
              r[2],
              r[3],
              <span className={'pill ' + (r[4].toLowerCase() === 'active' ? 'green' : '')}>{r[4]}</span>,
              <Link to={route('manage-access', preview) + '?member=' + encodeURIComponent(r[0])}>
                Manage Access
              </Link>,
            ])}
        />
      </Panel>
      <div className="notice">
        <b>Client-file access</b>
        <p>
          New staff start with no client files. Grant access through a Work Group or directly to a client
          file.
        </p>
      </div>
      {!preview && <Link to="/team/roles">Manage roles and members →</Link>}
      <Modal open={invite} onClose={close} size="sm" title="Invite a staff member">
        <form onSubmit={send} className="invite-form">
          <Art name="invite-email.svg" />
          <p>Send an invitation to join {preview ? demoFirm : 'your firm'}.</p>
          <div className="invite-fields">
            <label>
              Work email
              <input
                type="email"
                required
                placeholder="name@yourfirm.co.uk"
                value={email}
                onChange={(e) => setEmail(e.target.value)}
              />
            </label>
            <label>
              First name
              <input
                type="text"
                autoComplete="given-name"
                placeholder="Member name"
                value={firstName}
                onChange={(e) => setFirstName(e.target.value)}
              />
            </label>
          </div>
          <p>
            Role <span className="pill">{staffRole?.name || 'Staff'}</span>
            {roles.isLoading && <span style={{ color: '#64748b' }}> loading…</span>}
            {roles.isError && (
              <span
                style={{
                  color: '#dc2626',
                }}
              >
                {' '}
                {apiErrorDetail(roles.error)}
                <button
                  type="button"
                  style={{
                    background: 'none',
                    border: 'none',
                    color: 'inherit',
                    textDecoration: 'underline',
                    cursor: 'pointer',
                    padding: 0,
                    font: 'inherit',
                    marginLeft: '0.4em',
                  }}
                  onClick={() => void roles.refetch()}
                >
                  retry
                </button>
              </span>
            )}
          </p>
          <div className="notice">
            <b>Client-file access</b>
            <p>
              New staff start with no client files. Grant access through a Work Group or directly to a
              client file.
            </p>
          </div>
          {error && <p role="alert">{error}</p>}
          <footer>
            <button type="button" onClick={close}>
              Cancel
            </button>
            <button disabled={!email || busy} className="primary">
              Send invitation
            </button>
          </footer>
        </form>
      </Modal>
    </>
  );
}
export function StaffAccess({ preview = false }: { preview?: boolean }) {
  const user = useAuthStore((s) => s.user);
  const qc = useQueryClient();
  const navigate = useNavigate();
  const id = new URLSearchParams(useLocation().search).get('member') || 'daniel';
  const members = useQuery({
    queryKey: ['workspace-members', user?.tenantId, user?.firmId, user?.id],
    queryFn: teamApi.members,
    enabled: !preview,
  });
  const member = members.data?.find((m) => m.id === id);
  /** Live mode: grants only make sense once the member row actually exists. */
  const targetId = !preview && member ? member.id : undefined;
  const directGrants = useQuery({
    queryKey: ['grants-direct', targetId],
    queryFn: () => grantApi.listForUser(targetId!),
    enabled: !!targetId,
  });
  const groupGrants = useQuery({
    queryKey: ['grants-effective', targetId],
    queryFn: () => grantApi.effective(targetId!),
    enabled: !!targetId,
  });
  const clientFiles = useQuery({
    queryKey: ['client-files', user?.tenantId, user?.firmId, user?.id],
    queryFn: async () =>
      (
        await authClient.get<ClientFile[]>('/api/v1/client-files')
      ).data,
    enabled: !preview,
  });
  const name = preview
    ? sampleMembers.find((r) => r[0] === id)?.[1] || 'Daniel Hughes'
    : [member?.firstName, member?.lastName].filter(Boolean).join(' ') || member?.email || 'Staff member';
  const [grants, setGrants] = useState<string[]>(preview ? [sampleClients[0]] : []);
  const [client, setClient] = useState('');
  /** Permission level of the new grant: 'read' (view/download/search) or
   *  'write' (read plus upload/update/rename/move). */
  const [permission, setPermission] = useState<'read' | 'write'>('read');
  const [grantBusy, setGrantBusy] = useState(false);
  const [grantError, setGrantError] = useState('');
  const [grantMsg, setGrantMsg] = useState('');
  const invalidateGrants = () => {
    qc.invalidateQueries({ queryKey: ['grants-direct', targetId] });
    qc.invalidateQueries({ queryKey: ['grants-effective', targetId] });
  };
  /** Resolve a grant's clientFileId to a readable file name. */
  const fileName = (fileId: string | undefined | null): string =>
    clientFiles.data?.find((f) => f.id === fileId)?.name || (fileId ? 'File ' + fileId.slice(0, 8) : 'Unknown file');
  return (
    <>
      <Link to={route('team', preview)}>← Team</Link>
      <Header
        title="Manage staff access"
        hint={'Review permissions and manage direct client-file grants for ' + name + '.'}
      />
      {!preview && !member && !members.isLoading ? (
        /* No valid ?member= id (direct URL / unknown id): pick who to manage. */
        <div className="flow-row">
          <label>
            Member
            <select
              value=""
              onChange={(e) =>
                e.target.value &&
                navigate(route('staff-access', preview) + '?member=' + e.target.value)
              }
            >
              <option value="" disabled>
                Select a member to manage…
              </option>
              {members.data?.map((m) => (
                <option key={m.id} value={m.id}>
                  {[m.firstName, m.lastName].filter(Boolean).join(' ') || m.email}
                  {m.roleName ? ' (' + m.roleName + ')' : ''}
                </option>
              ))}
            </select>
          </label>
          {members.data?.length === 0 && (
            <p>
              No members in this firm yet.{' '}
              <Link to={route('team', preview)}>Invite someone →</Link>
            </p>
          )}
        </div>
      ) : (
        <div className="flow-row">
          <span className="monogram">{initials(name)}</span>
          <div>
            <b>{name}</b>
            <p>{member?.roleName || 'Staff'}</p>
          </div>
        </div>
      )}
      <div className="ws-columns">
        <Panel title="Client-file access">
          {preview ? (
            <>
              <div className="info-line">
                <b>Rivermill Trading</b>
                <p>Work Group · Year-end accounts · Working papers folder only</p>
              </div>
              {grants.map((g) => (
                <div className="flow-row" key={g}>
                  <div>
                    <b>{g}</b>
                    <p>Direct grant · Entire client file</p>
                  </div>
                  <button onClick={() => setGrants((old) => old.filter((x) => x !== g))}>
                    Remove grant
                  </button>
                </div>
              ))}
              <p className="notice">
                Removing a direct grant preserves access through the Year-end accounts group.
              </p>
            </>
          ) : !targetId ? (
            <p>
              {members.isLoading
                ? 'Loading members…'
                : 'Pick a member from the Team page (this id has no member in this firm).'}
            </p>
          ) : (
            <div>
              {groupGrants.data?.filter((g) => g.type === 'work_group').map((g) => (
                <div className="info-line" key={'wg-' + g.clientFileId + g.source}>
                  <b>{fileName(g.clientFileId)}</b>
                  <p>{g.source} · {g.permission} only</p>
                </div>
              ))}
              {directGrants.data?.length ? (
                directGrants.data.map((g) => (
                  <div className="flow-row" key={g.id}>
                    <div>
                      <b>{fileName(g.clientFileId)}</b>
                      <p>Direct grant · entire client file · {g.permission}</p>
                    </div>
                    <button
                      onClick={async () => {
                        setGrantBusy(true);
                        setGrantError('');
                        try {
                          await grantApi.revoke(g.id);
                          invalidateGrants();
                          setGrantMsg('Grant removed. ' + fileName(g.clientFileId));
                        } catch (e) {
                          setGrantError(apiErrorDetail(e));
                        } finally {
                          setGrantBusy(false);
                        }
                      }}
                      disabled={grantBusy}
                    >
                      Remove grant
                    </button>
                  </div>
                ))
              ) : (
                <p>No direct grants yet.</p>
              )}
              <p className="notice">
                Removing a direct grant preserves access through any work group the member still
                belongs to.
              </p>
            </div>
          )}
        </Panel>
        <Panel title="Grant direct access">
          <p>Give {name} access to another client file.</p>
          {preview ? (
            <label>
              Client file
              <select value={client} onChange={(e) => setClient(e.target.value)}>
                <option value="">Select a client file</option>
                {sampleClients
                  .filter((c) => !grants.includes(c))
                  .map((c) => (
                    <option key={c}>{c}</option>
                  ))}
              </select>
            </label>
          ) : (
            <label>
              Client file
              <select
                disabled={!targetId || clientFiles.isLoading}
                value={client}
                onChange={(e) => setClient(e.target.value)}
              >
                <option value="">
                  {clientFiles.isLoading
                    ? 'Loading client files…'
                    : clientFiles.data?.length
                      ? 'Select a client file'
                      : 'No client files in this firm yet'}
                </option>
                {clientFiles.data?.filter((f) => !directGrants.data?.some((g) => g.clientFileId === f.id)).map(
                  (f) => (
                    <option key={f.id} value={f.id}>
                      {f.name}
                    </option>
                  ),
                )}
              </select>
            </label>
          )}
          <label>
            Permission
            <select
              value={permission}
              onChange={(e) => setPermission(e.target.value as 'read' | 'write')}
              disabled={!preview && (!targetId || clientFiles.isLoading)}
            >
              <option value="read">Read — view, download and search</option>
              <option value="write">Write — read plus upload, update, rename and move</option>
            </select>
          </label>
          <p>
            A direct grant covers the entire client file.
            {permission === 'write'
              ? ' Write access lets this member also upload and edit documents in it.'
              : ''}
          </p>
          {grantMsg && <p className="notice">{grantMsg}</p>}
          {grantError && <p role="alert">{grantError}</p>}
          <button
            className="primary"
            disabled={
              preview ? !client : !targetId || !client || grantBusy || clientFiles.isLoading
            }
            onClick={async () => {
              if (preview) {
                setGrants((old) => [...old, client]);
                setClient('');
                return;
              }
              const fileId = client;
              setGrantBusy(true);
              setGrantError('');
              setGrantMsg('');
              try {
                await grantApi.grant({
                  userId: targetId!,
                  clientFileId: fileId,
                  permission,
                });
                invalidateGrants();
                setClient('');
                setPermission('read');
                setGrantMsg(
                  'Granted ' + permission + ' access to ' + fileName(fileId) + '.',
                );
              } catch (e) {
                setGrantError(apiErrorDetail(e));
              } finally {
                setGrantBusy(false);
              }
            }}
          >
            {grantBusy ? 'Granting…' : 'Grant access'}
          </button>
        </Panel>
      </div>
    </>
  );
}
export function StaffHome({
  preview = false,
  assigned = false,
}: {
  preview?: boolean;
  assigned?: boolean;
}) {
  const user = useAuthStore((s) => s.user);
  const name = preview ? 'Oliver' : user?.firstName || user?.email || '';
  return (
    <>
      <Header
        title={(assigned ? 'Welcome back, ' : 'Welcome, ') + name}
        hint={
          assigned
            ? 'Your client files, recent documents and assigned work.'
            : 'Your client files and assigned work.'
        }
      />
      {assigned ? (
        <div className="ws-columns">
          <div>
            <Panel title="My clients">
              <div className="info-line">
                <b>Rivermill Trading</b>
                <p>Year-end accounts Work Group</p>
                <p>Working papers · Folder-level access</p>
              </div>
            </Panel>
            <Panel title="Recent documents">
              <Table
                head={['Rivermill Trading / Working papers', 'Type', 'Updated']}
                rows={[
                  'Bank reconciliation.xlsx',
                  'Year-end working paper.docx',
                  'Trial balance.pdf',
                ].map((n, i) => [
                  <FileName name={n} />,
                  ['Spreadsheet', 'Document', 'PDF'][i],
                  18 - i + ' Nov',
                ])}
              />
            </Panel>
          </div>
          <Panel title="My assigned work">
            {['Review bank reconciliation', 'Prepare year-end working paper'].map((t, i) => (
              <div className="info-line" key={t}>
                <span className="pill">{i ? 'In progress' : 'To do'}</span>
                <h3>{t}</h3>
                <p>Rivermill Trading · Working papers</p>
                <b>Due {i ? 23 : 20} November</b>
              </div>
            ))}
          </Panel>
        </div>
      ) : (
        <>
          <section className="ws-panel empty">
            <Art name="empty-folder.svg" />
            <h2>{preview ? 'No client files assigned yet' : 'Your assigned client files'}</h2>
            <p>
              {preview
                ? 'Client files will appear here when your Firm Admin gives you access.'
                : 'Contact your Firm Admin to check your client-file assignments.'}
            </p>
          </section>
          <div className="flow-row">
            <span className="monogram">{preview ? 'SM' : 'FA'}</span>
            <div>
              <b>Need a client file for your work?</b>
              <p>Your Firm Admin can add you to a Work Group or grant access to a client file.</p>
            </div>
            {preview && (
              <a className="primary" href="mailto:sarah.m@brightview.co.uk">
                Email Sarah Mitchell
              </a>
            )}
          </div>
        </>
      )}
    </>
  );
}
export function Denied({ preview = false }: { preview?: boolean }) {
  return (
    <>
      <Header
        title="Access denied"
        hint={
          preview
            ? 'You’re signed in to ' + demoFirm + '.'
            : 'Your account has limited access to this workspace.'
        }
      />
      <section className="ws-panel denied">
        <Art name="lock.svg" />
        <h2>You don’t have access to this item</h2>
        <p>Your account doesn’t have permission to open this link.</p>
        <p>If you need it for your work, ask your Firm Admin to review your access.</p>
        <Link className="primary" to={route('staff-home', preview)}>
          Back to Home
        </Link>
        {preview && <a href="mailto:sarah.m@brightview.co.uk">Email Firm Admin</a>}
      </section>
    </>
  );
}
/** Auto-lock choices (minutes); 0 = off. The backend clamps to [0, 480]. */
const AUTO_LOCK_OPTIONS = [0, 5, 15, 30, 60, 120, 240, 480];
function autoLockLabel(mins: number): string {
  if (mins === 0) return 'Off';
  if (mins < 60) return mins + ' minutes';
  if (mins < 1440) {
    const h = Math.floor(mins / 60);
    const m = mins % 60;
    return m ? `${h} h ${m} min` : `${h} hours`;
  }
  return Math.round(mins / 60) + ' hours';
}

export function Security({ preview = false }: { preview?: boolean }) {
  const user = useAuthStore((s) => s.user);
  const qc = useQueryClient();
  const logout = useAuthStore((s) => s.logout);
  const [other, setOther] = useState(true);

  /** Live devices + auto-lock come from identity-service /api/v1/devices. */
  const devices = useQuery({
    queryKey: ['devices', user?.id],
    queryFn: deviceApi.list,
    enabled: !preview && !!user,
  });
  const autoLock = useQuery({
    queryKey: ['auto-lock', user?.id],
    queryFn: deviceApi.getAutoLock,
    enabled: !preview && !!user,
  });
  const [lockBusy, setLockBusy] = useState(false);
  const [lockError, setLockError] = useState('');
  const [mfaBusy, setMfaBusy] = useState(false);

  const invalidateDevices = () => qc.invalidateQueries({ queryKey: ['devices', user?.id] });

  /** Toggle MFA on the current account (POST /auth/mfa/enable|disable). The
   *  user payload in the auth store carries the live flag after we refresh. */
  async function toggleMfa(enable: boolean) {
    setMfaBusy(true);
    setLockError('');
    try {
      if (enable) await authApi.enableMfa();
      else await authApi.disableMfa();
      // Refresh the persisted session so user.mfaEnabled re-reads.
      const { refreshToken } = useAuthStore.getState();
      if (refreshToken) await useAuthStore.getState().refresh(refreshToken);
    } catch (e) {
      setLockError(apiErrorDetail(e));
    } finally {
      setMfaBusy(false);
    }
  }

  async function endSession(deviceId: string, label: string) {
    try {
      await deviceApi.revoke(deviceId);
      invalidateDevices();
    } catch (e) {
      // apiErrorDetail surfaces the server message + correlation ref (500s).
      setLockError(apiErrorDetail(e));
      // keep the row: a failed revoke must not hide the device
      void label;
    }
  }

  async function saveAutoLock(minutes: number) {
    setLockBusy(true);
    setLockError('');
    try {
      const res = await deviceApi.setAutoLock(minutes);
      qc.invalidateQueries({ queryKey: ['auto-lock', user?.id] });
      setLockError('');
      void res; // value re-reads via the invalidated query
    } catch (e) {
      setLockError(apiErrorDetail(e));
    } finally {
      setLockBusy(false);
    }
  }

  const deviceIcon = (t: string) =>
    t === 'phone' ? <Art name="phone-device.svg" /> : <Art name="computer.svg" />;

  const fmtLastUsed = (iso: string) => {
    try {
      const d = new Date(iso);
      return 'Last active ' + d.toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
    } catch {
      return 'Last active ' + iso;
    }
  };

  return (
    <>
      <Header
        title="Account security"
        hint="Manage sign-in protection and active sessions for your account."
      />
      <Panel title="Sign-in protection">
        <div className="flow-row">
          <b>Account email</b>
          <span>{preview ? 'oliver.b@brightview.co.uk' : user?.email}</span>
        </div>
        <div className="flow-row">
          <b>{preview ? 'Two-factor authentication' : 'Sign-in method'}</b>
          <div>
            {preview ? 'Authenticator app' : 'Email verification code'}
            <p>A code is required when you sign in.</p>
          </div>
          {preview ? (
            <span className="pill green">Enabled</span>
          ) : (
            (() => {
              const enabled = Boolean(user?.mfaEnabled);
              return (
                <>
                  <button
                    onClick={() => void (enabled ? toggleMfa(false) : toggleMfa(true))}
                    disabled={mfaBusy}
                  >
                    {mfaBusy ? 'Updating…' : enabled ? 'Disable MFA' : 'Enable MFA'}
                  </button>
                  <span className={'pill' + (enabled ? ' green' : '')}>{enabled ? 'Enabled' : 'Off'}</span>
                </>
              );
            })()
          )}
        </div>
      </Panel>
      <Panel title="Active sessions">
        <p>Review devices signed in to your account.</p>
        <div className="flow-row">
          <Art name="computer.svg" />
          <div>
            <b>{preview ? 'Chrome on Windows' : 'Current browser'}</b>
            <p>Active now</p>
          </div>
          {preview ? (
            <span className="pill">This device</span>
          ) : (
            <button onClick={() => void logout()}>Sign out</button>
          )}
        </div>
        {preview && other && (
          <div className="flow-row">
            <Art name="phone-device.svg" />
            <div>
              <b>Safari on iPhone</b>
              <p>Last active today at 09:14 GMT</p>
            </div>
            <button onClick={() => setOther(false)}>End session</button>
          </div>
        )}
        {!preview && (
          <div>
            {devices.isError ? (
              <ErrorNotice
                title="Could not load devices"
                message={apiErrorDetail(devices.error)}
                code={apiStatusOf(devices.error)}
                correlationId={apiRefOf(devices.error)}
                onRetry={() => devices.refetch()}
              />
            ) : devices.isLoading ? (
              <p>Loading devices…</p>
            ) : devices.data?.length ? (
              devices.data.map((d) => (
                <div className="flow-row" key={d.id}>
                  {deviceIcon(d.deviceType)}
                  <div>
                    <b>{d.deviceName}</b>
                    <p>{fmtLastUsed(d.lastUsedAt)}</p>
                  </div>
                  <button onClick={() => void endSession(d.id, d.deviceName)}>
                    End session
                  </button>
                </div>
              ))
            ) : (
              <p>No other enrolled devices. Devices are recorded when you complete the MFA setup flow.</p>
            )}
          </div>
        )}
      </Panel>
      {!preview && (
        <Panel title="Auto-lock">
          <p>
            Automatically lock the workspace after inactivity. Set the timer for this account;
            the backend keeps it between 0 (off) and 8 hours.
          </p>
          <label>
            Lock after
            <select
              value={autoLock.data?.autoLockMinutes ?? 0}
              disabled={lockBusy || autoLock.isLoading}
              onChange={(e) => void saveAutoLock(Number(e.target.value))}
            >
              {AUTO_LOCK_OPTIONS.map((m) => (
                <option key={m} value={m}>
                  {autoLockLabel(m)}
                </option>
              ))}
            </select>
          </label>
          {autoLock.isLoading && <p>Loading your timer…</p>}
          {lockBusy && <p>Saving…</p>}
          {lockError && (
            <p role="alert">
              {lockError} <button onClick={() => setLockError('')}>Dismiss</button>
            </p>
          )}
        </Panel>
      )}
    </>
  );
}
export function Invitation({ preview = false }: { preview?: boolean }) {
  return (
    <main className="flow invitation">
      <section>
        <aside>
          <Brand />
          <Art name="invitation.svg" />
          <h2>{preview ? 'Brightview & Co.' : 'Haawks Decloud'}</h2>
          <p>Firm workspace</p>
        </aside>
        <article>
          <small>Team invitation</small>
          <h1>Join your firm</h1>
          <p>
            {preview
              ? 'Sarah Mitchell invited you to join ' + demoFirm + ' on Haawks Decloud.'
              : 'Sign in with the email address your Firm Admin invited.'}
          </p>
          <div className="notice">
            <p>Invited email</p>
            <b>{preview ? 'oliver.b@brightview.co.uk' : 'Use the email address on your invitation'}</b>
            <hr />
            <p>Workspace role Staff</p>
          </div>
          <h3>Your access</h3>
          <p>Your Firm Admin grants access to client files directly or through a Work Group.</p>
          <Link className="primary" to={preview ? '/designs/login' : '/login'}>
            Accept invitation and sign in →
          </Link>
          <small>Sign in using the email address on this invitation.</small>
        </article>
      </section>
    </main>
  );
}
