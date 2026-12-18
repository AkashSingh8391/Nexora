/**
 * Sprint 4 → Sprint 6 — Staff · Review and filing (Figma section 671:676).
 *
 * Three frames, two routes (all rendered inside the existing staff shell —
 * the sidebar / topbar come from Workspace.tsx):
 *
 *  - 642:910  "Review Queue · Staff"        → /staff/quick-review
 *  - 648:675  "Correct classification"      → /staff/quick-review/:docId (type unset)
 *  - 666:675  "Review and file · Staff"     → /staff/quick-review/:docId (type set)
 *
 * Sprint 6: the frames run LIVE against the capture-service review facade
 * (`captureApi` — /api/v1/staff/review-queue/* + /documents/{id}/file +
 * corrections), which the dev proxy routes to capture-service (:8085).
 * The module store in reviewQueueData.ts is kept for the `preview` frames
 * (sample data, inert actions, zero backend calls).
 */

import { useState, type ReactNode } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useToast, ErrorNotice } from '../../components/ui';
import {
  captureApi,
  type DecisionPayload,
  type ReviewQueueItem,
} from '../../lib/api/capture';
import { apiErrorDetail } from '../../lib/api/error';
import { docDisplayName } from '../files/components/shared';
import {
  fileDocument,
  reviewTypeOptions,
  setDocumentType,
  useReviewQueue,
  type ReviewQueueItem as SampleItem,
} from './reviewQueueData';
import './review-queue.css';

/** The 17 document types the classification stage can emit (capture
 *  `DocumentType`) — a CORRECTED decision must use one of these (§5.6). */
const DOCUMENT_TYPES = [
  'PASSPORT', 'DRIVING_LICENCE', 'IDENTITY_CARD', 'SELF_CERTIFICATION', 'ENGAGEMENT_LETTER',
  'BANK_STATEMENT', 'INVOICE', 'PAYROLL', 'VAT_RETURN', 'TAX_COMPUTATION',
  'FILING_CONFIRMATION', 'SIGNED_APPROVAL', 'RECONCILIATION', 'TRIAL_BALANCE',
  'ADVISORY_LETTER', 'EMAIL_CORRESPONDENCE', 'FIRM_POLICY',
] as const;

function pct(v: number | null | undefined): string {
  if (v == null) return '—';
  return `${Math.round(v * 100)}%`;
}

/** The §5.5 "proposed client" context: a suggested (or assigned) client is a
 *  known one; neither is an unmatched capture. */
function clientLabel(item: ReviewQueueItem): string {
  if (item.assignedClientId) return 'Client assigned';
  if (item.suggestedClientId) return 'Client suggested';
  return 'Client unmatched';
}

function cleanReason(reason: string | null): string {
  if (!reason) return 'Review required';
  return reason.replace(/^REVIEW_REQUIRED:\s*/, '');
}

function humanize(type: string): string {
  return type.replace(/_/g, ' ').toLowerCase().replace(/\b\w/g, (c) => c.toUpperCase());
}

// ── 1. the queue list (642:910) ───────────────────────────────────────────

