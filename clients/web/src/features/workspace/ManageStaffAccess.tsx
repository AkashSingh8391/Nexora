import { useState } from 'react';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import { teamApi, type Member } from '../../lib/api/team';
import { grantApi, type Grant } from '../../lib/api/grants';
import { authClient } from '../../lib/api/authClient';
import { clientsList, type Client, type ClientFile } from '../../lib/api/clients';
import { apiErrorDetail } from '../../lib/api/error';

/**
 * Firm Admin → Staff Management → "Manage Access".
 *
 * Independent Read / Write toggles for ONE staff member on a selected
 * client file. The toggles collapse to one effective permission level
 * (`write` / `read` / `none`) and are persisted through the backend's
 * idempotent `PUT /api/v1/grants/user/{id}/client-file/{id}/permission`
 * (sealed to the audit trail as `client_file.grant_updated`).
 *
 * Scoping rules (backend-enforced everywhere, mirrored here):
 *  - the admin picks ONE client, then ONE of that client's files; nothing
 *    is auto-granted — unselected files stay inaccessible to the member;
 *  - role caps still apply: a grant only unlocks what the member's role
 *    carries (STAFF holds the client_file:write capability, so a write
 *    grant on the selected file is live; weaker roles 403 at the role
 *    tier regardless of any grant);
 *  - work-group grants are a separate, parallel access source shown
 *    read-only below — revoking the direct grant never touches them.
 */

// ── helpers ──────────────────────────────────────────────────────────────────

function fullName(m: Member | undefined | null): string {
  if (!m) return 'Staff member';
  const n = [m.firstName, m.lastName].filter(Boolean).join(' ');
  return n || m.email;
}

/** Effective DIRECT level of a user's live grants on one client file. */
function levelOf(grants: Grant[], fileId: string): 'read' | 'write' | 'none' {
  const perms = grants.filter((g) => g.clientFileId === fileId).map((g) => g.permission);
  if (perms.includes('write')) return 'write';
  if (perms.includes('read')) return 'read';
  return 'none';
}

// Preview samples (kept in sync with the Workspace.tsx sample members).
const previewMembers: Member[] = [
  {
    id: 'sarah',
    email: 'sarah.m@brightview.co.uk',
    firstName: 'Sarah',
    lastName: 'Mitchell',
    status: 'ACTIVE',
    roleId: null,
    roleName: 'Firm Admin',
    lastLoginAt: null,
    hasPassword: true,
  },
  {
    id: 'daniel',
    email: 'daniel.h@brightview.co.uk',
    firstName: 'Daniel',
    lastName: 'Hughes',
    status: 'ACTIVE',
    roleId: null,
    roleName: 'Staff',
    lastLoginAt: null,
    hasPassword: true,
  },
];
const previewClients: Client[] = [
  {
    id: 'c-rivermill',
    name: 'Rivermill Trading',
    clientType: 'LIMITED_COMPANY',
    clientFileId: 'f-rivermill',
  } as Client,
  {
    id: 'c-crestfield',
    name: 'Crestfield Ltd',
    clientType: 'SOLE_TRADER',
    clientFileId: 'f-crestfield',
  } as Client,
];
const previewFiles: ClientFile[] = [
  { id: 'f-rivermill', clientId: 'c-rivermill', name: 'Rivermill Trading' } as ClientFile,
  { id: 'f-rivermill-wp', clientId: 'c-rivermill', name: 'Working papers' } as ClientFile,
  { id: 'f-crestfield', clientId: 'c-crestfield', name: 'Crestfield Ltd' } as ClientFile,
];

