import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router-dom';
import { useAuthStore } from '../auth/store';
import { teamApi } from '@/lib/api/team';
import { auditApi } from '@/lib/api/audit';
import { filesApi } from '@/lib/api/files';
import { Alert, Badge, Button, Card, roleTone, SectionTitle, Spinner } from '@/components/ui';

function fmtBytes(b: number): string {
  if (b < 1024) return `${b} B`;
  if (b < 1024 * 1024) return `${(b / 1024).toFixed(1)} KB`;
  if (b < 1024 * 1024 * 1024) return `${(b / 1024 / 1024).toFixed(1)} MB`;
  return `${(b / 1024 / 1024 / 1024).toFixed(2)} GB`;
}

/** Parse the raw permissions JSON string from the token into an array. */
function parsePerms(raw?: string): string[] {
  try {
    const p = JSON.parse(raw ?? '[]');
    return Array.isArray(p) ? p : [];
  } catch {
    return [];
  }
}

/**
 * Role-adaptive home. Same component, different surface per role:
 *  - ADMIN / firm-admin (user:manage): team summary, audit chain status, settings
 *  - PARTNER / ACCOUNTANT (work roles): files scope, activity they can see
 *  - CLIENT / READ_ONLY: read-only scope card
 * All data is real (team + audit APIs via Bearer token); nothing is mocked.
 */
