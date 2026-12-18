import { useEffect, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient, type UseQueryResult } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import {
  clientsApi,
  clientTypeLabel,
  CLIENT_TYPES,
  type ClientStatus,
  type ClientType,
  type ClientActivityItem,
  type ClientAssignment,
} from '../../lib/api/clients';
import { teamApi, type Member } from '../../lib/api/team';
import { apiErrorDetail, apiStatusOf, apiRefOf } from '../../lib/api/error';
import { ErrorNotice, useToast } from '../../components/ui';
import './firm-dashboard.css';
import './client-pages.css';

/**
 * Client detail page (`/clients/:clientId`) — hub for the client-lifecycle
 * actions (Phases 3–7). Each section is gated on the EXACT backend permission
 * so the UI never offers an action the caller cannot perform:
 *
 *   facts + activities   → clients:read   (GET /clients/{id}, /activities)
 *   edit                 → clients:write  (PUT /clients/{id})
 *   status/archive/restore→ clients:manage (PATCH/POST lifecycle)
 *   client file          → client_file:read (GET /clients/{id}/file)
 *   assignments          → user:manage    (POST/GET/DELETE .../assignments)
 *
 * A role lacking `clients:read` (e.g. STAFF) that reaches this page via a
 * "my-clients" link sees the graceful error + back link — the backend 403s
 * the record fetch; we do not weaken that to open up the record.
 */