export default function ManageStaffAccess({ preview = false }: { preview?: boolean }) {
  const user = useAuthStore((s) => s.user);
  const qc = useQueryClient();
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();

  const members = useQuery({
    queryKey: ['workspace-members', user?.tenantId, user?.firmId, user?.id],
    queryFn: teamApi.members,
    enabled: !preview,
  });

  const targetId: string | undefined = preview
    ? (searchParams.get('member') || 'daniel')
    : (searchParams.get('member') || undefined);
  const member: Member | undefined = preview
    ? previewMembers.find((m) => m.id === targetId)
    : members.data?.find((m) => m.id === targetId);

  // Firm catalog (admin-tier roles carry clients:read + client_file:read).
  const clients = useQuery({
    queryKey: ['staff-access-clients', user?.tenantId, user?.firmId],
    queryFn: () => clientsList(0, 200),
    enabled: !preview && !!targetId,
  });
  const clientFiles = useQuery({
    queryKey: ['client-files', user?.tenantId, user?.firmId, user?.id],
    queryFn: async () => (await authClient.get<ClientFile[]>('/api/v1/client-files')).data,
    enabled: !preview && !!targetId,
  });
  const directGrants = useQuery({
    queryKey: ['grants-direct', targetId],
    queryFn: () => grantApi.listForUser(targetId!),
    enabled: !preview && !!targetId,
  });
  const groupGrants = useQuery({
    queryKey: ['grants-effective', targetId],
    queryFn: () => grantApi.effective(targetId!),
    enabled: !preview && !!targetId,
  });

  const clientRows: Client[] = preview ? previewClients : (clients.data?.clients ?? []);
  const fileRows: ClientFile[] = preview ? previewFiles : (clientFiles.data ?? []);

  // ── Selection: client → file (a grant covers ONE client file) ────────────
  const [clientId, setClientId] = useState('');
  const [fileId, setFileId] = useState('');
  const [pending, setPending] = useState<{ read: boolean; write: boolean } | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [msg, setMsg] = useState('');

  const level: 'read' | 'write' | 'none' = preview
    ? 'read' // demo state
    : levelOf(directGrants.data ?? [], fileId);

  /** Toggle boxes show the live level, or the unsaved pending edit. */
  const readChecked = pending ? pending.read : level !== 'none';
  const writeChecked = pending ? pending.write : level === 'write';
  // Write always includes read: while write is on, the read box is pinned on.
  const readPinned = writeChecked;

  const selectedFile = fileRows.find((f) => f.id === fileId);
  const selectedClient = clientRows.find((c) => c.id === (clientId || selectedFile?.clientId));
  const filesForSelectedClient = fileRows.filter(
    (f) => !selectedClient || f.clientId === selectedClient.id,
  );

  const invalidate = () => {
    qc.invalidateQueries({ queryKey: ['grants-direct', targetId] });
    qc.invalidateQueries({ queryKey: ['grants-effective', targetId] });
  };

  /** Persist [read, write] → one effective level: write > read > none. */
  async function apply(nextRead: boolean, nextWrite: boolean, label: 'save' | 'revoke') {
    if (!targetId || !fileId) return;
    const wantRead = nextRead || nextWrite; // write implies read
    const permission: 'read' | 'write' | 'none' = nextWrite ? 'write' : wantRead ? 'read' : 'none';
    if (preview) {
      setPending({ read: wantRead, write: nextWrite });
      setMsg(label === 'revoke' ? 'Access revoked.' : 'Permissions saved.');
      setBusy(false);
      return;
    }
    setBusy(true);
    setError('');
    setMsg('');
    try {
      await grantApi.setPermission(targetId, fileId, permission);
      invalidate();
      setPending(null);
      setMsg(
        permission === 'none'
          ? `Access to ${selectedFile?.name ?? 'this file'} revoked.`
          : `Access to ${selectedFile?.name ?? 'this file'} updated: ${permission === 'write' ? 'Read + Write' : 'Read only'}.`,
      );
    } catch (e) {
      setError(apiErrorDetail(e));
    } finally {
      setBusy(false);
    }
  }

  const dirty = pending !== null && (pending.read !== (level !== 'none') || pending.write !== (level === 'write'));

  // ── No valid member: pick who to manage ────────────────────────────────────
  if (!preview && !targetId) {
    return (
      <section aria-label="Manage staff access">
        <p>Pick a staff member to manage their client-file access:</p>
        <div className="flow-row">
          <label>
            Member
            <select
              value=""
              onChange={(e) =>
                e.target.value &&
                navigate(
                  (preview ? '/designs/manage-access' : '/team/manage-access') +
                    '?' +
                    new URLSearchParams({ member: e.target.value }).toString(),
                )
              }
            >
              <option value="" disabled>
                Select a staff member…
              </option>
              {members.data?.map((m) => (
                <option key={m.id} value={m.id}>
                  {fullName(m)}
                  {m.roleName ? ` (${m.roleName})` : ''}
                </option>
              ))}
            </select>
          </label>
          {members.data?.length === 0 && (
            <p>
              No staff members in this firm yet. <Link to="/team">Invite someone →</Link>
            </p>
          )}
        </div>
      </section>
    );
  }

  return (
    <section aria-label="Manage staff access">
      <div className="flow-row">
        <span className="monogram">{(fullName(member).charAt(0) || 'S').toUpperCase()}</span>
        <div>
          <b>{fullName(member)}</b>
          <p>
            {member?.roleName || 'Staff'}
            {member?.email ? ` · ${member.email}` : ''}
          </p>
        </div>
      </div>

      {!preview && targetId && !members.isLoading && !member && (
        <p className="hint">
          This member id isn't in the firm roster.{' '}
          <Link to="/team">Back to the team list →</Link>
        </p>
      )}

      <p className="hint">
        Grant access only to the client file you pick — everything else in the firm stays
        inaccessible to this staff member.
      </p>

      {/* Step 1: select client, then that client's files. */}
      <div className="flow-row">
        <label>
          Client
          <select
            value={clientId}
            disabled={!clientRows.length}
            onChange={(e) => {
              const cId = e.target.value;
              setClientId(cId);
              // Narrow the file list to the chosen client; drop the stale pick.
              setFileId(fileRows.find((f) => f.clientId === cId)?.id ?? '');
              setPending(null);
              setMsg('');
            }}
          >
            <option value="">
              {preview ? 'Select a client' : clients.isLoading ? 'Loading clients…' : 'Select a client'}
            </option>
            {clientRows.map((c) => (
              <option key={c.id} value={c.id}>
                {c.name}
              </option>
            ))}
          </select>
        </label>
        <label>
          File / folder
          <select
            value={fileId}
            disabled={!clientId || !filesForSelectedClient.length}
            onChange={(e) => {
              const fId = e.target.value;
              setFileId(fId);
              const f = fileRows.find((x) => x.id === fId);
              if (f) setClientId(f.clientId);
              setPending(null);
              setMsg('');
            }}
          >
            <option value="">{selectedClient ? `Select a file under ${selectedClient.name}` : 'Pick a client first'}</option>
            {filesForSelectedClient.map((f) => (
              <option key={f.id} value={f.id}>
                {f.name}
                {levelOf(directGrants.data ?? [], f.id) === 'write'
                  ? ' · currently Read + Write'
                  : levelOf(directGrants.data ?? [], f.id) === 'read'
                    ? ' · currently Read'
                    : ''}
              </option>
            ))}
          </select>
        </label>
      </div>

      {/* Step 2: independent Read / Write toggles for the selected file. */}
      {selectedFile ? (
        <div role="group" aria-label="Read and write permissions" className="flow-row toggles">
          <label className="toggle">
            <input
              type="checkbox"
              checked={readChecked}
              disabled={busy || readPinned}
              title={readPinned ? 'Write access includes read access' : undefined}
              onChange={(e) => {
                const nextRead = e.target.checked;
                // Unchecking Read while Write is on is a no-op (pinned);
                // unchecking it with Write off is a full revoke.
                if (nextRead || writeChecked) {
                  setPending({ read: nextRead || writeChecked, write: writeChecked });
                } else {
                  void apply(false, false, 'revoke');
                }
              }}
            />
            <span>
              Read access
              <em className="hint">View, download and search this file's documents</em>
            </span>
          </label>
          <label className="toggle">
            <input
              type="checkbox"
              checked={writeChecked}
              disabled={busy}
              onChange={(e) => {
                const nextWrite = e.target.checked;
                // Toggling Write on also grants Read (write implies read).
                setPending({ read: nextWrite || readChecked, write: nextWrite });
              }}
            />
            <span>
              Write access
              <em className="hint">Upload, update, rename and move documents in this file</em>
            </span>
          </label>
        </div>
      ) : (
        <p className="hint">Select a client and file above to manage its permissions.</p>
      )}

      <div className="flow-row">
        <button type="button" className="primary" disabled={!dirty || busy} onClick={() => void apply(readChecked, writeChecked, 'save')}>
          {busy ? 'Saving…' : 'Save permissions'}
        </button>
        <button
          type="button"
          className="danger"
          disabled={busy || !selectedFile}
          onClick={() => void apply(false, false, 'revoke')}
        >
          Revoke access
        </button>
        {msg && <p className="notice">{msg}</p>}
        {error && <p role="alert">{error}</p>}
      </div>

      {/* Parallel work-group source — read-only here; membership lives in Work Groups. */}
      {groupGrants.data?.filter((g) => g.type === 'work_group')?.length ? (
        <div>
          <p className="hint">
            Also visible through a Work Group — group access stays even if the direct grant is
            revoked.
          </p>
          <ul>
            {groupGrants.data
              ?.filter((g) => g.type === 'work_group')
              .map((g) => (
                <li key={g.clientFileId + g.source}>
                  {fileRows.find((f) => f.id === g.clientFileId)?.name || g.clientFileId} · {g.source} · {g.permission}
                </li>
              ))}
          </ul>
        </div>
      ) : null}

      <p className="hint">
        Role caps still apply: a grant only unlocks what {fullName(member).split(' ')[0]}'s role
        allows. Every grant, update and revocation is recorded in the audit trail.
      </p>
    </section>
  );
}
