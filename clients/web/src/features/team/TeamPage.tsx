import { useState } from 'react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { teamApi, type Member, type TeamRole } from '@/lib/api/team';
import { useAuthStore } from '@/features/auth/store';
import {
  useToast,
  Badge,
  Button,
  Card,
  ErrorNotice,
  Input,
  roleTone,
  SectionTitle,
  Select,
  Spinner,
} from '@/components/ui';
import { apiErrorDetail, apiStatusOf, apiRefOf } from '@/lib/api/error';

const statusTone = (s: string) => (s === 'ACTIVE' ? 'success' : s === 'SUSPENDED' ? 'danger' : 'warning');

export default function TeamPage() {
  const qc = useQueryClient();
  const toast = useToast();
  const user = useAuthStore((s) => s.user);

  const membersQuery = useQuery({
    queryKey: ['team-members'],
    queryFn: teamApi.members,
  });
  const rolesQuery = useQuery({
    queryKey: ['team-roles'],
    queryFn: teamApi.roles,
  });
  const members = membersQuery.data;
  const roles = rolesQuery.data;
  const membersLoading = membersQuery.isLoading;
  const rolesLoading = rolesQuery.isLoading;

  const invalidate = () => {
    qc.invalidateQueries({ queryKey: ['team-members'] });
    qc.invalidateQueries({ queryKey: ['team-roles'] });
  };

  const assign = useMutation({
    mutationFn: ({ userId, roleId }: { userId: string; roleId: string }) => teamApi.assignRole(userId, roleId),
    onSuccess: () => {
      invalidate();
      toast.push('success', 'Role updated');
    },
    onError: (e: unknown) => toast.push('error', 'Role change failed', apiErrorDetail(e)),
  });

  const [addOpen, setAddOpen] = useState(false);
  const [newEmail, setNewEmail] = useState('');
  const [newFirst, setNewFirst] = useState('');
  const [newRole, setNewRole] = useState('');
  const add = useMutation({
    mutationFn: () => teamApi.addMember({ email: newEmail, roleId: newRole, firstName: newFirst || undefined }),
    onSuccess: () => {
      invalidate();
      setAddOpen(false);
      setNewEmail('');
      setNewFirst('');
      setNewRole('');
      toast.push('success', 'Member added', 'Invited with PENDING status — verify email to activate');
    },
    onError: (e: unknown) => toast.push('error', 'Could not add member', apiErrorDetail(e)),
  });

  const approve = useMutation({
    mutationFn: (userId: string) => teamApi.approveMember(userId),
    onSuccess: () => {
      invalidate();
      toast.push('success', 'Member approved', 'They are now active in your firm');
    },
    onError: (e: unknown) => toast.push('error', 'Could not approve member', apiErrorDetail(e)),
  });

  const reject = useMutation({
    mutationFn: ({ userId, reason }: { userId: string; reason?: string }) => teamApi.rejectMember(userId, reason),
    onSuccess: () => {
      invalidate();
      toast.push('success', 'Invitation rejected', 'The member is marked rejected and cannot sign in');
    },
    onError: (e: unknown) => toast.push('error', 'Could not reject member', apiErrorDetail(e)),
  });

  const deactivate = useMutation({
    mutationFn: ({ userId, reason }: { userId: string; reason?: string }) => teamApi.deactivateMember(userId, reason),
    onSuccess: () => {
      invalidate();
      toast.push('success', 'Member deactivated', 'They can no longer access the firm');
    },
    onError: (e: unknown) => toast.push('error', 'Could not deactivate member', apiErrorDetail(e)),
  });

  const reactivate = useMutation({
    mutationFn: (userId: string) => teamApi.reactivateMember(userId),
    onSuccess: () => {
      invalidate();
      toast.push('success', 'Member reactivated', 'They now have access again');
    },
    onError: (e: unknown) => toast.push('error', 'Could not reactivate member', apiErrorDetail(e)),
  });

  return (
    <div>
      <SectionTitle hint="Firm members, their roles, and the role catalog. Changes are server-side enforced on every request.">
        Team & Roles
      </SectionTitle>

      <div className="mt-4 grid gap-4 lg:grid-cols-[1fr_320px]">
        {/* Members */}
        <Card heading="Members" hint={members?.length ? `${members.length} in this firm` : undefined}
          actions={
            <Button size="sm" variant="primary" onClick={() => setAddOpen((v) => !v)} disabled={rolesLoading}>
              {addOpen ? 'Close' : 'Add member'}
            </Button>
          }
        >
          {membersQuery.isError ? (
            <div className="py-4">
              <ErrorNotice
                title="Could not load members"
                message={apiErrorDetail(membersQuery.error)}
                code={apiStatusOf(membersQuery.error)}
                correlationId={apiRefOf(membersQuery.error)}
                onRetry={() => membersQuery.refetch()}
              />
            </div>
          ) : membersLoading || rolesLoading ? (
            <div className="flex justify-center py-8"><Spinner label="Loading team…" /></div>
          ) : !members?.length ? (
            <p className="py-6 text-sm text-slate-400">No members yet.</p>
          ) : (
            <div className="divide-y divide-line">
              {members.map((m: Member) => (
                <MemberRow key={m.id} member={m} roles={roles ?? []} me={m.id === user?.id}
                  busy={assign.isPending} assign={(roleId) => assign.mutate({ userId: m.id, roleId })}
                  approveBusy={approve.isPending} rejectBusy={reject.isPending}
                  onApprove={() => approve.mutate(m.id)}
                  onReject={(reason) => reject.mutate({ userId: m.id, reason })}
                  deactivateBusy={deactivate.isPending}
                  onDeactivate={(reason) => deactivate.mutate({ userId: m.id, reason })}
                  reactivateBusy={reactivate.isPending}
                  onReactivate={() => reactivate.mutate(m.id)} />
              ))}
            </div>
          )}

          {addOpen ? (
            <div className="mt-4 rounded-md border border-line bg-surface-subtle/60 p-3">
              <p className="mb-2 text-xs font-medium uppercase tracking-wide text-slate-400">Invite a member</p>
              <div className="grid gap-2 sm:grid-cols-2">
                <Input label="Email *" placeholder="jane@firm.co.uk" value={newEmail} onChange={(e) => setNewEmail(e.target.value)} />
                <Input label="First name" value={newFirst} onChange={(e) => setNewFirst(e.target.value)} />
              </div>
              <div className="mt-2">
                <Select label="Role" value={newRole} onChange={(e) => setNewRole(e.target.value)}>
                  <option value="" disabled>Select a role…</option>
                  {(roles ?? []).map((r: TeamRole) => (
                    <option key={r.id} value={r.id}>{r.name} {r.permissions.includes('*') ? '(full access)' : ''}</option>
                  ))}
                </Select>
              </div>
              <div className="mt-3 flex gap-2">
                <Button size="sm" loading={add.isPending} disabled={!newEmail || !newRole}
                  onClick={() => add.mutate()}>Add</Button>
                <Button size="sm" variant="ghost" onClick={() => setAddOpen(false)}>Cancel</Button>
              </div>
            </div>
          ) : null}
        </Card>

        {/* Roles */}
        <Card heading="Roles" hint="Role catalog for this firm (system + custom)">
          {rolesQuery.isError ? (
            <div className="py-4">
              <ErrorNotice
                title="Could not load roles"
                message={apiErrorDetail(rolesQuery.error)}
                code={apiStatusOf(rolesQuery.error)}
                correlationId={apiRefOf(rolesQuery.error)}
                onRetry={() => rolesQuery.refetch()}
              />
            </div>
          ) : rolesLoading ? (
            <div className="flex justify-center py-8"><Spinner label="Loading roles…" /></div>
          ) : (
            <ul className="space-y-3">
              {(roles ?? []).map((r: TeamRole) => (
                <li key={r.id} className="rounded-md border border-line p-2.5">
                  <div className="flex items-center justify-between">
                    <span className="text-sm font-medium text-ink">{r.name}</span>
                    <Badge tone={roleTone(r.name)}>{r.isSystem ? 'SYSTEM' : 'CUSTOM'}</Badge>
                  </div>
                  <p className="mt-1 font-mono text-[11px] text-slate-500">
                    {r.permissions.includes('*') ? 'full access (*)' : r.permissions.join(' · ') || 'no permissions'}
                  </p>
                </li>
              ))}
            </ul>
          )}
          {roles?.length ? (
            <p className="mt-3 text-[11px] text-slate-400">
              Reassign a member's role in the list — the change takes effect on their next request.
            </p>
          ) : null}
        </Card>
      </div>

      {assign.isError ? (
        <div className="mt-4">
          <ErrorNotice
            title="Role change failed"
            message={apiErrorDetail(assign.error)}
            code={apiStatusOf(assign.error)}
            correlationId={apiRefOf(assign.error)}
            onRetry={
              assign.variables
                ? () => assign.mutate({ ...assign.variables! })
                : undefined
            }
            retryLabel="Try again"
          />
        </div>
      ) : null}
    </div>
  );
}