export default function ClientDetail() {
  const { clientId } = useParams<{ clientId: string }>();
  const can = useAuthStore((s) => s.hasPermission);
  const toast = useToast();
  const qc = useQueryClient();
  const id = clientId ?? '';

  // hasPermission already resolves the `*` wildcard, so a single check each.
  const canRead = can('clients:read');
  const canWrite = can('clients:write');
  const canManage = can('clients:manage');
  const canFile = can('client_file:read');
  const canAssign = can('user:manage');

  const client = useQuery({
    queryKey: ['client-detail', id],
    enabled: Boolean(id) && canRead,
    queryFn: () => clientsApi.get(id),
  });

  const file = useQuery({
    queryKey: ['client-file', id],
    enabled: Boolean(id) && canFile,
    queryFn: () => clientsApi.dedicatedFile(id),
  });

  const assignments = useQuery({
    queryKey: ['client-assignments', id],
    enabled: Boolean(id) && canAssign,
    queryFn: () => clientsApi.assignments(id),
  });

  const staff = useQuery({
    queryKey: ['team-members'],
    enabled: canAssign,
    queryFn: () => teamApi.members(),
  });

  const activities = useQuery({
    queryKey: ['client-activities', id],
    enabled: Boolean(id) && canRead,
    queryFn: () => clientsApi.activities(id, { order: 'DESC', size: 50 }),
  });

  const invalidate = () => {
    void qc.invalidateQueries({ queryKey: ['client-detail', id] });
    void qc.invalidateQueries({ queryKey: ['client-file', id] });
    void qc.invalidateQueries({ queryKey: ['client-assignments', id] });
    void qc.invalidateQueries({ queryKey: ['client-activities', id] });
    void qc.invalidateQueries({ queryKey: ['clients'] });
    void qc.invalidateQueries({ queryKey: ['my-clients'] });
  };

  const toggleStatus = useMutation({
    mutationFn: (s: ClientStatus) => clientsApi.changeStatus(id, s),
    onSuccess: () => {
      toast.push('success', 'Client status updated');
      invalidate();
    },
    onError: (e) => {
      const ref = apiRefOf(e);
      toast.push('error', 'Status change failed', ref ? `${apiErrorDetail(e)} (ref ${ref})` : apiErrorDetail(e));
    },
  });

  const archive = useMutation({
    mutationFn: () => clientsApi.archive(id),
    onSuccess: () => {
      toast.push('success', 'Client archived', 'Records and documents are retained — restore any time.');
      invalidate();
    },
    onError: (e) => toast.push('error', 'Archive failed', apiErrorDetail(e)),
  });

  const restore = useMutation({
    mutationFn: () => clientsApi.restore(id),
    onSuccess: () => {
      toast.push('success', 'Client restored');
      invalidate();
    },
    onError: (e) => toast.push('error', 'Restore failed', apiErrorDetail(e)),
  });

  const unassign = useMutation({
    mutationFn: (userId: string) => clientsApi.unassign(id, userId),
    onSuccess: () => {
      toast.push('success', 'Assignment removed');
      invalidate();
    },
    onError: (e) => toast.push('error', 'Could not remove assignment', apiErrorDetail(e)),
  });

  // ── Loading / error shell ─────────────────────────────────────────────
  if (id && canRead && client.isLoading) {
    return (
      <div className="fd">
        <div className="fd-page-head">
          <p>Loading client…</p>
        </div>
      </div>
    );
  }

  if (id && canRead && (client.isError || !client.data)) {
    return (
      <div className="fd">
        <div className="fd-page-head">
          <h1>Client</h1>
          <p>Could not load this client.</p>
        </div>
        <ErrorNotice
          title="Client not found or access denied"
          message={apiErrorDetail(client.error)}
          code={apiStatusOf(client.error)}
          correlationId={apiRefOf(client.error)}
          onRetry={() => void client.refetch()}
        />
        <div style={{ marginTop: 16 }}>
          <Link className="fd-btn" to="/clients">
            ← Back to clients
          </Link>
        </div>
      </div>
    );
  }

  const c = client.data;
  if (!c) {
    // STAFF (no clients:read) reached this page: no record fetch possible.
    return (
      <div className="fd">
        <div className="fd-page-head">
          <h1>Client</h1>
          <p>You don&apos;t have access to view this client&apos;s details.</p>
        </div>
        <div>
          <Link className="fd-btn" to="/clients">
            ← Back to clients
          </Link>
        </div>
      </div>
    );
  }

  const isArchived = c.status === 'ARCHIVED';

  return (
    <div className="fd">
      <div className="cl-detail-head">
        <div>
          <Link className="cl-back" to="/clients">
            ← All clients
          </Link>
          <div className="fd-head" style={{ marginBottom: 0 }}>
            <div>
              <h1 style={{ fontSize: 28 }}>
                {c.name}{' '}
                <span className={`cl-pill ${c.status.toLowerCase()}`}>{c.status}</span>
              </h1>
              <p>
                {clientTypeLabel(c.clientType)} · {c.emails.join(', ')} · since{' '}
                {new Date(c.createdAt).toLocaleDateString('en-GB')}
              </p>
            </div>
          </div>
        </div>
      </div>

      {/* ── Facts (firm-managed fields, editable below) ── */}
      <dl className="fd-panel cl-facts">
        <div>
          <dt>Emails</dt>
          <dd>{c.emails.join(', ')}</dd>
        </div>
        <div>
          <dt>Phone</dt>
          <dd>{c.phone || '—'}</dd>
        </div>
        <div>
          <dt>City / Postcode</dt>
          <dd>{[c.address?.city, c.address?.postcode].filter(Boolean).join(' · ') || '—'}</dd>
        </div>
        <div>
          <dt>Notes</dt>
          <dd>{c.notes || '—'}</dd>
        </div>
      </dl>

      {/* ── Record (system-generated, read-only; source shown) ── */}
      <div className="fd-panel" style={{ marginTop: 16, fontSize: 14, padding: 20 }}>
        <h3 style={{ margin: '0 0 10px', fontSize: 16, color: '#211d36', fontWeight: 700 }}>
          Record details <span style={{ fontWeight: 400, textTransform: 'none' }}>(generated by the system)</span>
        </h3>
        <dl className="cl-facts" style={{ margin: 0 }}>
          <div>
            <dt>Client ID</dt>
            <dd><span style={{ overflowWrap: 'anywhere' }}>{c.id}</span></dd>
          </div>
          <div>
            <dt>Client file ID</dt>
            <dd>{c.clientFileId ? <span style={{ overflowWrap: 'anywhere' }}>{c.clientFileId}</span> : '—'}</dd>
          </div>
          <div>
            <dt>Created</dt>
            <dd>
              {new Date(c.createdAt).toLocaleDateString('en-GB')}
              {c.createdBy ? <span style={{ color: '#8b8798' }}> · by user {String(c.createdBy).slice(0, 8)}</span> : ''}
            </dd>
          </div>
          <div>
            <dt>Status</dt>
            <dd>{c.status}</dd>
          </div>
          <div>
            <dt>Last updated</dt>
            <dd>{new Date(c.updatedAt).toLocaleString('en-GB')}</dd>
          </div>
        </dl>
      </div>

      {/* ── Lifecycle actions (clients:manage) ── */}
      {canManage && (
        <div className="cl-actions" style={{ margin: '16px 0' }}>
          {!isArchived ? (
            <>
              <button
                className="fd-btn"
                onClick={() => toggleStatus.mutate(c.status === 'ACTIVE' ? 'INACTIVE' : 'ACTIVE')}
                disabled={toggleStatus.isPending}
              >
                {c.status === 'ACTIVE' ? 'Deactivate' : 'Activate'}
              </button>
              <button
                className="fd-btn fd-btn-danger"
                onClick={() => {
                  if (window.confirm(`Archive “${c.name}”? Documents and folders are kept.`)) {
                    archive.mutate();
                  }
                }}
                disabled={archive.isPending}
              >
                Archive
              </button>
            </>
          ) : (
            <button className="fd-btn fd-btn-primary" onClick={() => restore.mutate()} disabled={restore.isPending}>
              Restore client
            </button>
          )}
        </div>
      )}

      {/* ── Edit (clients:write) ── */}
      {canWrite && !isArchived && <EditClientPanel clientId={id} onSaved={invalidate} />}

      {/* ── Dedicated client file (client_file:read) ── */}
      {canFile && (
        <div className="cl-section">
          <h2>Client file</h2>
          {file.data ? (
            <div className="cl-section-row">
              <div className="who">
                <b>{file.data.name}</b>
                <p>
                  Reference {file.data.matterRef || '—'} · created{' '}
                  {new Date(file.data.createdAt).toLocaleDateString('en-GB')}
                  {file.data.folders && file.data.folders.length > 0
                    ? ` · ${file.data.folders.length} folder${file.data.folders.length === 1 ? '' : 's'}`
                    : ''}
                </p>
              </div>
              <Link className="fd-btn fd-listcard-btn" to="/files">
                Open in Drive
              </Link>
            </div>
          ) : file.isError ? (
            <ErrorNotice
              title="Could not load the client file"
              message={apiErrorDetail(file.error)}
              code={apiStatusOf(file.error)}
              correlationId={apiRefOf(file.error)}
              onRetry={() => void file.refetch()}
            />
          ) : null}
        </div>
      )}

      {/* ── Assignments (user:manage) ── */}
      {canAssign && (
        <AssignmentsPanel
          id={id}
          canManage={canManage}
          notArchived={!isArchived}
          assignments={assignments}
          staff={staff}
          onRemove={(userId) => unassign.mutate(userId)}
          removing={unassign.isPending}
          onAssigned={invalidate}
        />
      )}

      {/* ── Activity timeline (clients:read) ── */}
      {canRead && (
        <div className="cl-section">
          <h2>Activity</h2>
          {activities.data ? (
            activities.data.activities.length === 0 ? (
              <p style={{ color: '#625e74', fontSize: 14 }}>No activity recorded yet.</p>
            ) : (
              <ul className="cl-activity">
                {activities.data.activities.map((a) => (
                  <li key={a.id}>
                    <span className="dot" aria-hidden />
                    <span className="when">{new Date(a.occurredAt).toLocaleString('en-GB')}</span>
                    <div className="what">
                      <b>{activityLabel(a.actionName)}</b>
                      <p>{activitySummary(a)}</p>
                      {a.eventHash && (
                        <div className="integrity">
                          integrity · seq {a.chainSeq ?? '—'} · <code>{a.eventHash.slice(0, 16)}…</code>
                        </div>
                      )}
                    </div>
                  </li>
                ))}
              </ul>
            )
          ) : activities.isError ? (
            <ErrorNotice
              title="Could not load activity"
              message={apiErrorDetail(activities.error)}
              code={apiStatusOf(activities.error)}
              correlationId={apiRefOf(activities.error)}
              onRetry={() => void activities.refetch()}
            />
          ) : null}
        </div>
      )}
    </div>
  );
}

