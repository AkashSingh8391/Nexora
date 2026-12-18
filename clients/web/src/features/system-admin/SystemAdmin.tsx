import { createContext, useContext, useEffect, useRef, useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { useAuthStore } from '../auth/store';
import type { PlatformData, PlatformFirm } from './platform';
import './SystemAdmin.css';

/**
 * "Haawks System Admin" design — Figma section 257:711.
 * Platform-ops console: overview, verification queue, firm directory,
 * firm metadata, firm applications, registration review, governance,
 * platform settings. Sample data mirrors the Figma frames; every action
 * navigates between these previews.
 */
export type SaPage =
  | 'overview'
  | 'queue'
  | 'northgate'
  | 'regreview'
  | 'fenwick'
  | 'directory'
  | 'metadata'
  | 'governance'
  | 'platform';

export const SA_PAGES: Record<string, SaPage> = {
  'sa-overview': 'overview',
  'sa-queue': 'queue',
  'sa-northgate': 'northgate',
  'sa-registration-review': 'regreview',
  'sa-fenwick': 'fenwick',
  'sa-firm-directory': 'directory',
  'sa-firm-metadata': 'metadata',
  'sa-governance': 'governance',
  'sa-platform-settings': 'platform',
};

const SLUG: Record<SaPage, string> = Object.fromEntries(
  Object.entries(SA_PAGES).map(([slug, page]) => [page, slug]),
) as Record<SaPage, string>;

/** Where internal links resolve: `/designs` for the DesignFlows previews,
 *  `/admin` inside the live console. */
export const AdminRouteBase = createContext('/designs');

const to = (base: string, page: SaPage, suffix = '') =>
  suffix ? `${base}/${SLUG[page]}${suffix}` : `${base}/${SLUG[page]}`;

type NavKey = 'overview' | 'queue' | 'directory' | 'governance' | 'platform';
const NAV: Array<{ key: NavKey; label: string; page: SaPage }> = [
  { key: 'overview', label: 'Overview', page: 'overview' },
  { key: 'queue', label: 'Verification queue', page: 'queue' },
  { key: 'directory', label: 'Firm directory', page: 'directory' },
  { key: 'governance', label: 'Governance', page: 'governance' },
  { key: 'platform', label: 'Platform settings', page: 'platform' },
];
/* Figma: application pages keep "Verification queue" active; firm metadata
   is reached from the firm directory, so it keeps "Firm directory" active. */
const ACTIVE: Record<SaPage, NavKey> = {
  overview: 'overview',
  queue: 'queue',
  northgate: 'queue',
  regreview: 'queue',
  fenwick: 'queue',
  directory: 'directory',
  metadata: 'directory',
  governance: 'governance',
  platform: 'platform',
};

/** First letter of the first two words — the monogram shown in the
 *  sidebar footer (e.g. "Sarah Mitchell" → "SM", "systemadmin" → "S"). */
const initials = (name: string) =>
  name
    .split(/\s+/)
    .slice(0, 2)
    .map((w) => w[0])
    .join('')
    .toUpperCase();

/* ── Buttons (Figma: #f2f1f6, r8, h38, 14px w700 #423d51) ───────────── */
function Btn({
  label,
  page,
  size = 'row',
  suffix = '',
}: {
  label: string;
  page: SaPage;
  size?: 'row' | 'card' | 'wide';
  /** Query-string tail for the target, e.g. `?firm=<id>`. */
  suffix?: string;
}) {
  const base = useContext(AdminRouteBase);
  return (
    <Link className={`sa-btn sa-btn-${size}`} to={to(base, page, suffix)}>
      {label}
    </Link>
  );
}

/* ── Blocks ─────────────────────────────────────────────────────────── */
function Head({
  title,
  sub,
  right,
  sm = false,
}: {
  title: string;
  sub: string;
  right?: React.ReactNode;
  sm?: boolean;
}) {
  return (
    <div className={`sa-head${sm ? ' sm' : ''}`}>
      <div>
        <h1>{title}</h1>
        <p>{sub}</p>
      </div>
      {right}
    </div>
  );
}

function Stat({ label, value }: { label: string; value: string }) {
  return (
    <div className="sa-stat">
      <span>{label}</span>
      <strong>{value}</strong>
    </div>
  );
}

function Row({
  name,
  meta,
  action,
  page,
  suffix = '',
  extra,
}: {
  name: string;
  meta: string;
  action: string;
  page: SaPage;
  suffix?: string;
  /** Additional control next to the link (live console: the "Approve" button). */
  extra?: React.ReactNode;
}) {
  return (
    <div className="sa-row">
      <div className="sa-row-text">
        <strong>{name}</strong>
        <span>{meta}</span>
      </div>
      <div className={`sa-actions${extra ? ' sa-actions-multi' : ''}`}>
        <Btn label={action} page={page} suffix={suffix} />
        {extra}
      </div>
    </div>
  );
}

function Card({
  title,
  body,
  action,
  page,
  suffix = '',
}: {
  title: string;
  body: string;
  action?: string;
  page?: SaPage;
  suffix?: string;
}) {
  return (
    <div className="sa-detail">
      <div className="sa-detail-text">
        <h3>{title}</h3>
        <p>{body}</p>
      </div>
      {action && page ? <Btn label={action} page={page} size="card" suffix={suffix} /> : null}
    </div>
  );
}

/** Empty-state block for a live console page with nothing to show yet. */
function Empty({ title, body }: { title: string; body: string }) {
  return (
    <div className="sa-empty">
      <h3>{title}</h3>
      <p>{body}</p>
    </div>
  );
}

const fmtDate = (iso: string | null | undefined) =>
  iso ? new Date(iso).toLocaleDateString('en-GB', { day: 'numeric', month: 'short', year: 'numeric' }) : '—';

const fmtDateTime = (iso: string | null | undefined) =>
  iso
    ? new Date(iso).toLocaleString('en-GB', {
        day: 'numeric',
        month: 'short',
        year: 'numeric',
        hour: '2-digit',
        minute: '2-digit',
      })
    : '—';

/** Round user avatar, top-right of the console top bar. Clicking opens a
 *  small menu: the role and a Logout (back to the login page). */
function UserMenu() {
  const navigate = useNavigate();
  const user = useAuthStore((s) => s.user);
  const logout = useAuthStore((s) => s.logout);
  const [open, setOpen] = useState(false);
  const ref = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!open) return;
    const onDown = (e: MouseEvent) => {
      if (ref.current && !ref.current.contains(e.target as Node)) setOpen(false);
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false);
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [open]);

  const name =
    user?.firstName || user?.lastName
      ? [user?.firstName, user?.lastName].filter(Boolean).join(' ')
      : user?.email?.split('@')[0] || 'System Admin';
  const role = (code?: string) =>
    code
      ? code
          .split('_')
          .map((w) => w[0] + w.slice(1).toLowerCase())
          .join(' ')
      : 'System Admin';

  const signOut = () => {
    void logout();
    navigate('/login');
  };

  return (
    <div className="sa-usermenu" ref={ref}>
      <button
        type="button"
        className="sa-usermenu-btn"
        aria-label="Account menu"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
      >
        <span className="sa-usermenu-avatar" aria-hidden="true">
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none">
            <circle cx="12" cy="8" r="3.4" stroke="#423d51" strokeWidth="1.8" />
            <path d="M5.5 19.5c1.3-3 3.6-4.5 6.5-4.5s5.2 1.5 6.5 4.5" stroke="#423d51" strokeWidth="1.8" strokeLinecap="round" />
          </svg>
        </span>
      </button>
      {open ? (
        <div className="sa-usermenu-pop" role="menu">
          <p className="sa-usermenu-name">{name}</p>
          <p className="sa-usermenu-role">{role(user?.roleName)}</p>
          <button type="button" role="menuitem" onClick={signOut}>
            Log out
          </button>
        </div>
      ) : null}
    </div>
  );
}

