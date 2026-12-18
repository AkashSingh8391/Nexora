import FirmCreateNew from './FirmCreateNew';
import { useUploadBatch, uploadProblem } from '../files/useUploadBatch';
import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import { authClient } from '../../lib/api/authClient';
import { filesApi, type DocumentResponse, type InboxDocumentResponse } from '../../lib/api/files';
import { reviewApi } from '../../lib/api/review';
import { apiErrorDetail, apiStatusOf, apiRefOf } from '../../lib/api/error';
import { ErrorNotice, Modal } from '../../components/ui';
import { Art } from '../onboarding/Onboarding';
import { StaffHome } from './Workspace';
import { InboxTray } from './InboxTray';
import { docDisplayName } from '../files/components/shared';
import ConnectorsPrompt from '../connectors/ConnectorsPrompt';
import SelectFilesModal from './SelectFilesModal';
import DocumentPreviewWorkspace from '../files/DocumentPreviewWorkspace';
import './firm-dashboard.css';

/**
 * "Firm Workspace — Dashboard" (Figma 95:23) + the dashboard review-queue
 * dialogs (Figma 195:795/802/809). Preview mode mirrors the Figma sample
 * data; live mode shows the firm's real client files and capture review work.
 */
interface ClientFile {
  id: string;
  clientId: string;
  name: string;
  matterRef: string;
  createdAt: string;
}

export type DialogKind = 'queue' | 'signatures' | 'requests';

/** Figma sample rows (95:23 "Recent documents"). */
const SAMPLE_DOCS: string[][] = [
  ['VAT return Q3.pdf', 'Rivermill Trading', '18 Nov 2026'],
  ['Payroll summary.xlsx', 'Crestfield Ltd', '18 Nov 2026'],
  ['Year-end accounts.pdf', 'Maple Retail LLP', '17 Nov 2026'],
  ['Engagement letter.pdf', 'Brightview Ltd', '17 Nov 2026'],
];

const SAMPLE_COUNTS = ['1,248', '150', '8', '12'];

const METRICS = [
  { label: 'Documents', caption: 'Across your client files', icon: 'document.svg', opens: null as DialogKind | null },
  { label: 'Client', caption: 'Client folders in your workspace', icon: 'metric-folder.svg', opens: null },
  { label: 'Awaiting review', caption: 'Captured items to check', icon: 'clock.svg', opens: 'queue' as DialogKind },
  { label: 'Pending signatures', caption: 'Requests awaiting a signer', icon: 'check.svg', opens: 'signatures' as DialogKind },
];

/** The three Figma dialog frames (195:795 / 802 / 809), sample + zero-state copy. */
const DIALOGS: Record<DialogKind, { title: string; body: string; zero: string; action: string; href: string }> = {
  queue: {
    title: 'Review queue',
    body: '8 documents awaiting review. Review captured records in Smart Drive.',
    zero: 'No documents awaiting review.',
    action: 'Open review queue',
    href: '/staff/review-queue',
  },
  signatures: {
    title: 'Pending signatures',
    body: '12 requests awaiting a signature. Inspect the corresponding client records.',
    zero: 'No requests awaiting a signature.',
    action: 'Browse clients',
    href: '/files',
  },
  requests: {
    title: 'Client requests',
    body: '5 overdue checklist items. Inspect the relevant client profile.',
    zero: 'No overdue checklist items.',
    action: 'Browse clients',
    href: '/files',
  },
};

const ATTENTION: Record<DialogKind, { title: string; body: string; zero: string }> = {
  queue: { title: 'Review queue', body: '8 documents need a filing decision.', zero: 'Nothing pending in the review queue.' },
  signatures: { title: 'Signatures', body: '12 requests are awaiting a signer.', zero: 'No requests awaiting a signature.' },
  requests: { title: 'Client requests', body: '5 checklist items are overdue.', zero: 'No overdue checklist items.' },
};