export default function DashboardPage() {
  const user = useAuthStore((s) => s.user);
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const qc = useQueryClient();

  const isAdmin = hasPermission('user:manage');
  const perms = parsePerms(user?.permissions);
  const isAllAccess = perms.includes('*');
  const pending = user?.status === 'PENDING';
  const canWriteFiles = hasPermission('files:write');
  const isClient = user?.roleName === 'CLIENT';

  const { data: members, isLoading: membersLoading } = useQuery({
    queryKey: ['team-members'],
    queryFn: teamApi.members,
    enabled: isAdmin,
  });
  const { data: roles } = useQuery({
    queryKey: ['team-roles'],
    queryFn: teamApi.roles,
    enabled: isAdmin,
  });
  const chain = useQuery({
    queryKey: ['audit-chain'],
    queryFn: auditApi.verify,
    enabled: isAdmin,
    staleTime: 60_000,
  });
  const reverify = useMutation({
    mutationFn: auditApi.verify,
    onSuccess: (r) => {
      qc.setQueryData(['audit-chain'], r);
    },
  });

  // Drive v2 (V28): firm-wide storage panel (§5) — used bytes against the
  // firm quota. 0 quota = unlimited. Gated on firm:read; a 403 (no access)
  // simply hides the numbers, not an error.
  const canReadFirm = hasPermission('firm:read');
  const storage = useQuery({
    queryKey: ['firm-storage'],
    queryFn: filesApi.firmStorageUsage,
    enabled: canReadFirm,
    retry: false,
    staleTime: 5 * 60_000,
  });
  const usage = storage.data;
  const quotaPct =
    usage && usage.quotaBytes > 0 ? Math.min(100, Math.round((usage.usedBytes / usage.quotaBytes) * 100)) : null;

  const pendingMembers = members?.filter((m) => m.status === 'PENDING').length ?? 0;
  const activeMembers = members?.filter((m) => m.status === 'ACTIVE').length ?? 0;

  return (
    <div>
      <SectionTitle
        hint={
          user?.roleName
            ? `${user.firstName ? user.firstName + ' ' : ''}${user.email} — ${user.roleName.toLowerCase()}`
            : undefined
        }
      >
        Dashboard
      </SectionTitle>

      {/* Account state */}
      {pending ? (
        <div className="mt-4">
          <Alert tone="warning">
            <p className="font-medium">Account pending verification</p>
            <p className="mt-1 text-sm">Confirm the link in your email to move from PENDING to ACTIVE.</p>
          </Alert>
        </div>
      ) : null}

      <div className="mt-4 grid gap-4 md:grid-cols-2">
        {/* ── Your access (every role) ─────────────────────────────── */}
        <Card heading="Your access">
          <div className="flex items-center gap-2">
            <Badge tone={roleTone(user?.roleName)}>{user?.roleName ?? 'UNKNOWN'}</Badge>
            {isAllAccess ? <Badge tone="info">full access (*)</Badge> : null}
            <Badge tone={user?.status === 'ACTIVE' ? 'success' : user?.status === 'SUSPENDED' ? 'danger' : 'warning'}>
              {user?.status ?? 'UNKNOWN'}
            </Badge>
          </div>
          <div className="mt-3">
            <p className="text-xs font-medium uppercase tracking-wide text-slate-400">Permissions</p>
            <div className="mt-2 flex flex-wrap gap-1.5">
              {(isAllAccess ? ['* (all)'] : perms.length ? perms : ['(none granted)']).map((p) => (
                <code key={p} className="rounded bg-surface-subtle px-1.5 py-0.5 font-mono text-[11px] text-slate-500">
                  {p}
                </code>
              ))}
            </div>
          </div>
        </Card>

        {/* ── Files scope (every role; read-only roles flagged) ───── */}
        <Card heading="Files">
          <p className="text-sm text-slate-500">
            {hasPermission('files:write') ? (
              <>You can upload and manage client files.</>
            ) : (
              <>
                <strong className="text-ink">Read-only</strong> — you can view files and documents, not modify them.
              </>
            )}
          </p>
          <p className="mt-2 text-xs text-slate-400">Client file contents ship with Smart Drive (Sprint 3).</p>
          <div className="mt-3">
            <Link to="/files"><Button variant="secondary" size="sm">Open Files</Button></Link>
          </div>
        </Card>

        {/* ── Drive v2 (V28): firm storage panel (§5) ──────────────── */}
        {canReadFirm ? (
          <Card heading="Storage" hint="firm-wide documents vs. quota">
            {storage.isLoading ? (
              <div className="flex justify-center py-4"><Spinner label="Loading storage…" /></div>
            ) : usage ? (
              <div className="space-y-2">
                <div className="grid grid-cols-3 gap-2 text-center">
                  <div className="rounded-md bg-surface-subtle px-2 py-2">
                    <p className="text-lg font-semibold text-ink">{fmtBytes(usage.usedBytes)}</p>
                    <p className="text-[11px] text-slate-400">used</p>
                  </div>
                  <div className="rounded-md bg-surface-subtle px-2 py-2">
                    <p className="text-lg font-semibold text-ink">{usage.documentCount}</p>
                    <p className="text-[11px] text-slate-400">documents</p>
                  </div>
                  <div className="rounded-md bg-surface-subtle px-2 py-2">
                    <p className="text-lg font-semibold text-ink">
                      {usage.quotaBytes > 0 ? fmtBytes(usage.quotaBytes) : '∞'}
                    </p>
                    <p className="text-[11px] text-slate-400">quota</p>
                  </div>
                </div>
                {quotaPct != null ? (
                  <div>
                    <div className="h-2 overflow-hidden rounded-full bg-surface-subtle">
                      <div
                        className={`h-full rounded-full ${quotaPct >= 90 ? 'bg-red-500' : quotaPct >= 75 ? 'bg-amber-500' : 'bg-indigo-500'}`}
                        style={{ width: `${quotaPct}%` }}
                      />
                    </div>
                    <p className="mt-1 text-xs text-slate-400">{quotaPct}% of firm storage quota</p>
                  </div>
                ) : (
                  <p className="text-xs text-slate-400">No storage quota set — usage is unlimited.</p>
                )}
              </div>
            ) : (
              <p className="text-sm text-slate-400">No storage data available.</p>
            )}
          </Card>
        ) : null}

        {/* ── Work roles (PARTNER / ACCOUNTANT): scope of work ───── */}
        {!isAdmin && !isClient ? (
          <Card heading="Your scope" hint="what your role covers">
            <div className="space-y-2">
              {[
                { label: 'Client files', on: canWriteFiles, off: 'view-only for you' },
                { label: 'Client matters', on: hasPermission('clients:read'), off: 'not granted' },
                { label: 'Reports', on: hasPermission('reports:read'), off: 'not granted' },
                { label: 'Team & audit administration', on: isAdmin, off: 'admin only' },
              ].map((r) => (
                <div key={r.label} className="flex items-center justify-between rounded-md bg-surface-subtle px-3 py-2">
                  <span className="text-sm text-slate-600">{r.label}</span>
                  <Badge tone={r.on ? 'success' : 'default'}>{r.on ? 'Granted' : r.off}</Badge>
                </div>
              ))}
            </div>
          </Card>
        ) : null}

        {/* ── CLIENT: their own matter visibility ────────────────── */}
        {isClient ? (
          <Card heading="Your matter" hint="what you can see">
            <div className="space-y-2">
              <div className="flex items-center justify-between rounded-md bg-surface-subtle px-3 py-2">
                <span className="text-sm text-slate-600">Matter files</span>
                <Badge tone={hasPermission('files:read') ? 'success' : 'default'}>
                  {hasPermission('files:read') ? 'Visible' : 'Not granted'}
                </Badge>
              </div>
              <div className="flex items-center justify-between rounded-md bg-surface-subtle px-3 py-2">
                <span className="text-sm text-slate-600">Documents</span>
                <Badge tone={hasPermission('documents:read') ? 'success' : 'default'}>
                  {hasPermission('documents:read') ? 'Visible' : 'Not granted'}
                </Badge>
              </div>
              <p className="pt-1 text-xs text-slate-400">
                You see only your own matter — other clients and firm administration are not visible.
              </p>
            </div>
          </Card>
        ) : null}

        {/* ── Admin-only: team ─────────────────────────────────────── */}
        {isAdmin ? (
          <Card heading="Team" hint="live from the Team API" actions={
            <Link to="/team"><Button variant="ghost" size="sm">Manage ›</Button></Link>
          }>
            {membersLoading ? (
              <div className="flex justify-center py-4"><Spinner label="Loading team…" /></div>
            ) : (
              <>
                <div className="grid grid-cols-3 gap-2 text-center">
                  <div className="rounded-md bg-surface-subtle px-2 py-2">
                    <p className="text-lg font-semibold text-ink">{members?.length ?? 0}</p>
                    <p className="text-[11px] text-slate-400">members</p>
                  </div>
                  <div className="rounded-md bg-surface-subtle px-2 py-2">
                    <p className="text-lg font-semibold text-ink">{activeMembers}</p>
                    <p className="text-[11px] text-slate-400">active</p>
                  </div>
                  <div className="rounded-md bg-surface-subtle px-2 py-2">
                    <p className={`text-lg font-semibold ${pendingMembers ? 'text-warning' : 'text-ink'}`}>{pendingMembers}</p>
                    <p className="text-[11px] text-slate-400">pending</p>
                  </div>
                </div>
                <p className="mt-2 text-xs text-slate-400">{roles?.length ?? 0} roles available in your firm</p>
              </>
            )}
          </Card>
        ) : null}

        {/* ── Admin-only: audit chain ──────────────────────────────── */}
        {isAdmin ? (
          <Card
            heading="Audit chain"
            hint="tamper-evidence status"
            actions={
              <div className="flex gap-2">
                <Button variant="ghost" size="sm" loading={reverify.isPending} onClick={() => reverify.mutate()}>
                  Re-verify
                </Button>
                <Link to="/audit"><Button variant="secondary" size="sm">View ›</Button></Link>
              </div>
            }
          >
            {chain.data ? (
              <div className="flex items-center gap-2">
                <Badge tone={chain.data.ok ? 'success' : 'danger'}>
                  {chain.data.ok ? `INTACT · ${chain.data.events} events` : `BROKEN @ #${chain.data.brokenAtSeq}`}
                </Badge>
                <span className="text-xs text-slate-400">SHA-256, genesis-sealed</span>
              </div>
            ) : chain.isLoading ? (
              <div className="flex justify-center py-4"><Spinner label="Verifying chain…" /></div>
            ) : (
              <p className="text-sm text-slate-400">Verification pending.</p>
            )}
          </Card>
        ) : null}

        {/* ── Admin: settings ──────────────────────────────────────── */}
        {hasPermission('firm:write') ? (
          <Card heading="Settings">
            <p className="text-sm text-slate-500">Firm configuration and team access.</p>
            <div className="mt-3"><Link to="/settings"><Button variant="secondary" size="sm">Open Settings</Button></Link></div>
          </Card>
        ) : null}
      </div>
    </div>
  );
}