/* ── Pages ──────────────────────────────────────────────────────────── */
/**
 * `data` (the live /admin payload) is undefined for the /designs previews,
 * which keep the Figma sample copy. With data, every page renders the real
 * cross-tenant metadata from the platform API (metadata only — no firm
 * file/email/chat content, per the PRD privacy boundary).
 */
type PageData = {
  data: PlatformData | null;
  /** `?firm=<id>` selection on the detail pages. */
  firmId: string | null;
  /** Live console: send an "Approve" for a firm from the queue. */
  onApprove?: (firmId: string) => void;
  /** The firm whose approve request is in flight (button shows "Approving…"). */
  approvingFirm?: string | null;
  /** The last completed approval, for the confirmation note on the queue. */
  approved?: { firmId: string; count: number } | null;
};

function findFirm(data: PlatformData | null, firmId: string | null): PlatformFirm | undefined {
  if (!data?.firms || !firmId) return undefined;
  return data.firms.find((f) => f.firm_id === firmId);
}

function Overview({ data, firmId: _firmId }: PageData) {
  const ov = data?.overview;
  if (!ov) {
    return (
      <>
        <Head title="Operations dashboard" sub="Review firm applications and monitor governance across the platform." />
        <div className="sa-stats">
          <Stat label="Applications to review" value="2" />
          <Stat label="Verified sample firm" value="1" />
          <Stat label="Active legal hold" value="1" />
        </div>
        <Row name="Northgate Accountants" meta="Registration received · Awaiting review" action="Open" page="northgate" />
        <Row name="Brightview & Co." meta="Verified firm · Active trial" action="Open" page="metadata" />
        <Row name="Retention oversight" meta="1 firm-level hold in this sample" action="Open" page="governance" />
      </>
    );
  }
  return (
    <>
      <Head title="Operations dashboard" sub="Review firm applications and monitor governance across the platform." />
      <div className="sa-stats">
        <Stat label="Firms on platform" value={String(ov.firms)} />
        <Stat label="Pending verification" value={String(ov.pending)} />
        <Stat label="Active holds" value={String(ov.activeHolds)} />
      </div>
      {ov.latestAudit ? (
        <Row
          name="Latest governance event"
          meta={`${ov.latestAudit.action} · ${ov.latestAudit.firm} · ${fmtDateTime(ov.latestAudit.occurredAt)}`}
          action="Open"
          page="governance"
        />
      ) : null}
      <Row
        name="Verification queue"
        meta={`${ov.pending} firm${ov.pending === 1 ? '' : 's'} awaiting verification`}
        action="Open"
        page="queue"
      />
      <Row
        name="Firm directory"
        meta={`${ov.firms} firm${ov.firms === 1 ? '' : 's'} · ${ov.members} member${ov.members === 1 ? '' : 's'} across tenants`}
        action="Open"
        page="directory"
      />
    </>
  );
}