// ── Edit panel (clients:write) ─────────────────────────────────────────

function EditClientPanel({ clientId, onSaved }: { clientId: string; onSaved: () => void }) {
  const toast = useToast();
  // Same cache entry as the page's own detail query — react-query dedupes
  // by key, so no extra request goes out.
  const client = useQuery({
    queryKey: ['client-detail', clientId],
    queryFn: () => clientsApi.get(clientId),
  });
  const prefill = client.data;
  const [name, setName] = useState(() => prefill?.name ?? '');
  const [phone, setPhone] = useState(() => prefill?.phone ?? '');
  const [city, setCity] = useState(() => prefill?.address?.city ?? '');
  const [postcode, setPostcode] = useState(() => prefill?.address?.postcode ?? '');
  const [notes, setNotes] = useState(() => prefill?.notes ?? '');
  const [type, setType] = useState<string>(prefill?.clientType ?? 'LIMITED_COMPANY');
  const [hydrated, setHydrated] = useState(prefill !== undefined);
  const [saving, setSaving] = useState(false);

  // If the detail query resolved after mount (slow first load), hydrate
  // the fields exactly once.
  useEffect(() => {
    if (prefill && !hydrated) {
      setName(prefill.name);
      setPhone(prefill.phone ?? '');
      setCity(prefill.address?.city ?? '');
      setPostcode(prefill.address?.postcode ?? '');
      setNotes(prefill.notes ?? '');
      setType(prefill.clientType);
      setHydrated(true);
    }
  }, [prefill, hydrated]);

  const isDirty =
    prefill !== undefined &&
    (name !== prefill.name ||
      phone !== (prefill.phone ?? '') ||
      city !== (prefill.address?.city ?? '') ||
      postcode !== (prefill.address?.postcode ?? '') ||
      notes !== (prefill.notes ?? '') ||
      type !== prefill.clientType);

  // Legacy records (pre-V21 client_parties) can carry a type outside the
  // three PRD values; keep it selectable so the edit panel doesn't
  // silently reset it to the default option when the user saves another field.
  const typeOptions: readonly string[] = CLIENT_TYPES.includes(type as ClientType)
    ? CLIENT_TYPES
    : [...CLIENT_TYPES, type];

  async function save() {
    setSaving(true);
    try {
      // Omit the type when it was NOT changed: legacy records (pre-V21
      // INDIVIDUAL / TRADER) are not accepted values by the API, so only a
      // deliberate change (always to one of the three PRD types) is sent.
      const typeChanged = type !== prefill?.clientType;
      await clientsApi.update(clientId, {
        name: name.trim() || null,
        clientType: typeChanged ? (type as ClientType) : undefined,
        phone: phone.trim() || null,
        city: city.trim() || null,
        postcode: postcode.trim() || null,
        // '' explicitly clears the notes; an untouched field is still
        // sent so the isDirty above reflects exactly what was typed.
        notes: notes.trim(),
      });
      toast.push('success', 'Client updated');
      onSaved();
    } catch (e) {
      toast.push('error', 'Update failed', apiErrorDetail(e));
    } finally {
      setSaving(false);
    }
  }

  return (
    <div className="cl-section">
      <h2>Edit</h2>
      <div className="fd-panel cl-form">
        <div className="cl-form-grid">
          <label className="fd-field">
            <span>Name</span>
            <input value={name} onChange={(e) => setName(e.target.value)} />
          </label>
          <label className="fd-field">
            <span>Type</span>
            <select value={type} onChange={(e) => setType(e.target.value)}>
              {typeOptions.map((t) => (
                <option key={t} value={t}>
                  {clientTypeLabel(t)}
                </option>
              ))}
            </select>
          </label>
          <label className="fd-field">
            <span>Phone</span>
            <input value={phone} onChange={(e) => setPhone(e.target.value)} />
          </label>
          <label className="fd-field">
            <span>City</span>
            <input value={city} onChange={(e) => setCity(e.target.value)} />
          </label>
          <label className="fd-field">
            <span>Postcode</span>
            <input value={postcode} onChange={(e) => setPostcode(e.target.value)} />
          </label>
          <label className="fd-field">
            <span>Notes <em style={{ fontWeight: 400, color: '#8b8798' }}>(optional)</em></span>
            <textarea
              value={notes}
              onChange={(e) => setNotes(e.target.value)}
              placeholder="Internal notes about this client…"
              rows={3}
              style={{ maxWidth: 420 }}
            />
          </label>
        </div>
        <div className="cl-form-actions">
          <button className="fd-btn fd-btn-primary" onClick={save} disabled={saving || !isDirty}>
            {saving ? 'Saving…' : 'Save changes'}
          </button>
        </div>
      </div>
    </div>
  );
}