function MemberRow({
  member, roles, me, busy, assign,
  approveBusy, rejectBusy, onApprove, onReject,
  deactivateBusy, onDeactivate, reactivateBusy, onReactivate,
}: {
  member: Member;
  roles: TeamRole[];
  me: boolean;
  busy: boolean;
  assign: (roleId: string) => void;
  approveBusy: boolean;
  rejectBusy: boolean;
  onApprove: () => void;
  onReject: (reason?: string) => void;
  deactivateBusy: boolean;
  onDeactivate: (reason?: string) => void;
  reactivateBusy: boolean;
  onReactivate: () => void;
}) {
  const [rejectOpen, setRejectOpen] = useState(false);
  const [reason, setReason] = useState('');
  const [deactivateOpen, setDeactivateOpen] = useState(false);
  const pendingApproval = member.status === 'PENDING_APPROVAL';
  const active = member.status === 'ACTIVE';
  const suspended = member.status === 'SUSPENDED';
  return (
    <div className="flex flex-wrap items-center gap-3 py-3">
      <div className="min-w-0 flex-1">
        <p className="truncate text-sm font-medium text-ink">
          {member.firstName ? `${member.firstName} ` : ''}{member.email}
          {me ? <span className="ml-2 text-xs text-slate-400">(you)</span> : null}
        </p>
        <div className="mt-1 flex items-center gap-1.5">
          <Badge tone={statusTone(member.status)}>{member.status}</Badge>
          {member.lastLoginAt ? (
            <span className="text-[11px] text-slate-400">last login {new Date(member.lastLoginAt).toLocaleDateString()}</span>
          ) : (
            <span className="text-[11px] text-slate-400">never logged in</span>
          )}
        </div>
      </div>

      {pendingApproval ? (
        <div className="flex flex-col items-end gap-2">
          {!rejectOpen ? (
            <div className="mt-1 flex items-center gap-2">
              <Button size="sm" variant="primary" loading={approveBusy} onClick={onApprove}>
                Approve
              </Button>
              <Button size="sm" variant="danger" loading={rejectBusy} onClick={() => setRejectOpen(true)}>
                Reject
              </Button>
            </div>
          ) : (
            <div className="rounded-md border border-red-300/60 bg-red-50 p-3">
              <p className="text-xs font-medium text-red-800">
                Rejecting revokes this member's invitation; the row stays visible for the audit trail.
              </p>
              <div className="mt-2 flex flex-wrap items-center gap-2">
                <input
                  type="text"
                  className="min-w-0 flex-1 rounded-md border border-line px-2 py-1 text-xs"
                  placeholder="Reason (optional)"
                  value={reason}
                  onChange={(e) => setReason(e.target.value)}
                />
                <Button
                  size="sm"
                  variant="danger"
                  loading={rejectBusy}
                  onClick={() => { onReject(reason || undefined); setRejectOpen(false); setReason(''); }}
                >
                  Confirm reject
                </Button>
                <Button size="sm" variant="ghost" onClick={() => { setRejectOpen(false); setReason(''); }}>
                  Cancel
                </Button>
              </div>
            </div>
          )}
        </div>
      ) : null}

      {member.status === 'REJECTED' ? (
        <div className="mt-2 flex items-center gap-2">
          <span className="text-xs text-slate-400">Invitation rejected</span>
        </div>
      ) : null}

      {!pendingApproval && !suspended ? (
        <div className="flex items-center gap-2">
          <span className="text-xs text-slate-500">Role</span>
          <Select
            aria-label={`role for ${member.email}`}
            value={member.roleId ?? ''}
            disabled={busy}
            onChange={(e) => e.target.value && assign(e.target.value)}
            className="w-40"
          >
            {roles.map((r) => (
              <option key={r.id} value={r.id}>{r.name}</option>
            ))}
          </Select>
        </div>
      ) : null}

      {deactivateOpen && active ? (
        <div className="rounded-md border border-red-300/60 bg-red-50 p-3">
          <p className="text-xs font-medium text-red-800">
            Deactivating this member will immediately remove their access to the firm.
          </p>
          <div className="mt-2 flex flex-wrap items-center gap-2">
            <input
              type="text"
              className="min-w-0 flex-1 rounded-md border border-line px-2 py-1 text-xs"
              placeholder="Reason (optional)"
              value={reason}
              onChange={(e) => setReason(e.target.value)}
            />
            <Button
              size="sm"
              variant="danger"
              loading={deactivateBusy}
              onClick={() => { onDeactivate(reason || undefined); setDeactivateOpen(false); setReason(''); }}
            >
              Confirm deactivate
            </Button>
            <Button size="sm" variant="ghost" onClick={() => { setDeactivateOpen(false); setReason(''); }}>
              Cancel
            </Button>
          </div>
        </div>
      ) : null}

      {active && !deactivateOpen ? (
        <div className="mt-2">
          <Button size="sm" variant="danger" onClick={() => setDeactivateOpen(true)}>
            Deactivate
          </Button>
        </div>
      ) : null}

      {suspended ? (
        <div className="mt-2 flex items-center gap-2">
          <Button size="sm" variant="primary" loading={reactivateBusy} onClick={onReactivate}>
            Reactivate
          </Button>
          <span className="text-xs text-slate-400">Member is deactivated</span>
        </div>
      ) : null}
    </div>
  );
}