/** /staff/quick-review — Figma 642:910 "Review Queue · Staff". */
export function ReviewQueuePage({ preview = false }: { preview?: boolean }) {
  // Preview frames keep the Sprint-4 module-store behaviour (sample rows,
  // inert actions, zero backend calls).
  const sampleItems = useReviewQueue();

  // Live: the firm's open worklist (PENDING + IN_REVIEW), refetched every
  // 60s so a reviewer watching the queue sees new uncertain captures land.
  const queue = useQuery({
    queryKey: ['review-queue', 'pending'],
    queryFn: () => captureApi.pending(),
    enabled: !preview,
    refetchInterval: 60_000,
    retry: 1,
  });

  let card: ReactNode;
  if (preview) {
    card = <QueueCard rows={sampleItems.map(sampleRow)} />;
  } else if (queue.isError) {
    card = (
      <div className="rq-card">
        <ErrorNotice
          title="Could not load the review queue"
          message={apiErrorDetail(queue.error)}
          onRetry={() => void queue.refetch()}
        />
      </div>
    );
  } else if (queue.isLoading) {
    card = (
      <div className="rq-card">
        <p className="rq-list-title">Loading the review queue…</p>
      </div>
    );
  } else {
    card = <QueueCard rows={(queue.data ?? []).map(liveRow)} />;
  }

  return (
    <div className="rq-content">
      <p className="rq-breadcrumb">Smart Drive&nbsp;&nbsp;/&nbsp;&nbsp;Review queue</p>
      <h1 className="rq-title">Review queue</h1>
      <Link className="rq-btn-ghost" to="/staff/review-queue">Full review queue</Link>
      <p className="rq-subtitle">
        Documents awaiting a filing decision in your assigned Working papers folder.
      </p>
      {card}
      <div className="rq-actions">
        <Link to="/staff" className="rq-btn-ghost">
          Back to dashboard
        </Link>
      </div>
    </div>
  );
}

/** A queue row in list-card shape (live or sample, flattened to the four
 *  columns the Figma frame shows). */
interface QueueRow {
  id: string;
  fileName: string;
  client: string;
  confidence: string;
  reason: string;
}

function liveRow(r: ReviewQueueItem): QueueRow {
  return {
    id: r.documentId,
    fileName: docDisplayName(r.originalFilename) || 'Document',
    client: clientLabel(r),
    confidence: `Class ${pct(r.classificationConfidence)} · Match ${pct(r.clientMatchingConfidence)}`,
    reason: cleanReason(r.reviewReason),
  };
}

function sampleRow(r: SampleItem): QueueRow {
  return {
    id: r.id,
    fileName: r.fileName,
    client: r.client,
    confidence: r.confidence,
    reason: r.reason,
  };
}

function QueueCard({ rows }: { rows: QueueRow[] }) {
  return (
    <div className="rq-card">
      <p className="rq-list-title">{rows.length} documents awaiting review</p>
      {rows.length > 0 ? (
        <>
          <div className="rq-cols">
            <span className="rq-colhead">Document</span>
            <span className="rq-colhead">Client</span>
            <span className="rq-colhead">Confidence</span>
            <span className="rq-colhead">Review reason</span>
            <span className="rq-colhead" />
          </div>
          <div className="rq-row-wrap">
            {rows.map((item) => (
              <Link key={item.id} to={`/staff/quick-review/${item.id}`} className="rq-row">
                <span className="rq-row-name">{item.fileName}</span>
                <span className="rq-row-cell">{item.client}</span>
                <span className="rq-row-cell">{item.confidence}</span>
                <span className="rq-row-cell">{item.reason}</span>
                <span className="rq-row-view">View →</span>
              </Link>
            ))}
          </div>
        </>
      ) : (
        <div className="rq-empty">
          <p className="rq-empty-title">Queue is clear</p>
          <p className="rq-empty-sub">
            Every document has a filing decision. New uploads and connector captures land here when
            classification or client matching is uncertain.
          </p>
        </div>
      )}
    </div>
  );
}

// ── 2. the detail / decide / file frame (648:675 + 666:675) ────────────────

/** /staff/quick-review/:docId — the "Correct classification" (648:675) and
 *  "Review and file" (666:675) frames; which one shows depends on whether
 *  the item already has a confirmed document type. */
export function ReviewQueueDetailPage({ preview = false }: { preview?: boolean }) {
  const { docId } = useParams<{ docId: string }>();
  const sampleItem = useReviewQueue().find((i) => i.id === docId);
  if (preview) {
    return sampleItem ? <SampleDetailFrame item={sampleItem} /> : <NotFoundPanel />;
  }
  return <LiveDetailFrame docId={docId} />;
}

/** The live frame: queue detail + confidence snapshot, the §5.4–§5.6
 *  decision (approve / correct / reject) and the §12 filing trigger. */