function Queue({ data, firmId: _firmId, onApprove, approvingFirm, approved }: PageData) {
  if (!data) {
    return (
      <>
        <Head title="Verification queue" sub="Review registration metadata for applicant firms." />
        <Row name="Northgate Accountants" meta="Application NGT-104 · Registration received" action="Open application" page="northgate" />
        <Row name="Fenwick Advisory" meta="Application FNW-108 · Under review" action="Open application" page="fenwick" />
      </>
    );
  }
  const queue = data.queue ?? [];
  return (
    <>
      <Head title="Verification queue" sub="Review registration metadata for applicant firms." />
      {approved ? (
        <p className="sa-note">
          {approved.count === 1 ? 'Firm verified. Refresh Connections to see the updated access.' : 'No change. Check the current firm status.'}
        </p>
      ) : null}
      {queue.length === 0 ? (
        <Empty
          title="No pending verifications"
          body="No firms are awaiting approval. New registrations will appear here."
        />
      ) : (
        queue.map((m) => {
          const busy = approvingFirm === m.firm_id;
          return (
            <Row
              key={m.firm_id}
              name={m.firm_name}
              meta={`${m.firm_email || 'No contact email'} · Registered ${fmtDate(m.firm_created_at)} · Pending verification`}
              action="View firm"
              page="metadata"
              suffix={'?firm=' + m.firm_id}
              extra={
                onApprove ? (
                  <button
                    type="button"
                    className="sa-btn sa-btn-approve"
                    disabled={busy}
                    onClick={() => onApprove(m.firm_id)}
                  >
                    {busy ? 'Approving…' : 'Approve'}
                  </button>
                ) : null
              }
            />
          );
        })
      )}
    </>
  );
}

