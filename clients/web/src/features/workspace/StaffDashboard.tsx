/**
 * Sprint 2 — Staff Dashboard · Assigned Clients (Figma 71:13).
 *
 * This is the MAIN CONTENT ONLY — the sidebar and topbar are rendered by
 * Workspace.tsx (the existing shell). This component provides the three
 * cards: My clients, Recent documents, My assigned work.
 */

import { Link } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import { clientsApi } from '../../lib/api/clients';
import { filesApi, type DocumentResponse } from '../../lib/api/files';
import { apiErrorDetail } from '../../lib/api/error';
import { ErrorNotice } from '../../components/ui';
import { reviewApi } from '../../lib/api/review';
import { captureApi } from '../../lib/api/capture';
import { Art } from '../onboarding/Onboarding';
import { docDisplayName } from '../files/components/shared';
import './firm-dashboard.css';
import './staff-dashboard.css';

function fileMeta(name: string) {
  const ext = name.split('.').pop()?.toLowerCase();
  if (ext === 'xlsx' || ext === 'xls') return { type: 'xlsx' as const, label: 'Spreadsheet' };
  if (ext === 'docx' || ext === 'doc') return { type: 'doc' as const, label: 'Document' };
  if (ext === 'pdf') return { type: 'pdf' as const, label: 'PDF' };
  return { type: 'doc' as const, label: 'File' };
}

function fmtDate(iso: string) {
  return new Date(iso).toLocaleDateString('en-GB', { day: 'numeric', month: 'short' });
}

/** The capture channels (upload_source) → the dashboard's short labels. */
function captureSourceLabel(source: string): string {
  if (source === 'client_file_upload') return 'Client upload';
  if (source === 'connector_import') return 'Connector capture';
  return source.replace(/_/g, ' ');
}

const tasksTodo = [
  { title: 'Review bank reconciliation', client: 'Rivermill Trading', folder: 'Working papers', due: '20 November' },
  { title: 'Prepare year-end working paper', client: 'Rivermill Trading', folder: 'Working papers', due: '23 November' },
];
const tasksInProgress = [
  { title: 'Prepare year-end working paper', client: 'Rivermill Trading', folder: 'Working papers', due: '23 November' },
];