function LiveDetailFrame({ docId }: { docId?: string }) {
  const navigate = useNavigate();
  const toast = useToast();
  const queryClient = useQueryClient();
  const [pendingType, setPendingType] = useState<string | null>(null);

  const detail = useQuery({
    queryKey: ['review-queue', 'quick-detail', docId],
    queryFn: () => captureApi.detail(docId ?? ''),
    enabled: !!docId,
  });

  const decide = useMutation({
    mutationFn: (body: DecisionPayload) => captureApi.decide(docId ?? '', body),
    onSettled: () => queryClient.invalidateQueries({ queryKey: ['review-queue'] }),
  });

  const file = useMutation({
    mutationFn: () => captureApi.file(docId ?? ''),
  });

  const filing = useQuery({
    queryKey: ['filing-location', docId],
    queryFn: () => captureApi.filingLocation(docId!),
    enabled: !!docId,
    retry: false,
  });

  if (!docId) return <NotFoundPanel />;

  if (detail.isError) {
    return (
      <div className="rq-content">
        <div className="rq-card rq-empty">
          <ErrorNotice
            title="Document not in the queue"
            message={apiErrorDetail(detail.error)}
            onRetry={() => void detail.refetch()}
          />
        </div>
        <div className="rq-actions">
          <Link to="/staff/quick-review" className="rq-btn-ghost">
            Back to queue
          </Link>
        </div>
      </div>
    );
  }

  if (detail.isLoading || !detail.data) {
    return (
      <div className="rq-content">
        <div className="rq-card">
          <p className="rq-list-title">Loading the review item…</p>
        </div>
      </div>
    );
  }

  const item = detail.data.item;
  const conf = detail.data.confidenceRecord;
  const decided = item.status === 'APPROVED' || item.status === 'CORRECTED' || item.status === 'REJECTED';
  const effectiveType = pendingType ?? item.assignedDocumentType ?? item.documentType;
  // Picking a type stages the correction locally (pendingType) and flips the
  // frame out of "choose a type" into the "Ready to file" transition — the
  // same switch the sample frame makes when its module store updates.
  const correctMode = !decided && !pendingType && !item.assignedDocumentType && !item.documentType;

  const pickType = (type: string) => {
    // The §5.6 correction is recorded on the DECISION call (a CORRECTED
    // decision carries the overridden type) — this just stages it locally
    // so the frame flips to "Ready to file", matching the Figma transition.
    setPendingType(type);
    toast.push('success', 'Classification updated', `${docDisplayName(item.originalFilename) || 'Document'} is now recorded as ${humanize(type)}.`);
  };

  const confirmFile = () => {
    const payload: DecisionPayload = pendingType
      ? { decision: 'CORRECTED', assignedDocumentType: pendingType }
      : { decision: 'APPROVED' };
    decide.mutate(payload, {
      onSuccess: (row) => {
        if (row.status !== 'APPROVED' && row.status !== 'CORRECTED') {
          toast.push('error', 'Decision rejected', `The item is now ${row.status}; it cannot be filed.`);
          return;
        }
        // §12: the explicit filing trigger (the auto-file switch may be off).
        file.mutate(undefined, {
          onSuccess: (out) => {
            if (out.status === 'FILIED') {
              toast.push(
                'success',
                'Document filed',
                `${docDisplayName(item.originalFilename) || 'Document'} was filed into ${out.finalFolderPath ?? 'its destination'}.`,
              );
              navigate('/staff/quick-review');
            } else {
              toast.push('error', 'Filing could not complete', out.reason ?? `status ${out.status}`);
            }
          },
          onError: (e) => toast.push('error', 'Filing could not be triggered', apiErrorDetail(e)),
        });
      },
      onError: (e) => {
        // §7: a 409 INVALID_REVIEW_STATE means the decision is already final
        // (someone else decided first) — surface it and re-load the row.
        toast.push('error', 'Decision failed', apiErrorDetail(e));
        void detail.refetch();
      },
    });
  };

  const filingLine =
    filing.data?.status === 'FILIED'
      ? `Filed into ${filing.data.finalFolderPath ?? 'its destination'}${filing.data.financialYear ? ` · ${filing.data.financialYear}` : ''}.`
      : filing.data
        ? `Filing ${filing.data.status.toLowerCase()}${filing.data.lastError ? ` (${filing.data.lastError})` : ''}.`
        : 'Filing is pending an explicit trigger.';

  return (
    <div className="rq-content">
      <p className="rq-breadcrumb">
        {correctMode
          ? `Smart Drive&nbsp;&nbsp;/&nbsp;&nbsp;Review queue&nbsp;&nbsp;/&nbsp;&nbsp;${clientLabel(item)}`
          : `My files&nbsp;&nbsp;/&nbsp;&nbsp;${clientLabel(item)}`}
      </p>
      <h1 className="rq-title">{correctMode ? 'Correct classification' : 'Review and file'}</h1>
      <p className="rq-subtitle">
        {correctMode
          ? 'Choose the document type that best describes this file.'
          : `Review the classification and filing location for ${docDisplayName(item.originalFilename) || 'the document'}.`}
      </p>

      {/* Uploaded document card */}
      <div className="rq-doc-card">
        <span className="rq-doc-chip">{item.originalFilename?.split('.').pop()?.toUpperCase() ?? 'DOC'}</span>
        <div style={{ minWidth: 0 }}>
          <p className="rq-doc-name">{docDisplayName(item.originalFilename) || 'Document'}</p>
          <p className="rq-doc-meta">
            {pct(conf?.classificationConfidence)}&nbsp;&nbsp;·&nbsp;&nbsp;{clientLabel(item)}
          </p>
        </div>
      </div>

      {/* Details card */}
      <div className="rq-details-card">
        <p className="rq-details-title">{correctMode ? 'Classification details' : 'Filing details'}</p>
        <div className="rq-fields">
          <div>
            <p className="rq-field-label">Document type</p>
            <p className="rq-field-value">{effectiveType ? humanize(effectiveType) : 'Select a type below'}</p>
          </div>
          <div>
            <p className="rq-field-label">Confidence</p>
            <p className="rq-field-value">
              Class {pct(conf?.classificationConfidence)} · Match {pct(conf?.clientMatchingConfidence)}
            </p>
          </div>
          <div>
            <p className="rq-field-label">Reason</p>
            <p className="rq-field-value">{cleanReason(item.reviewReason)}</p>
          </div>
        </div>

        <div className="rq-detail-footer">
          {decided ? (
            <>
              <p className="rq-ready">Decision recorded: {humanize(item.status)}</p>
              <p className="rq-footnote">
                {item.status === 'REJECTED' ? 'Rejected items never enter filing.' : filingLine}
              </p>
            </>
          ) : correctMode ? (
            <>
              <p className="rq-type-prompt">Choose a document type</p>
              <div className="rq-type-options">
                {DOCUMENT_TYPES.map((t) => (
                  <button
                    key={t}
                    type="button"
                    className="rq-type-btn"
                    onClick={() => pickType(t)}
                    disabled={decide.isPending}
                  >
                    {humanize(t)}
                  </button>
                ))}
              </div>
            </>
          ) : (
            <>
              <p className="rq-ready">Ready to file</p>
              <p className="rq-footnote">
                Folder access is granted through your Work Group assignment.
              </p>
            </>
          )}
        </div>
      </div>

      <div className="rq-actions">
        <Link to="/staff/quick-review" className="rq-btn-ghost">
          {correctMode ? 'Cancel · back to queue' : 'Back to queue'}
        </Link>
        {!correctMode && !decided && (
          <button
            type="button"
            className="rq-btn-ghost rq-btn-file"
            onClick={confirmFile}
            disabled={decide.isPending || file.isPending}
          >
            {file.isPending ? 'Filing…' : 'Confirm and file'}
          </button>
        )}
      </div>
    </div>
  );
}