/** Live detail page shared by the northgate / fenwick / registration-review
 *  routes: one firm's application, driven by `?firm=` when present. */
function Application({ kind, data, firmId }: PageData & { kind: 'northgate' | 'fenwick' | 'regreview' }) {
  if (!data) {
    if (kind === 'northgate')
      return (
        <>
          <Head
            sm
            title="Northgate application"
            sub="Application NGT-104  /  Professional verification"
            right={<Btn label="←  Return to queue" page="queue" size="wide" />}
          />
          <Card title="Firm registration" body="Northgate Accountants · Submitted · Awaiting review" />
          <Card
            title="Verification checklist"
            body="Confirm the registration identifier and supervisory-body record before recording a decision."
            action="Review checklist"
            page="regreview"
          />
        </>
      );
    if (kind === 'fenwick')
      return (
        <>
          <Head
            sm
            title="Fenwick application"
            sub="Application FNW-108  /  Professional verification"
            right={<Btn label="←  Return to queue" page="queue" size="wide" />}
          />
          <Card title="Firm registration" body="Fenwick Advisory · Under review" />
          <Card
            title="Review status"
            body="Professional registration check in progress."
            action="Return to queue"
            page="queue"
          />
        </>
      );
    return (
      <>
        <Head
          sm
          title="Registration review"
          sub="Verification checklist  /  Northgate Accountants"
          right={<Btn label="←  Return to queue" page="queue" size="wide" />}
        />
        <Card title="Registration identifier" body="Awaiting manual registry confirmation" />
        <Card title="Professional supervision" body="Awaiting confirmation of supervisory body" />
        <Card
          title="Application status"
          body="Pending until the checks are complete."
          action="Return to queue"
          page="queue"
        />
      </>
    );
  }
  const firm = findFirm(data, firmId);
  if (!firm) {
    return (
      <>
        <Head
          sm
          title="Application review"
          sub="Verification checklist"
          right={<Btn label="←  Return to queue" page="queue" size="wide" />}
        />
        <Empty
          title="No firm selected"
          body="Pick an applicant from the verification queue to review its registration."
        />
      </>
    );
  }
  return (
    <>
      <Head
        sm
        title={firm.firm_name + ' · application'}
        sub={`Application  /  ${firm.firm_name}`}
        right={<Btn label="←  Return to queue" page="queue" size="wide" />}
      />
      <Card
        title="Firm registration"
        body={`${firm.firm_name} · ${firm.subscription_status ?? 'No subscription'} · ${firm.member_count} member${firm.member_count === 1 ? '' : 's'}`}
      />
      <Card
        title="Verification checklist"
        body="Manual registry confirmation and supervisory-body checks are recorded by the platform admin service (PRD §19.3) — not yet wired in this environment. Review the firm's metadata instead."
        action="View firm"
        page="metadata"
        suffix={'?firm=' + firm.firm_id}
      />
      <Card
        title="Application status"
        body={
          firm.pending_count > 0
            ? `${firm.pending_count} member verification${firm.pending_count === 1 ? '' : 's'} pending.`
            : 'All members verified.'
        }
        action="Return to queue"
        page="queue"
      />
    </>
  );
}

function Directory({ data, firmId: _firmId }: PageData) {
  if (!data) {
    return (
      <>
        <Head title="Firm directory" sub="Firm status and usage metadata across the platform." />
        <Row name="Brightview & Co." meta="Verified · Active trial · 4 members" action="View firm" page="metadata" />
        <Row name="Northgate Accountants" meta="Verification pending · 1 member" action="View application" page="northgate" />
      </>
    );
  }
  const firms = data.firms ?? [];
  return (
    <>
      <Head title="Firm directory" sub="Firm status and usage metadata across the platform." />
      {firms.length === 0 ? (
        <Empty title="No firms yet" body="Firms will appear here as tenants register on the platform." />
      ) : (
        firms.map((f) => (
          <Row
            key={f.firm_id}
            name={f.firm_name}
            meta={`Verification ${f.verification_status} · ${f.subscription_status ?? 'No subscription'}${f.plan_tier ? ' · ' + f.plan_tier : ''} · ${f.member_count} member${f.member_count === 1 ? '' : 's'}${f.pending_count ? ` · ${f.pending_count} pending` : ''}`}
            action="View firm"
            page="metadata"
            suffix={'?firm=' + f.firm_id}
          />
        ))
      )}
    </>
  );
}