// ── Assignments panel (user:manage) ───────────────────────────────────

function AssignmentsPanel({
  id,
  canManage,
  notArchived,
  assignments,
  staff,
  onRemove,
  removing,
  onAssigned,
}: {
  id: string;
  canManage: boolean;
  notArchived: boolean;
  assignments: UseQueryResult<ClientAssignment[]>;
  staff: UseQueryResult<Member[]>;
  onRemove: (userId: string) => void;
  removing: boolean;
  onAssigned: () => void;
}) {
  const toast = useToast();
  const [pick, setPick] = useState('');

  const assignedIds = new Set(assignments.data?.map((a) => a.userId) ?? []);
  const eligible = (staff.data ?? []).filter((m) => m.status === 'ACTIVE' && !assignedIds.has(m.id));

  async function doAssign() {
    if (!pick) return;
    const chosen = (staff.data ?? []).find((m) => m.id === pick);
    try {
      await clientsApi.assign(id, { userId: pick });
      toast.push('success', 'Assigned to client', chosen ? chosen.email : undefined);
      setPick('');
      onAssigned();
    } catch (e) {
      toast.push('error', 'Assignment failed', apiErrorDetail(e));
    }
  }

  return (
    <div className="cl-section">
      <h2>Assigned staff &amp; partners</h2>
      {assignments.data && assignments.data.length > 0 ? (
        assignments.data.map((a) => (
          <div className="cl-section-row" key={a.id}>
            <div className="who">
              <b>{a.userName}</b>
              <p>
                {a.role} · {a.permission} access · since {new Date(a.assignedAt).toLocaleDateString('en-GB')}
              </p>
            </div>
            {canManage && notArchived && (
              <button
                className="fd-btn"
                style={{ width: 'auto', height: 34, padding: '0 14px' }}
                onClick={() => onRemove(a.userId)}
                disabled={removing}
              >
                Remove
              </button>
            )}
          </div>
        ))
      ) : (
        <p style={{ color: '#625e74', fontSize: 14 }}>No staff or partners assigned to this client yet.</p>
      )}
      {canManage && notArchived && eligible.length > 0 && (
        <div style={{ display: 'flex', gap: 10, alignItems: 'center', marginTop: 12 }}>
          <select className="cl-filter" value={pick} onChange={(e) => setPick(e.target.value)} aria-label="Choose team member to assign">
            <option value="">Assign a team member…</option>
            {eligible.map((m) => (
              <option key={m.id} value={m.id}>
                {m.firstName && m.lastName ? `${m.firstName} ${m.lastName}` : m.email} ({m.roleName ?? 'no role'})
              </option>
            ))}
          </select>
          <button className="fd-btn fd-btn-primary" onClick={doAssign} disabled={!pick}>
            Assign
          </button>
        </div>
      )}
    </div>
  );
}