/** The `preview`-mode detail frame: the module store's sample item, inert
 *  actions (the same convention as the other design-preview frames). */
function SampleDetailFrame({ item }: { item: SampleItem }) {
  const navigate = useNavigate();
  const toast = useToast();
  const correctMode = !item.docType;

  const pickType = (type: string) => {
    setDocumentType(item.id, type);
    toast.push('success', 'Classification updated', `${item.fileName} is now recorded as ${type}.`);
  };

  const confirmFile = () => {
    const filed = fileDocument(item.id);
    if (!filed) return;
    toast.push(
      'success',
      'Document filed',
      `${filed.fileName} was filed into ${filed.folder} for ${filed.client}.`,
    );
    navigate('/staff/quick-review');
  };

  return (
    <div className="rq-content">
      <p className="rq-breadcrumb">
        {correctMode
          ? `Smart Drive&nbsp;&nbsp;/&nbsp;&nbsp;Review queue&nbsp;&nbsp;/&nbsp;&nbsp;${item.client}`
          : `My files&nbsp;&nbsp;/&nbsp;&nbsp;${item.client}&nbsp;&nbsp;/&nbsp;&nbsp;${item.folder}`}
      </p>
      <h1 className="rq-title">{correctMode ? 'Correct classification' : 'Review and file'}</h1>
      <p className="rq-subtitle">
        {correctMode
          ? 'Choose the document type that best describes this file.'
          : `Review the classification and filing location for ${item.fileName}.`}
      </p>

      {/* Uploaded document card */}
      <div className="rq-doc-card">
        <span className="rq-doc-chip">{item.chip}</span>
        <div style={{ minWidth: 0 }}>
          <p className="rq-doc-name">{item.fileName}</p>
          <p className="rq-doc-meta">
            {item.format}&nbsp;&nbsp;·&nbsp;&nbsp;{item.client}
          </p>
        </div>
      </div>

      {/* Details card */}
      <div className="rq-details-card">
        <p className="rq-details-title">{correctMode ? 'Classification details' : 'Filing details'}</p>
        <div className="rq-fields">
          <div>
            <p className="rq-field-label">Document type</p>
            <p className="rq-field-value">{item.docType ?? 'Select a type below'}</p>
          </div>
          <div>
            <p className="rq-field-label">Client</p>
            <p className="rq-field-value">{item.client}</p>
          </div>
          <div>
            <p className="rq-field-label">Destination folder</p>
            <p className="rq-field-value">{item.folder}</p>
          </div>
        </div>

        <div className="rq-detail-footer">
          {correctMode ? (
            <>
              <p className="rq-type-prompt">Choose a document type</p>
              <div className="rq-type-options">
                {reviewTypeOptions.map((t) => (
                  <button key={t} type="button" className="rq-type-btn" onClick={() => pickType(t)}>
                    {t}
                  </button>
                ))}
              </div>
            </>
          ) : (
            <>
              <p className="rq-ready">Ready to file</p>
              <p className="rq-footnote">Folder access is granted through the Year-end accounts Work Group.</p>
            </>
          )}
        </div>
      </div>

      <div className="rq-actions">
        <Link to="/staff/quick-review" className="rq-btn-ghost">
          {correctMode ? 'Cancel · back to queue' : 'Back to queue'}
        </Link>
        {!correctMode && (
          <button type="button" className="rq-btn-ghost rq-btn-file" onClick={confirmFile}>
            Confirm and file
          </button>
        )}
      </div>
    </div>
  );
}

function NotFoundPanel() {
  return (
    <div className="rq-content">
      <div className="rq-card rq-empty">
        <p className="rq-empty-title">Document not in the queue</p>
        <p className="rq-empty-sub">It may already have been reviewed, or the link is out of date.</p>
      </div>
      <div className="rq-actions">
        <Link to="/staff/quick-review" className="rq-btn-ghost">
          Back to queue
        </Link>
      </div>
    </div>
  );
}