function Metadata({ data, firmId }: PageData) {
  if (!data) {
    return (
      <>
        <Head
          sm
          title="Firm metadata"
          sub="Firm directory  /  Brightview & Co."
          right={<Btn label="←  Return to queue" page="queue" size="wide" />}
        />
        <Card title="Account status" body="Verified · Active trial" />
        <Card title="Workspace usage" body="4 members · Operational metadata only" />
        <Card title="Governance" body="Review the firm-level hold register." action="Open register" page="governance" />
      </>
    );
  }
  const firm = findFirm(data, firmId);
  if (!firm) {
    return (
      <>
        <Head
          sm
          title="Firm metadata"
          sub="Firm directory"
          right={<Btn label="←  Return to directory" page="directory" size="wide" />}
        />
        <Empty title="No firm selected" body="Open a firm from the directory to see its metadata." />
      </>
    );
  }
  const location = [
    [firm.city, firm.postcode].filter(Boolean).join(' '),
    firm.country,
  ]
    .filter(Boolean)
    .join(', ');
  return (
    <>
      <Head
        sm
        title="Firm metadata"
        sub={`Firm directory  /  ${firm.firm_name}`}
        right={<Btn label="←  Return to directory" page="directory" size="wide" />}
      />
      <Card
        title="Account status"
        body={`${firm.subscription_status ?? 'No subscription'}${firm.cancel_at_period_end ? ' · Cancel at period end' : ''}${firm.current_period_end ? ` · Period ends ${fmtDate(firm.current_period_end)}` : ''}`}
      />
      <Card
        title="Workspace usage"
        body={`${firm.member_count} member${firm.member_count === 1 ? '' : 's'} · ${firm.pending_count} pending verification · Operational metadata only`}
      />
      <Card
        title="Registration details"
        body={
          [
            firm.company_number ? `Company no. ${firm.company_number}` : null,
            location || null,
            firm.firm_email,
            `Registered ${fmtDate(firm.firm_created_at)}`,
          ]
            .filter(Boolean)
            .join(' · ') || 'No registration details recorded.'
        }
      />
      <Card
        title="Governance"
        body="Review the firm-level hold register and audit history."
        action="Open register"
        page="governance"
      />
    </>
  );
}

function Governance({ data, firmId: _firmId }: PageData) {
  if (!data) {
    return (
      <>
        <Head title="Governance" sub="Track holds and governance events." />
        <Row name="Hold register" meta="1 active hold · Firm-level scope" action="Open" page="metadata" />
        <Row name="Governance history" meta="Latest event · Professional verification submitted" action="Open" page="northgate" />
      </>
    );
  }
  const holds = data.overview?.activeHolds ?? 0;
  const audit = data.audit ?? [];
  return (
    <>
      <Head title="Governance" sub="Track holds and governance events." />
      <Row
        name="Hold register"
        meta={`${holds} active hold${holds === 1 ? '' : 's'} · Firm-level scope`}
        action="Open"
        page="directory"
      />
      {audit.length === 0 ? (
        <Empty title="No governance events yet" body="Cross-tenant audit events will appear here as they are sealed." />
      ) : (
        audit.slice(0, 8).map((a) => (
          <Row
            key={a.id}
            name={a.action}
            meta={`${a.resource_type}${a.firm_name ? ' · ' + a.firm_name : ''}${
              a.tenant_name && a.tenant_name !== a.firm_name ? ' · ' + a.tenant_name : ''
            } · ${fmtDateTime(a.occurred_at)}`}
            action="Details"
            page="metadata"
            suffix={a.firm_id ? '?firm=' + a.firm_id : ''}
          />
        ))
      )}
    </>
  );
}

