import { Link, useParams } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import { clientsApi, type MyClient } from '../../lib/api/clients';
import { filesApi, DOCUMENT_STATUSES, type DocumentResponse, type FolderResponse } from '../../lib/api/files';
import { apiErrorDetail, apiStatusOf, apiRefOf } from '../../lib/api/error';
import { ErrorNotice } from '../../components/ui';
import { Art } from '../onboarding/Onboarding';
import './firm-dashboard.css';
import './client-pages.css';

/**
 * The STAFF view of `/clients/:clientId` — "Client Details" in the staff
 * workflow (My Clients → Client Details → Client Files → Folders → Documents).
 *
 * File-scoped by design: staff lack `clients:read`, so the client record
 * (contacts, lifecycle, activity) is NOT fetched or shown — only what the
 * caller's object grants cover: the client's name/status (from
 * `/my-clients`), the dedicated client file, its folders, and document
 * counts/status. The admin `ClientDetail` page still serves every other
 * role on the same route (chosen in App.tsx).
 */
export default function StaffClientDetail() {
  const { clientId } = useParams<{ clientId: string }>();
  const user = useAuthStore((s) => s.user);
  const id = clientId ?? '';

  // Authorizes the caller + supplies the display name/status for the row:
  // a client that is not in the caller's own grant list renders the access
  // error, not a record fetch (which STAFF cannot perform).
  const myClients = useQuery({
    queryKey: ['my-clients', user?.tenantId, user?.firmId],
    queryFn: () => clientsApi.myClients(),
  });
  const mine: MyClient | undefined = myClients.data?.find((c) => c.clientId === id);

  const authorized = myClients.data?.some((c) => c.clientId === id) === true;

  // The client's dedicated file + its folders (client_file:read + object
  // grant on the backend; 403/404 when the caller has no grant). Fetched
  // only once /my-clients confirms this client is the caller's — an
  // unauthorized id never costs a request that is bound to be denied.
  const file = useQuery({
    queryKey: ['client-file', id],
    enabled: authorized,
    queryFn: () => clientsApi.dedicatedFile(id),
  });

  // Every document of the dedicated file (object-grant scoped), used for
  // the folder document counts + the document status summary.
  const cfId = file.data?.id;
  const docs = useQuery({
    queryKey: ['client-files', cfId, 'documents'],
    enabled: Boolean(cfId),
    queryFn: () => (cfId ? filesApi.documents(cfId) : Promise.resolve([] as DocumentResponse[])),
  });

  if (myClients.isError) {
    return (
      <Shell>
        <ErrorNotice
          title="Could not load your clients"
          message={apiErrorDetail(myClients.error)}
          code={apiStatusOf(myClients.error)}
          correlationId={apiRefOf(myClients.error)}
          onRetry={() => void myClients.refetch()}
        />
      </Shell>
    );
  }

  if (myClients.isLoading || !myClients.data) {
    return (
      <Shell>
        <p className="cl-detail-status">Loading your client access…</p>
      </Shell>
    );
  }

  if (!mine) {
    // Not among the caller's assigned clients (unknown id, revoked grant, or
    // a client id from another firm): the backend's /my-clients is the
    // source of truth, so refuse to fetch anything else for it.
    return (
      <Shell>
        <ErrorNotice
          title="You don't have access to this client"
          message="This client is not in your assigned clients. If you expected access, ask your Firm Admin to assign you."
        />
        <div style={{ marginTop: 16 }}>
          <Link className="fd-btn" to="/staff">
            ← Back to dashboard
          </Link>
        </div>
      </Shell>
    );
  }

  const folders: FolderResponse[] = file.data?.folders ?? [];
  const liveDocs = (docs.data || []).filter((d) => !d.deletedAt);
  const docCountByFolder = new Map<string, number>();
  for (const d of liveDocs) if (d.folderId) docCountByFolder.set(d.folderId, (docCountByFolder.get(d.folderId) ?? 0) + 1);
  const statusCounts = new Map<string, number>();
  for (const d of liveDocs) {
    const s = d.status ?? 'REQUESTED';
    statusCounts.set(s, (statusCounts.get(s) ?? 0) + 1);
  }

  return (
    <Shell>
      <div className="cl-detail-head">
        <div>
          <Link className="cl-back" to="/clients">
            ← My clients
          </Link>
          <div className="fd-head" style={{ marginBottom: 0 }}>
            <div>
              <h1 style={{ fontSize: 28 }}>
                {mine.name} <span className={`cl-pill ${mine.status.toLowerCase()}`}>{mine.status}</span>
              </h1>
              <p>
                Access via {mine.permission === 'work_group' ? 'work group' : 'direct assignment'} · documents you
                work on live in this client&apos;s file below.
              </p>
            </div>
          </div>
        </div>
      </div>

      {/* ── The client's dedicated file (client_file:read + object grant) ── */}
      <div className="cl-section">
        <h2>Client file</h2>
        {file.isError ? (
          <ErrorNotice
            title="Could not load the client file"
            message={apiErrorDetail(file.error)}
            code={apiStatusOf(file.error)}
            correlationId={apiRefOf(file.error)}
            onRetry={() => void file.refetch()}
          />
        ) : file.data ? (
          <>
            <div className="cl-section-row">
              <div className="who">
                <b>{file.data.name}</b>
                <p>
                  Reference {file.data.matterRef || '—'} · created{' '}
                  {new Date(file.data.createdAt).toLocaleDateString('en-GB')}
                  {folders.length > 0 ? ` · ${folders.length} folder${folders.length === 1 ? '' : 's'}` : ''}
                </p>
              </div>
              <Link className="fd-btn fd-listcard-btn" to={`/files/${file.data.id}`}>
                Open in Drive
              </Link>
            </div>
          </>
        ) : (
          <p className="cl-detail-status">Loading the client file…</p>
        )}
      </div>

      {/* ── Folders with document counts (object-grant scoped) ── */}
      {file.data && (
        <div className="cl-section">
          <h2>Folders</h2>
          {docs.isError ? (
            <ErrorNotice
              title="Could not load documents"
              message={apiErrorDetail(docs.error)}
              onRetry={() => void docs.refetch()}
            />
          ) : !docs.data ? (
            <p className="cl-detail-status">Loading documents…</p>
          ) : folders.length === 0 ? (
            <p className="cl-detail-status">No folders in this client file yet.</p>
          ) : (
            <div>
              {folders.map((f) => (
                <div className="cl-section-row" key={f.id}>
                  <div className="who">
                    <b>
                      <Art name="folder.svg" /> {f.name}
                    </b>
                    <p>{f.path} · {docCountByFolder.get(f.id) ?? 0} document{(docCountByFolder.get(f.id) ?? 0) === 1 ? '' : 's'}</p>
                  </div>
                  <Link className="fd-btn fd-listcard-btn" to={`/files/${cfId}/folders/${f.id}`}>
                    Open folder
                  </Link>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {/* ── Document status summary ── */}
      {file.data && docs.data && (
        <div className="cl-section">
          <h2>Documents</h2>
          <p className="cl-detail-status">
            {liveDocs.length} document{liveDocs.length === 1 ? '' : 's'} in this client file.
          </p>
          <div className="fd-sd-status-strip" role="list" aria-label="Document status">
            {DOCUMENT_STATUSES.map((s) =>
              statusCounts.get(s) ? (
                <span key={s} role="listitem" className="cl-status-chip">
                  {statusLabel(s)} · {statusCounts.get(s)}
                </span>
              ) : null,
            )}
          </div>
          <Link className="fd-btn fd-listcard-btn" to={`/files/${cfId}`}>
            Manage documents in this file
          </Link>
        </div>
      )}
    </Shell>
  );
}

function statusLabel(s: string): string {
  switch (s) {
    case 'REQUESTED':
      return 'Requested';
    case 'RECEIVED':
      return 'Received';
    case 'SIGNED':
      return 'Signed';
    case 'LOCKED':
      return 'Locked';
    case 'PAID':
      return 'Paid';
    case 'ARCHIVED':
      return 'Archived';
    default:
      return s;
  }
}

function Shell({ children }: { children: React.ReactNode }) {
  return (
    <div className="fd">
      {children}
    </div>
  );
}
