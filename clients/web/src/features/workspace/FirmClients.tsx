import { useState } from 'react';
import { Link } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import {
  clientsApi,
  clientTypeLabel,
  CLIENT_TYPES,
  type ClientType,
} from '../../lib/api/clients';
import { apiErrorDetail, apiStatusOf, apiRefOf } from '../../lib/api/error';
import { ErrorNotice } from '../../components/ui';
import { StaffHome } from './Workspace';
import AddClientModal from './AddClientModal';
import './firm-dashboard.css';
import './client-pages.css';

/**
 * Figma "Workspace · Empty Clients" (237:3303) — now wired to the Client
 * Management module (`/api/v1/clients`), the firm's real client records
 * (`tenant_common.clients`, V21), with search / filters / pagination and a
 * personal "My clients" tab (Phase 6, `/clients/my-clients`).
 *
 * Roles without `clients:read` (e.g. STAFF) land on the personal
 * "My clients" view (their own assignments, §406 object grants) — the firm
 * catalog query is `clients:read`-gated on the backend (403 otherwise).
 */
type Tab = 'firm' | 'mine';

export default function FirmClients({ preview = false }: { preview?: boolean }) {
  const user = useAuthStore((s) => s.user);
  const can = useAuthStore((s) => s.hasPermission);
  const qc = useQueryClient();

  // Firm-admin capability = the `clients:read` permission (FIRM_ADMIN,
  // PARTNER, ACCOUNTANT, READ_ONLY). STAFF/CLIENT roles have no
  // `clients:read`: they only ever see their own assigned clients.
  const canManageFirm = can('clients:read');
  const [tab, setTab] = useState<Tab>(preview || canManageFirm ? 'firm' : 'mine');
  const [addOpen, setAddOpen] = useState(false);
  const [search, setSearch] = useState('');
  const [status, setStatus] = useState('');
  const [type, setType] = useState<ClientType | ''>('');
  const [archived, setArchived] = useState(false);
  const [page, setPage] = useState(0);

  // The firm catalog. The `archived` checkbox means "show me ARCHIVED
  // clients" (backend hides them from normal listings); the status filter
  // is only meaningful for non-archived.
  const firmClients = useQuery({
    queryKey: [
      'clients',
      user?.tenantId,
      user?.firmId,
      tab === 'firm' ? search : '',
      status,
      type,
      archived,
      page,
    ],
    enabled: !preview && tab === 'firm',
    queryFn: () =>
      clientsApi.list({
        search: search || undefined,
        status: !archived && status ? (status as 'ACTIVE' | 'INACTIVE') : undefined,
        type: type || undefined,
        archived,
        page,
        size: 20,
      }),
  });

  // The caller's own assignments (Phase 6) — deliberately NOT gated on
  // clients:read: a STAFF account without that permission still lists the
  // clients it was assigned to (backend: `/my-clients` needs only firm auth,
  // the result is always scoped to the caller's own grants).
  const myClients = useQuery({
    queryKey: ['my-clients', user?.tenantId, user?.firmId],
    enabled: !preview && tab === 'mine',
    queryFn: () => clientsApi.myClients(),
  });

  // Live mode + no firm-catalog capability → the personal staff view, same
  // rule as the rest of the workspace.
  if (!preview && !canManageFirm && tab !== 'mine') return <StaffHome />;

  return (
    <div className="fd">
      <div className="fd-page-head fd-head">
        <div>
          <h1>Clients</h1>
          <p>
            {tab === 'mine'
              ? 'Clients you have been assigned to.'
              : 'Client records across your firm workspace.'}
          </p>
        </div>
        {canManageFirm && tab === 'firm' && (
          <div className="fd-head-actions">
            <button className="fd-btn fd-btn-primary" onClick={() => setAddOpen(true)}>
              Add client
            </button>
          </div>
        )}
      </div>

      {(canManageFirm || preview) && (
        <div className="cl-tabs" role="tablist" aria-label="Client views">
          <button
            className={'cl-tab' + (tab === 'firm' ? ' active' : '')}
            role="tab"
            aria-selected={tab === 'firm'}
            onClick={() => setTab('firm')}
          >
            Firm&apos;s clients
          </button>
          <button
            className={'cl-tab' + (tab === 'mine' ? ' active' : '')}
            role="tab"
            aria-selected={tab === 'mine'}
            onClick={() => setTab('mine')}
          >
            My clients
          </button>
        </div>
      )}

      {tab === 'firm' && canManageFirm && (
        <div className="cl-toolbar">
          <input
            className="cl-search"
            placeholder="Search by name or email…"
            value={search}
            onChange={(e) => {
              setSearch(e.target.value);
              setPage(0);
            }}
            aria-label="Search clients"
          />
          <select
            className="cl-filter"
            value={status}
            onChange={(e) => {
              setStatus(e.target.value);
              setPage(0);
            }}
            aria-label="Filter by status"
          >
            <option value="">All statuses</option>
            <option value="ACTIVE">Active</option>
            <option value="INACTIVE">Inactive</option>
          </select>
          <select
            className="cl-filter"
            value={type}
            onChange={(e) => {
              setType(e.target.value as ClientType | '');
              setPage(0);
            }}
            aria-label="Filter by type"
          >
            <option value="">All types</option>
            {CLIENT_TYPES.map((t) => (
              <option key={t} value={t}>
                {clientTypeLabel(t)}
              </option>
            ))}
          </select>
          <label
            className="cl-filter"
            style={{ display: 'flex', gap: 6, alignItems: 'center', cursor: 'pointer' }}
          >
            <input
              type="checkbox"
              checked={archived}
              onChange={(e) => {
                setArchived(e.target.checked);
                setPage(0);
              }}
              style={{ margin: 0 }}
            />
            Archived
          </label>
        </div>
      )}

      {tab === 'firm' && (
        <>
          {firmClients.isError && !preview && (
            <ErrorNotice
              className="mb-4"
              title="Could not load clients"
              message={apiErrorDetail(firmClients.error)}
              code={apiStatusOf(firmClients.error)}
              correlationId={apiRefOf(firmClients.error)}
              onRetry={() => void firmClients.refetch()}
            />
          )}
          {preview || !firmClients.data ? (
            <div className="fd-listcard">
              <div className="fd-listcard-text">
                <h3>No clients {archived ? 'archived' : 'yet'}</h3>
                <p>
                  {archived
                    ? 'Archived clients will appear here.'
                    : 'Create your first client to start an engagement.'}
                </p>
              </div>
              {!archived && !preview && (
                <button className="fd-btn fd-btn-primary fd-listcard-btn" onClick={() => setAddOpen(true)}>
                  Add first client
                </button>
              )}
            </div>
          ) : (
            <div>
              <p className="fd-loading-note" role="status">
                {firmClients.data.pagination.totalElements} client
                {firmClients.data.pagination.totalElements === 1 ? '' : 's'}
                {archived ? ' (archived)' : ''}
              </p>
              {firmClients.data.clients.length === 0 ? (
                <div className="fd-listcard">
                  <div className="fd-listcard-text">
                    <h3>No matching clients</h3>
                    <p>Adjust your search or filters, or add a new client.</p>
                  </div>
                </div>
              ) : (
                firmClients.data.clients.map((c) => (
                  <div className="fd-listcard" key={c.id}>
                    <div className="fd-listcard-text">
                      <h3>
                        <Link to={`/clients/${c.id}`} style={{ color: 'inherit', textDecoration: 'none' }}>
                          {c.name}
                        </Link>
                        {' '}
                        <span className={`cl-pill ${c.status.toLowerCase()}`}>{c.status}</span>
                      </h3>
                      <p>
                        {clientTypeLabel(c.clientType)} · {c.emails.join(', ')}
                        {c.clientFileId ? ' · dedicated file ready' : ''} · created{' '}
                        {new Date(c.createdAt).toLocaleDateString('en-GB')}
                      </p>
                    </div>
                    <Link className="fd-btn fd-listcard-btn" to={`/clients/${c.id}`}>
                      Open
                    </Link>
                  </div>
                ))
              )}
              {firmClients.data.pagination.totalPages > 1 && (
                <div className="cl-pager">
                  <span>
                    Page {firmClients.data.pagination.page + 1} of {firmClients.data.pagination.totalPages}
                  </span>
                  <div className="cl-pager-btns">
                    <button
                      disabled={!firmClients.data.pagination.hasPrevious}
                      onClick={() => setPage((p) => Math.max(0, p - 1))}
                    >
                      Previous
                    </button>
                    <button
                      disabled={!firmClients.data.pagination.hasNext}
                      onClick={() => setPage((p) => p + 1)}
                    >
                      Next
                    </button>
                  </div>
                </div>
              )}
            </div>
          )}
        </>
      )}

      {tab === 'mine' && (
        <>
          {myClients.isError && !preview && (
            <ErrorNotice
              className="mb-4"
              title="Could not load your assigned clients"
              message={apiErrorDetail(myClients.error)}
              code={apiStatusOf(myClients.error)}
              correlationId={apiRefOf(myClients.error)}
              onRetry={() => void myClients.refetch()}
            />
          )}
          {preview || !myClients.data ? (
            <div className="fd-listcard">
              <div className="fd-listcard-text">
                <h3>No assigned clients yet</h3>
                <p>Your Firm Admin can assign you to a client from the client&apos;s detail page.</p>
              </div>
            </div>
          ) : myClients.data.length === 0 ? (
            <div className="fd-listcard">
              <div className="fd-listcard-text">
                <h3>No assigned clients yet</h3>
                <p>Your Firm Admin can assign you to a client from the client&apos;s detail page.</p>
              </div>
            </div>
          ) : (
            myClients.data.map((mc) => (
              <div className="cl-section-row" key={mc.clientId}>
                <div className="who">
                  <b>
                    <Link to={`/clients/${mc.clientId}`} style={{ color: 'inherit', textDecoration: 'none' }}>
                      {mc.name}
                    </Link>
                    {' '}
                    <span className={`cl-pill ${mc.status.toLowerCase()}`}>{mc.status}</span>
                  </b>
                  <p>Access via {mc.permission === 'work_group' ? 'work group' : 'direct assignment'}</p>
                </div>
                <Link className="fd-btn fd-listcard-btn" to={`/clients/${mc.clientId}`}>
                  Open
                </Link>
              </div>
            ))
          )}
        </>
      )}

      <AddClientModal
        open={addOpen}
        onClose={() => setAddOpen(false)}
        onAdded={() => {
          // "Client list refreshes after successful creation":
          void qc.invalidateQueries({ queryKey: ['clients'] });
          void qc.invalidateQueries({ queryKey: ['my-clients'] });
        }}
      />
    </div>
  );
}