// ── helpers ────────────────────────────────────────────────────────────

function activityLabel(actionName: string): string {
  switch (actionName) {
    case 'CLIENT_CREATED':
      return 'Client created';
    case 'CLIENT_UPDATED':
      return 'Client updated';
    case 'CLIENT_STATUS_CHANGED':
      return 'Status changed';
    case 'CLIENT_ARCHIVED':
      return 'Archived';
    case 'CLIENT_RESTORED':
      return 'Restored';
    case 'STAFF_ASSIGNED':
      return 'Staff assigned';
    case 'STAFF_REMOVED':
      return 'Staff removed';
    default:
      return actionName;
  }
}

function activitySummary(a: ClientActivityItem): string {
  const d = a.details ?? {};
  const user = a.actorName ? `${a.actorName} ` : '';
  switch (a.actionName) {
    case 'CLIENT_CREATED':
      return `${user}created this client`;
    case 'CLIENT_UPDATED':
      return `${user}updated the client details`;
    case 'CLIENT_STATUS_CHANGED':
      // The audit detail keys are `from` / `to` (ClientService.changeStatus).
      return `${user}changed status ${String(d.from ?? '—')} → ${String(d.to ?? '—')}`;
    case 'CLIENT_ARCHIVED':
      return `${user}archived the client`;
    case 'CLIENT_RESTORED':
      return `${user}restored the client`;
    case 'STAFF_ASSIGNED':
      return `${user}assigned ${String(d.userName ?? d.user_id ?? 'a team member')}`;
    case 'STAFF_REMOVED':
      return `${user}removed ${String(d.userName ?? d.user_id ?? 'a team member')}`;
    default:
      return user.trim();
  }
}