export default function FirmDashboard({
  preview = false,
  openDialog: initialDialog = null,
}: {
  preview?: boolean;
  /** Dialog open on load (design previews of the 195:* frames). */
  openDialog?: DialogKind | null;
}) {
  const user = useAuthStore((s) => s.user);
  const can = useAuthStore((s) => s.hasPermission);
  // authClient returns the raw AxiosResponse (like the Workspace callers),
  // so unwrap `.data` to get the array.
  const files = useQuery({
    queryKey: ['client-files', user?.tenantId, user?.firmId, user?.id],
    enabled: !preview && can('user:manage'),
    queryFn: () => authClient.get<ClientFile[]>('/api/v1/client-files').then((r) => r.data),
  });
  const [dialog, setDialog] = useState<DialogKind | null>(initialDialog);
  const [documentPreview, setDocumentPreview] = useState<{
    cfId: string;
    doc: DocumentResponse;
    clientName: string;
  } | null>(null);
  // Upload confirmation ("N documents saved…") shown under the actions.
  const [stagedNote, setStagedNote] = useState<string | null>(null);
  // Same "Select files" upload modal the Smart Drive opens — one shared
  // upload surface across every page.
  const [createOpen, setCreateOpen] = useState(false);
  const [uploadOpen, setUploadOpen] = useState(false);
  const qc = useQueryClient();

  // ── Phase 1 · General Inbox Tray (PRD §6.7 Mode A) ─────────────────
  // The dashboard "Upload" persists into the firm's GENERAL INBOX TRAY —
  // no client file is selected. Each document lands as firm storage
  // (client_file_id NULL, upload_source 'inbox') and the capture pipeline
  // classifies + client-matches it later. Per-file progress + capture
  // status are driven into the shared modal's controlled steps.
  const [fileProgresses, setFileProgresses] = useState<number[]>([]);
  const [captureStatuses, setCaptureStatuses] = useState<(string | undefined)[]>([]);
  const [uploadPhase, setUploadPhase] = useState<'idle' | 'uploading' | 'success' | 'error'>('idle');
  const [uploadError, setUploadError] = useState<string | null>(null);
  const {prepare, dialog: uploadDialog} = useUploadBatch();
  const retryFilesRef = useRef<File[]>([]);
  const uploadState =
    uploadPhase === 'idle'
      ? undefined
      : {
          status: uploadPhase,
          progress:
            fileProgresses.length > 0
              ? fileProgresses.reduce((a, b) => a + b, 0) / fileProgresses.length
              : 0,
          error: uploadError ?? undefined,
          fileProgress: fileProgresses,
          captureStatuses,
        };

  // "Recent documents" = the latest documents across the firm's client
  // files (real backend data, refreshed after each upload). This is what
  // makes uploads reappear after a page refresh.
  const cfName = new Map((files.data || []).map((f) => [f.id, f.name]));
  const recentDocs = useQuery({
    queryKey: ['dashboard-recent-documents', user?.tenantId, user?.firmId],
    enabled: !preview && can('user:manage') && (files.data || []).length > 0,
    queryFn: async (): Promise<{
      rows: string[][];
      count: number;
      documents: Array<{ cfId: string; doc: DocumentResponse; clientName: string }>;
    }> => {
      const results = await Promise.all(
        (files.data || []).map((cf) => filesApi.documents(cf.id).catch(() => [] as DocumentResponse[])),
      );
      const flat = results.flat().filter((d) => !d.deletedAt);
      flat.sort((a, b) => new Date(b.uploadedAt).getTime() - new Date(a.uploadedAt).getTime());
      return {
        count: flat.length,
        documents: flat.slice(0, 8).map((doc) => ({
          cfId: doc.clientFileId,
          doc,
          clientName: cfName.get(doc.clientFileId) || 'Client file',
        })),
        rows: flat.slice(0, 8).map((d) => [
          docDisplayName(d.originalName),
          cfName.get(d.clientFileId) || 'Client file',
          new Date(d.uploadedAt).toLocaleDateString('en-GB'),
        ]),
      };
    },
  });

  // Firm uploads enter the General Inbox immediately. Until classification
  // creates a formal review item, keep them visible here as Processing so
  // the dashboard never hides an unfiled upload before staff approval.
  const reviewQueue = useQuery({
    queryKey: ['review-queue', 'firm-dashboard'],
    enabled: !preview && can('user:manage'),
    queryFn: () => reviewApi.list({ size: 500 }),
    refetchInterval: 5_000,
    retry: false,
  });
  const inboxDocuments = useQuery({
    queryKey: ['inbox-documents'],
    enabled: !preview && can('user:manage'),
    queryFn: () => filesApi.inboxDocuments(),
    refetchInterval: 5_000,
    retry: false,
  });

  useEffect(() => {
    if (!dialog) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setDialog(null);
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [dialog]);

  // Live mode without the firm-admin capability → the staff home view (same
  // rule as Smart Drive).
  if (!preview && !can('user:manage')) return <StaffHome />;

  // Preview keeps the Figma samples; live shows the real recent documents.
  const rows: string[][] = preview ? SAMPLE_DOCS : (recentDocs.data?.rows || []);

  // Card values: preview keeps the Figma samples; live uses real document
  // and client-file counts. Awaiting review reflects only the formal review queue.
  const documentsCount = !files.isSuccess
    ? files.isError
      ? '—'
      : '…'
    : files.data.length === 0
      ? '0'
      : recentDocs.isSuccess
        ? String(recentDocs.data.count)
        : recentDocs.isError
          ? '—'
          : '…';
  const openQueueItems = reviewQueue.data?.items ?? [];
  const openQueueIds = new Set(openQueueItems.map((item) => item.documentId));
  const inboxPreviewRows = (inboxDocuments.data ?? [])
    .filter((doc) => {
      const status = doc.matching?.reviewStatus;
      return status !== 'APPROVED' && status !== 'CORRECTED' && status !== 'REJECTED';
    })
    .map((doc) => ({
      documentId: doc.id,
      filename: docDisplayName(doc.originalName),
      clientName: doc.matching?.suggestedClientName ?? null,
      state: inboxReviewState(doc),
      href: doc.matching?.reviewStatus === 'PENDING' || doc.matching?.reviewStatus === 'IN_REVIEW'
        ? `/staff/review-queue/${doc.id}`
        : '/inbox',
      sortAt: doc.uploadedAt,
    }));
  const queuePreviewRows = openQueueItems.map((item) => ({
    documentId: item.documentId,
    filename: item.originalFilename || 'Untitled document',
    clientName: item.assignedClientName || item.suggestedClientName,
    state: item.status === 'IN_REVIEW' ? 'In review' : 'Needs review',
    href: `/staff/review-queue/${item.documentId}`,
    sortAt: item.enqueuedAt ?? item.updatedAt ?? '',
  }));
  const inboxRowsNotInQueue = inboxPreviewRows.filter((row) => !openQueueIds.has(row.documentId));
  const allReviewRows = [...queuePreviewRows, ...inboxRowsNotInQueue]
    .sort((a, b) => new Date(b.sortAt).getTime() - new Date(a.sortAt).getTime());
  const pendingReviewCount = reviewQueue.data?.total ?? null;
  const reviewRows = allReviewRows.slice(0, 6);
  const counts: string[] = preview
    ? SAMPLE_COUNTS
    : [
        documentsCount,
        files.isSuccess ? String(files.data.length) : files.isError ? '—' : '…',
        pendingReviewCount == null ? (reviewQueue.isError ? '—' : '…') : String(pendingReviewCount),
        '—',
      ];

  const attention = (k: DialogKind) =>
    preview ? ATTENTION[k].body : k === 'queue'
      ? pendingReviewCount == null ? 'Loading documents awaiting review…' : `${pendingReviewCount} documents are awaiting review.`
      : ATTENTION[k].zero;

  // Phase 1 · General Inbox Tray: persist each chosen file into the firm's
  // inbox (POST /api/v1/inbox/upload → Wasabi + files/file_versions rows
  // with client_file_id NULL + a capture registration). The documents enter
  // the capture pipeline here; client identification + filing happen later.
  // Per-file progress + capture status are surfaced through the shared
  // modal's controlled Uploading / Complete / Failed steps.
  const startInboxUpload = useMutation({
    retry: false,
    mutationFn: async (picked: File[]) => {
      retryFilesRef.current = picked;
      setUploadPhase('uploading');
      setUploadError(null);
      setFileProgresses(picked.map(() => 0));
      setCaptureStatuses([]);
      picked = await prepare(picked, null, null);
      const statuses: (string | undefined)[] = new Array(picked.length).fill(undefined);
      for (let i = 0; i < picked.length; i++) {
        try {
          const idx = i;
          const resp = await filesApi.uploadInbox(picked[idx], (frac) =>
            setFileProgresses((cur) => cur.map((v, j) => (j === idx ? frac : v))),
          );
          statuses[idx] = resp.captureStatus;
        } catch (e) {
          // Surface through the mutation's error handler (single place that
          // marks the batch failed) — the modal then shows its Failed step
          // with this message + Retry.
          retryFilesRef.current = picked.slice(i);
          throw new Error(uploadProblem(e));
        }
      }
      setCaptureStatuses(statuses);
      setFileProgresses(picked.map(() => 1));
      setUploadPhase('success');
    },
    onSuccess: (_data, picked) => {
      void qc.invalidateQueries({ queryKey: ['dashboard-recent-documents'] });
      void qc.invalidateQueries({ queryKey: ['client-files'] });
      // New inbox uploads land in the tray (OCR + classification pending) —
      // refresh the tray list + any open extraction panels.
      void qc.invalidateQueries({ queryKey: ['inbox-documents'] });
      void qc.invalidateQueries({ queryKey: ['inbox-extraction'] });
      setStagedNote(
        picked.length === 1
          ? `"${picked[0].name}" added to the General Inbox Tray.`
          : `${picked.length} documents added to the General Inbox Tray.`,
      );
    },
    onError: (e: unknown) => {
      setUploadError(e instanceof Error ? e.message : apiErrorDetail(e));
      setUploadPhase('error');
    },
  });

  /** Called by the shared "Select files" upload modal's "Ready to upload" step. */
  function onFilesSelected(picked: File[]) {
    if (preview) {
      // Design preview has no backend: keep the Figma sample rows.
      setStagedNote(`${picked.length} document${picked.length === 1 ? '' : 's'} selected in preview.`);
      return;
    }
    if (picked.length === 0 || startInboxUpload.isPending) return;
    setStagedNote(null);
    void startInboxUpload.mutate(picked);
    // The modal walks Uploading → Complete and closes on its own "Done".
  }

  function closeUpload() {
    setUploadOpen(false);
    if (!startInboxUpload.isPending && uploadPhase !== 'idle') {
      setUploadPhase('idle');
      setFileProgresses([]);
      setCaptureStatuses([]);
      setUploadError(null);
    }
  }

  return (
    <div className="fd">
      <div className="fd-head">
        <div>
          <h1>Firm dashboard</h1>
          <p>Your firm’s documents, requests and work awaiting review.</p>
        </div>
        <div className="fd-head-actions">
          <button type="button" className="fd-btn" onClick={() => setCreateOpen(true)}>Create new</button>
          <Modal open={createOpen} title="Create new" onClose={() => setCreateOpen(false)}>
            <FirmCreateNew preview={preview} compact />
          </Modal>
          <button
            type="button"
            className="fd-btn fd-btn-primary"
            disabled={startInboxUpload.isPending} onClick={() => setUploadOpen(true)}
            title="Choose documents to upload"
          >
            Upload
          </button>
        </div>
      </div>
      {/* §5.2: the persistent, non-blocking connect-a-source prompt —
          shown until at least one document source is connected, then gone. */}
      <ConnectorsPrompt preview={preview} />


      {stagedNote && (
        <p className="fd-upload-note" role="status">
          {stagedNote}
        </p>
      )}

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

      <div className="fd-metrics">
        {METRICS.map((m, i) =>
          m.opens ? (
            <button key={m.label} type="button" className="fd-metric fd-metric-link" onClick={() => setDialog(m.opens)}>
              <span>{m.label}</span>
              <i className="fd-metric-icon" aria-hidden="true">
                <Art name={m.icon} />
              </i>
              <strong>{counts[i]}</strong>
              <small>{m.caption}</small>
            </button>
          ) : (
            <article key={m.label} className="fd-metric">
              <span>{m.label}</span>
              <i className="fd-metric-icon" aria-hidden="true">
                <Art name={m.icon} />
              </i>
              <strong>{counts[i]}</strong>
              <small>{m.caption}</small>
            </article>
          ),
        )}
      </div>

      <div className="fd-columns">
        <section className="fd-panel fd-recent">
          <h2>Recent documents</h2>
          <div className="fd-table-head" aria-hidden="true">
            <span />
            <span>Document</span>
            <span>Client</span>
            <span>Updated</span>
          </div>
          {rows.length === 0 ? (
            <p className="fd-empty-line">{files.isFetching && !preview ? 'Loading client files…' : 'No documents yet.'}</p>
          ) : (
            rows.map((r, i) => (
              <div className="fd-table-row" key={r[0] + i}>
                <span className="fd-file-icon" aria-hidden="true">
                  <Art name="document.svg" />
                </span>
                {preview ? (
                  <b className="fd-dashboard-review-name">{r[0]}</b>
                ) : (
                  <button
                    type="button"
                    className="fd-dashboard-document-link fd-dashboard-review-name"
                    onClick={() => {
                      const item = recentDocs.data?.documents[i];
                      if (item) setDocumentPreview(item);
                    }}
                  >
                    {r[0]}
                  </button>
                )}
                <span className="fd-table-client">{r[1]}</span>
                <span>{r[2]}</span>
              </div>
            ))
          )}
        </section>

        <aside className="fd-panel fd-attention">
          <h2>Needs attention</h2>
          {(Object.keys(ATTENTION) as DialogKind[]).map((k) => (
            <button key={k} type="button" className="fd-attention-row" onClick={() => setDialog(k)}>
              <b>{ATTENTION[k].title}</b>
              <p>{attention(k)}</p>
            </button>
          ))}
          {!preview && (
            <Link className="fd-attention-link" to="/dashboard/activity">
              Account overview →
            </Link>
          )}
        </aside>
      </div>

      <section className="fd-panel fd-dashboard-review" aria-label="Review queue preview">
        <div className="fd-dashboard-review-head">
          <div>
            <h2>Review queue</h2>
            <p>Firm uploads stay here until processing and staff review are complete.</p>
          </div>
          <Link to="/staff/review-queue">Open review queue</Link>
        </div>
        {reviewQueue.isError || inboxDocuments.isError ? (
          <p className="fd-empty-line">Could not load review items. Open the review queue to retry.</p>
        ) : reviewRows.length === 0 ? (
          <p className="fd-empty-line">No documents awaiting processing or review.</p>
        ) : (
          <>
            <div className="fd-dashboard-review-columns" aria-hidden="true">
              <span>Document</span>
              <span>Client</span>
              <span className="fd-dashboard-review-col-status">Status</span>
            </div>
            <ul className="fd-dashboard-review-list">
              {reviewRows.map((row) => (
                <li key={row.documentId}>
                  <Link to={row.href}>
                    <span className="fd-dashboard-review-name" title={row.filename}>{row.filename}</span>
                    <span title={row.clientName || 'Client not confirmed'}>{row.clientName || 'Client not confirmed'}</span>
                    <span className="fd-dashboard-review-state">{row.state}</span>
                  </Link>
                </li>
              ))}
            </ul>
          </>
        )}
      </section>

      {dialog ? <FirmDialog kind={dialog} preview={preview} queueSummary={attention('queue')} onClose={() => setDialog(null)} /> : null}
      {documentPreview ? (
        <DocumentPreviewWorkspace
          cfId={documentPreview.cfId}
          doc={documentPreview.doc}
          clientName={documentPreview.clientName}
          folderPath={null}
          onClose={() => setDocumentPreview(null)}
        />
      ) : null}
      {uploadDialog}
      <SelectFilesModal
        open={uploadOpen}
        live={!preview}
        onClose={closeUpload}
        onFilesSelected={onFilesSelected}
        destination={
          preview ? undefined : (
            <div className="fd-inbox-dest">
              <span className="fd-inbox-dest-icon" aria-hidden="true">
                <svg width="18" height="18" viewBox="0 0 18 18">
                  <path
                    d="M2 9.5h4l1.5 2.5h3L12 9.5h4M3.5 4.5h11L16 9.5v3a2 2 0 01-2 2H4a2 2 0 01-2-2v-3l1.5-5z"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="1.6"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  />
                </svg>
              </span>
              <div>
                <b>General Inbox Tray</b>
                <p>No client file selected. Documents stay in General Inbox and appear in this dashboard review queue while processing or awaiting staff approval.</p>
              </div>
            </div>
          )
        }
        uploadState={preview ? undefined : uploadState}
        onRetry={
          preview
            ? undefined
            : () => {
                if (retryFilesRef.current.length > 0) void startInboxUpload.mutate(retryFilesRef.current);
              }
        }
        completeNote={
          preview
            ? undefined
            : 'Documents appear in the Firm Dashboard review queue while processing or awaiting staff approval, then move to the confirmed Client File.'
        }
      />
    </div>
  );
}

function inboxReviewState(doc: InboxDocumentResponse): string {
  const matching = doc.matching;
  if (!matching) return 'Processing';
  if (matching.reviewStatus === 'IN_REVIEW') return 'In review';
  if (matching.reviewStatus === 'PENDING') return 'Needs review';
  if (matching.confidenceDecision === 'PROCESSING_FAILED') return 'Processing failed';
  if (matching.confidenceDecision === 'AUTO_PROCESS' || matching.confidenceDecision === 'REVIEW_REQUIRED' ||
      matching.confidenceDecision === 'UNMATCHED' || matching.confidenceDecision === 'AMBIGUOUS') return 'Needs review';
  return 'Processing';
}

/* ── Shared page head + list-card layout (Inbox 237:680 / Reporting
   237:808): title 34 w700 #282337, sub 16 w400 #625d70, 1125-wide cards
   (white r12, stroke #e4e2eb, min-h 112) with 220px buttons. ─────────── */
function PageShell({
  title,
  sub,
  children,
}: {
  title: string;
  sub: string;
  children: React.ReactNode;
}) {
  return (
    <div className="fd">
      <div className="fd-page-head">
        <div>
          <h1>{title}</h1>
          <p>{sub}</p>
        </div>
      </div>
      {children}
    </div>
  );
}

function ListCard({
  title,
  body,
  action,
  href,
  primary = false,
}: {
  title: string;
  body: string;
  action: string;
  href: string;
  primary?: boolean;
}) {
  return (
    <div className="fd-listcard">
      <div className="fd-listcard-text">
        <h3>{title}</h3>
        <p>{body}</p>
      </div>
      <Link className={`fd-btn${primary ? ' fd-btn-primary' : ''} fd-listcard-btn`} to={href}>
        {action}
      </Link>
    </div>
  );
}

/** Figma 237:680 "Workspace · Inbox" — "Mailbox": the General Inbox Tray
 *  (live unfiled documents + OCR extracted-text panels, PRD §6.7 Mode A)
 *  above the two queue cards. Preview keeps the Figma sample copy. */
export function FirmInbox({ preview = false }: { preview?: boolean }) {
  const can = useAuthStore((s) => s.hasPermission);
  if (!preview && !can('client_file:read')) return <StaffHome />;
  return (
    <PageShell title="Mailbox" sub="Review incoming correspondence and client requests.">
      {!preview ? <InboxTray /> : null}
      <ListCard
        title="Review queue"
        body={preview ? '8 documents are waiting for a filing decision.' : 'No documents waiting for a filing decision.'}
        action="Open review queue"
        href="/staff/review-queue"
        primary
      />
      <ListCard
        title="Client requests"
        body={preview ? '5 overdue checklists need a follow-up.' : 'No overdue checklists need a follow-up.'}
        action="View requests"
        href="/files"
      />
    </PageShell>
  );
}

/** Figma 237:808 "Future scope · Workspace · Reporting": two report cards.
 *  Preview keeps the Figma sample copy; live uses zero-state. */
export function FirmReporting({ preview = false }: { preview?: boolean }) {
  const can = useAuthStore((s) => s.hasPermission);
  if (!preview && !can('user:manage')) return <StaffHome />;
  return (
    <PageShell title="Reporting" sub="Operational reports for your firm.">
      <ListCard
        title="Document review"
        body={preview ? 'See the items behind the dashboard review count.' : 'No items in the document review queue.'}
        action="View review queue"
        href="/dashboard"
        primary
      />
      <ListCard
        title="Outstanding signatures"
        body={preview ? 'Review documents awaiting a signer.' : 'No documents awaiting a signer.'}
        action="View signatures"
        href="/files"
      />
    </PageShell>
  );
}

/** Figma 195:795/802/809: an opaque #120e24 overlay with a 515×236 white
 *  card (r14, stroke #d9d4e5) — title 24 w700, body 14 w500, full-width
 *  #f0ebf8 action button and a 115px Close. */
function FirmDialog({ kind, preview, queueSummary, onClose }: {
  kind: DialogKind;
  preview: boolean;
  queueSummary: string;
  onClose: () => void;
}) {
  const d = DIALOGS[kind];
  return (
    <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget) onClose(); }}>
      <div className="fd-dialog" role="dialog" aria-modal="true" aria-label={d.title} onClick={(e) => e.stopPropagation()}>
        <h3>{d.title}</h3>
        <p>{preview ? d.body : kind === 'queue' ? queueSummary : d.zero}</p>
        <Link className="fd-dialog-btn fd-dialog-btn-full" to={d.href}>
          {d.action}
        </Link>
        <button type="button" className="fd-dialog-btn fd-dialog-btn-close" onClick={onClose}>
          Close
        </button>
      </div>
    </div>
  );
}