function Platform({ data, firmId: _firmId }: PageData) {
  if (!data) {
    return (
      <>
        <Head title="Platform settings" sub="Review platform-wide configuration." />
        <Row name="Trial configuration" meta="Free trial · Duration configured by platform operations" action="Open" page="overview" />
        <Row name="Feature availability" meta="Core storage and Client Exchange enabled in this preview" action="Open" page="overview" />
      </>
    );
  }
  const firms = data.firms ?? [];
  const tiers = Array.from(new Set(firms.map((f) => f.plan_tier).filter((t): t is string => Boolean(t))));
  const withSub = firms.filter((f) => f.subscription_status).length;
  const noSub = firms.length - withSub;
  return (
    <>
      <Head title="Platform settings" sub="Review platform-wide configuration." />
      <Row
        name="Subscription configuration"
        meta={
          firms.length === 0
            ? 'No firms on the platform yet'
            : `${withSub} firm${withSub === 1 ? '' : 's'} with subscription${withSub === 1 ? '' : 's'} · ${noSub} without${tiers.length ? ' · tiers: ' + tiers.join(', ') : ''}`
        }
        action="Open"
        page="directory"
      />
      <Row
        name="Feature availability"
        meta="Feature flags are managed by the platform admin service (PRD §19.3, Sprint 10) — no flags configured in this environment."
        action="Open"
        page="overview"
      />
    </>
  );
}

/* ── Shell (Figma 253:1285: 222px white sidebar, teal brand, 198x40
     nav items, active #e5f0ef r8; 72px white top bar with breadcrumb) ── */
export default function SystemAdmin({
  page,
  routeBase = '/designs',
  meta,
  data,
  firmId = null,
  onApprove,
  approvingFirm,
  approved,
}: {
  page: SaPage;
  /** `/admin` in the live console; `/designs` for DesignFlows previews. */
  routeBase?: string;
  /** Sidebar footer identity; the Figma frames show "Operations team". */
  meta?: { name: string; role: string };
  /** Real cross-tenant data for the live console; undefined = preview copy. */
  data?: PlatformData | null;
  /** `?firm=` selection for the application / metadata detail pages. */
  firmId?: string | null;
  /** Queue "Approve" handler (live console only; previews render the button
   *  with no-op state so the design still reads correctly). */
  onApprove?: (firmId: string) => void;
  approvingFirm?: string | null;
  approved?: { firmId: string; count: number } | null;
}) {
  const active = ACTIVE[page];
  const pd: PageData = {
    data: data ?? null,
    firmId: firmId ?? null,
    onApprove,
    approvingFirm,
    approved,
  };
  return (
    <AdminRouteBase.Provider value={routeBase}>
      <div className="sa-app">
        <aside className="sa-side">
          <div className="sa-logo" role="img" aria-label="Haawks Decloud" />
          <h2 className="sa-brand">Haawks operations</h2>
          <nav className="sa-nav" aria-label="Platform operations">
            {NAV.map((item) => (
              <Link key={item.key} to={to(routeBase, item.page)} className={active === item.key ? 'on' : ''}>
                {item.label}
              </Link>
            ))}
          </nav>
          <div className="sa-user">
            <span className="sa-avatar" aria-hidden="true">
              {initials(meta?.name ?? 'Operations team')}
            </span>
            <div>
              <strong>{meta?.name ?? 'Operations team'}</strong>
              <span>{meta?.role ?? 'System Admin'}</span>
            </div>
          </div>
        </aside>
        <div className="sa-main">
          <header className="sa-top">
            <strong>Haawks Decloud  /  Platform operations</strong>
            <UserMenu />
          </header>
          <div className="sa-content">
            {page === 'overview' && <Overview {...pd} />}
            {page === 'queue' && <Queue {...pd} />}
            {(page === 'northgate' || page === 'regreview' || page === 'fenwick') && (
              <Application kind={page} {...pd} />
            )}
            {page === 'directory' && <Directory {...pd} />}
            {page === 'metadata' && <Metadata {...pd} />}
            {page === 'governance' && <Governance {...pd} />}
            {page === 'platform' && <Platform {...pd} />}
          </div>
        </div>
      </div>
    </AdminRouteBase.Provider>
  );
}