export default function StaffDashboard() {
  const user = useAuthStore((s) => s.user);
  const name = [user?.firstName, user?.lastName].filter(Boolean).join(' ') || user?.email?.split('@')[0] || '';
  // The open worklist count on the "Open review queue" CTA — a real number
  // from the capture-service facade (Phase 5), not the Sprint-4 mock.
  const reviewCount = useQuery({
    queryKey: ['review-queue', 'open-count'],
    queryFn: async () => (await reviewApi.list({ size: 1 })).total,
    retry: false,
  });

  // Recent captures are filtered by the caller?s grants.
  const captures = useQuery({
    queryKey: ['capture-log', 5],
    queryFn: () => captureApi.captureLog(5),
    retry: 1,
  });

  const myClients = useQuery({
    queryKey: ['my-clients', user?.tenantId, user?.firmId],
    queryFn: () => clientsApi.myClients(),
  });

  const clientFiles = useQuery({
    queryKey: ['client-files', user?.tenantId, user?.firmId],
    queryFn: () => filesApi.clientFiles(),
  });

  const recentDocs = useQuery({
    queryKey: ['staff-recent-documents', user?.tenantId, user?.firmId],
    enabled: (clientFiles.data || []).length > 0,
    queryFn: async (): Promise<
      Array<{ doc: DocumentResponse; clientName: string; clientFileId: string }>
    > => {
      const files = clientFiles.data || [];
      const names = new Map(files.map((f) => [f.id, f.name]));
      const results = await Promise.all(
        files.map((cf) => filesApi.documents(cf.id).catch(() => [] as DocumentResponse[])),
      );
      const flat = results.flat().filter((d) => !d.deletedAt);
      flat.sort((a, b) => new Date(b.uploadedAt).getTime() - new Date(a.uploadedAt).getTime());
      return flat.slice(0, 6).map((d) => ({
        doc: d,
        clientName: names.get(d.clientFileId) || 'Client file',
        clientFileId: d.clientFileId,
      }));
    },
  });

  const firstDocClient = recentDocs.data?.[0];

  return (
    <div className="sd-content">
      <div className="sd-main-row">
        <div>
          <h1 className="sd-main-title">Welcome back, {name}</h1>
          <p className="sd-main-subtitle">Your client files, recent documents and assigned work.</p>
        </div>
        <div className="sd-main-actions">
          <Link to="/staff/review-queue" className="sd-btn sd-btn-ghost sd-btn-review">
            Open review queue{reviewCount.data != null ? ` · ${reviewCount.data}` : ''}
          </Link>
        </div>
      </div>

      <div className="sd-cols">
        {/* LEFT */}
        <div className="sd-col-left">
          {/* My clients */}
          <div className="sd-card sd-card-clients">
            <div className="sd-card-head">
              <h2>My clients</h2>
              <span className="sd-pill sd-pill-lavender">
                {myClients.isLoading ? '…' : `${myClients.data?.length ?? 0} assigned`}
              </span>
            </div>
            <div className="sd-card-divider" />
            {myClients.isError ? (
              <div className="sd-card-error">
                <ErrorNotice
                  title="Could not load your clients"
                  message={apiErrorDetail(myClients.error)}
                  onRetry={() => void myClients.refetch()}
                />
              </div>
            ) : myClients.isLoading ? (
              <p className="sd-card-status">Loading your clients…</p>
            ) : myClients.data && myClients.data.length > 0 ? (
              myClients.data.map((c) => (
                <div key={c.clientId} className="sd-client-row">
                  <div className="sd-client-avatar">{c.name.split(' ').map(w => w[0]).join('').slice(0, 2).toUpperCase()}</div>
                  <div className="sd-client-info">
                    <Link className="sd-client-name" to={`/clients/${c.clientId}`}>{c.name}</Link>
                    <p className="sd-client-meta">
                      {c.permission === 'work_group' ? 'Work Group assignment' : 'Direct assignment'}
                    </p>
                  </div>
                </div>
              ))
            ) : (
              <p className="sd-card-status">No clients assigned yet. Your Firm Admin assigns you from a client&apos;s detail page.</p>
            )}
          </div>

          {/* Recent documents */}
          <div className="sd-card sd-card-docs">
            <div className="sd-card-head">
              <h2>Recent documents</h2>
              <p className="sd-card-breadcrumb">
                {firstDocClient ? `${firstDocClient.clientName} / Working papers` : ''}
              </p>
            </div>
            <div className="sd-card-divider" />
            {recentDocs.isError ? (
              <p className="sd-card-status">{apiErrorDetail(recentDocs.error)}</p>
            ) : !recentDocs.data || recentDocs.data.length === 0 ? (
              <p className="sd-card-status">
                {clientFiles.isLoading || myClients.isLoading ? 'Loading your documents…' : 'No documents yet in your client files.'}
              </p>
            ) : (
              <div className="sd-doc-list">
                {recentDocs.data.map(({ doc, clientFileId }) => {
                  const meta = fileMeta(docDisplayName(doc.originalName));
                  return (
                    <Link key={doc.id} to={`/files/${clientFileId}?document=${encodeURIComponent(doc.id)}`} className="sd-doc-row">
                      <span className="sd-doc-icon" aria-hidden="true">
                        <Art name="document.svg" />
                      </span>
                      <span className="sd-doc-name">{docDisplayName(doc.originalName)}</span>
                      <span className="sd-doc-type">{meta.label}</span>
                      <span className="sd-doc-date">{fmtDate(doc.uploadedAt)}</span>
                    </Link>
                  );
                })}
              </div>
            )}
          </div>
        </div>

        {/* RIGHT */}
        <aside className="sd-col-right">
          <div className="sd-card sd-card-tasks">
            <div className="sd-card-head">
              <h2>My assigned work</h2>
              <span className="sd-pill sd-pill-lavender">
                {tasksTodo.length + tasksInProgress.length} tasks
              </span>
            </div>
            <div className="sd-card-divider" />

            <div className="sd-task-section">
              <span className="sd-pill sd-pill-lavender sd-pill-sm">To do</span>
              {tasksTodo.map((t, i) => (
                <div key={`todo-${i}`} className="sd-task-block">
                  <p className="sd-task-title">{t.title}</p>
                  <p className="sd-task-meta">{t.client} · {t.folder}</p>
                  <p className="sd-task-due">Due {t.due}</p>
                  {i < tasksTodo.length - 1 && <div className="sd-card-divider sd-card-divider--inset" />}
                </div>
              ))}
            </div>

            <div className="sd-task-section">
              <span className="sd-pill sd-pill-green sd-pill-sm">In progress</span>
              {tasksInProgress.map((t, i) => (
                <div key={`ip-${i}`} className="sd-task-block">
                  <p className="sd-task-title">{t.title}</p>
                  <p className="sd-task-meta">{t.client} · {t.folder}</p>
                  <p className="sd-task-due">Due {t.due}</p>
                  {i < tasksInProgress.length - 1 && <div className="sd-card-divider sd-card-divider--inset" />}
                </div>
              ))}
            </div>
          </div>

          {/* Sprint 6 (F3.2): the capture-log highlights */}
          <div className="sd-card sd-card-captures">
            <div className="sd-card-head">
              <h2>Recent captures</h2>
              <Link to="/staff/search" className="sd-card-breadcrumb">
                View all
              </Link>
            </div>
            <div className="sd-card-divider" />
            {captures.isError ? (
              <p className="sd-card-status">{apiErrorDetail(captures.error)}</p>
            ) : !captures.data || captures.data.length === 0 ? (
              <p className="sd-card-status">
                {captures.isLoading ? 'Loading captures…' : 'No captures yet — documents land here as they are uploaded or connector-captured.'}
              </p>
            ) : (
              <div className="sd-doc-list">
                {captures.data.map((c) => (
                  <Link key={c.documentId} to="/staff/search" className="sd-doc-row">
                    <span className="sd-doc-name">{docDisplayName(c.originalName)}</span>
                    <span className="sd-doc-type">{captureSourceLabel(c.source)}</span>
                    <span className="sd-doc-date">{c.capturedAt ? fmtDate(c.capturedAt) : '—'}</span>
                  </Link>
                ))}
              </div>
            )}
          </div>
        </aside>
      </div>
    </div>
  );
}
