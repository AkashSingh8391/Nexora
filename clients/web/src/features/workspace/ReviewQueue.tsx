/**
 * Phase 5 — Staff · Review queue, wired to the real capture-service facade
 * (`/api/v1/staff/review-queue…` — see `src/lib/api/review.ts`).
 *
 *  - /staff/review-queue        → ReviewQueuePage      (paged, filterable worklist)
 *  - /staff/review-queue/:docId → ReviewQueueDetailPage (sections A–H + actions)
 *
 * The Sprint-4 session mock (`reviewQueueData.ts`) is gone: the list,
 * detail, filters, pagination, preview, and the review actions all run on
 * database-backed data. The backend resolves the acting tenant/firm from the
 * verified JWT and the client names it returns are already firm-scoped —
 * this page never trusts or sends an id it did not receive from the API.
 */

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import { useToast, Badge, Button, Input } from '../../components/ui';
import {
  reviewApi,
  previewKindOf,
  parseJson,
  categoryLabel,
  docTypeLabel,
  statusLabel,
  REVIEW_CATEGORIES,
  REVIEW_DOC_TYPES,
  REVIEW_STATUSES,
  REVIEW_REASON_TAGS,
  reviewTypesForCategory,
  REVIEW_TYPE_CATEGORY,
  type ReviewQueueItem,
  type ReviewClassification,
  type ReviewDetailResponse,
  type ReviewDocumentInfo,
  type ReviewHistoryResponse,
  type ReviewMetadata,
  type ReviewOcrText,
  type BulkAssignResponse,
  type BulkAssignResult,
} from '../../lib/api/review';
import { apiErrorDetail } from '../../lib/api/error';
import {
  MetadataCorrectionPanel,
  CorrectionsHistoryPanel,
  ClientAssignmentPanel,
  FilingStatusPanel,
} from './ReviewCorrection';
import { docDisplayName } from '../files/components/shared';
import './review-queue.css';

// ── shared helpers ───────────────────────────────────────────────────────────

function fmtDate(iso: string | null | undefined): string {
  if (!iso) return '—';
  return new Date(iso).toLocaleDateString('en-GB', { day: '2-digit', month: 'short', year: 'numeric' });
}

function pct(v: number | null | undefined): string {
  if (v == null) return '—';
  return `${Math.round(v * 100)}%`;
}

/** The item's client label: assigned (after a correction) wins over the
 *  pipeline's suggestion; the backend already resolved the display name. */
function clientLabel(item: ReviewQueueItem, names: Record<string, string>): string {
  const id = item.assignedClientId ?? item.suggestedClientId;
  if (!id) return '—';
  const name = item.assignedClientId ? item.assignedClientName : item.suggestedClientName;
  return name ?? names[id] ?? id;
}

function ConfidenceCell({ item }: { item: ReviewQueueItem }) {
  return (
    <span className="rq-confcell" title="Classification confidence · Client-matching confidence">
      <span className="rq-confval" title="Classification confidence">
        {pct(item.classificationConfidence)}
      </span>
      <span className="rq-confval rq-confval-match" title="Client-matching confidence">
        {pct(item.clientMatchingConfidence)}
      </span>
    </span>
  );
}

// ═══════════════════════════════════════════════════════════════════════════
//  LIST — the paged, filterable worklist (Figma 642:910, now real data)
// ═══════════════════════════════════════════════════════════════════════════

const PAGE_SIZE = 20;
const CONFIDENCE_CHOICES = [
  { value: '', label: 'Any confidence' },
  { value: '0.5', label: '50% and above' },
  { value: '0.6', label: '60% and above' },
  { value: '0.7', label: '70% and above' },
  { value: '0.8', label: '80% and above' },
  { value: '0.9', label: '90% and above' },
];

export function ReviewQueuePage() {
  const [search, setSearch] = useState('');
  const [status, setStatus] = useState(''); // '' = the open worklist (PENDING + IN_REVIEW)
  const [category, setCategory] = useState('');
  const [docType, setDocType] = useState('');
  const [client, setClient] = useState('');
  const [reason, setReason] = useState('');
  const [minConfidence, setMinConfidence] = useState('');
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [page, setPage] = useState(0);

  const filters = useMemo(
    () => ({
      statuses: status ? [status as ReviewQueueItem['status']] : undefined,
      search: search || undefined,
      category: category || undefined,
      docType: docType || undefined,
      client: client || undefined,
      reason: reason || undefined,
      minConfidence: minConfidence ? Number(minConfidence) : undefined,
      // the date pickers are local days → UTC instants (from = day start,
      // to = day end) so "29 Dec" means the whole day:
      from: from ? new Date(`${from}T00:00:00Z`).toISOString() : undefined,
      to: to ? new Date(`${to}T23:59:59Z`).toISOString() : undefined,
      page,
      size: PAGE_SIZE,
    }),
    [status, search, category, docType, client, reason, minConfidence, from, to, page],
  );

  // Every filter change starts the worklist over at page 1.
  const filterKey = JSON.stringify({ ...filters, page: undefined });
  const lastKey = useRef(filterKey);
  useEffect(() => {
    if (lastKey.current !== filterKey) {
      lastKey.current = filterKey;
      setPage(0);
    }
  }, [filterKey]);

  const list = useQuery({
    queryKey: ['review-queue', filters],
    queryFn: () => reviewApi.list(filters),
    retry: false,
  });

  /** The "Client" filter + row labels come from the firm's live client map —
   *  one read, used before the first list response arrives. */
  const clients = useQuery({
    queryKey: ['review-queue-clients'],
    queryFn: () => reviewApi.clients(),
    retry: false,
  });
  const clientNames = clients.data ?? {};
  const clientOptions = Object.entries(clientNames).sort((a, b) => a[1].localeCompare(b[1]));

  const items: ReviewQueueItem[] = list.data?.items ?? [];
  const total = list.data?.total ?? 0;
  const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));

  // ── H4 bulk assignment: multi-select on the open worklist + one batch call ─
  /** Open items only (PENDING / IN_REVIEW) are selectable; decided items
   *  are final and a bulk call refuses them (409) — the UI keeps them out. */
  const selectableIds = useMemo(
    () => new Set(items.filter((i) => i.status === 'PENDING' || i.status === 'IN_REVIEW').map((i) => i.id)),
    [items],
  );
  const [selected, setSelected] = useState<ReadonlySet<string>>(new Set());
  const [bulkClient, setBulkClient] = useState('');
  const [bulkCategory, setBulkCategory] = useState('');
  const [bulkNotes, setBulkNotes] = useState('');
  /** The last bulk call's per-document report (successes + failures, §4). */
  const [bulkReport, setBulkReport] = useState<{ succeeded: number; failed: number; results: BulkAssignResult[] } | null>(null);

  const toggle = useCallback((id: string) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  }, []);

  const qc = useQueryClient();
  const toast = useToast();
  const bulkMut = useMutation({
    mutationFn: () => {
      const selectedItems = items.filter((i) => selected.has(i.id));
      return reviewApi.bulkAssign({
        items: selectedItems.map((i) => ({
          documentId: i.documentId,
          assignedClientId: bulkClient || null,
          assignedCategory: bulkCategory || null,
        })),
        notes: bulkNotes || null,
      });
    },
    onSuccess: (res: BulkAssignResponse) => {
      setBulkReport({ succeeded: res.succeeded, failed: res.failed, results: res.results });
      // The applied items are no longer open — drop them, keep only the
      // failures selected (row id, matching the checkboxes) so they can be
      // re-submitted with a corrected client / category.
      const failedDocIds = new Set(res.results.filter((r) => !r.success).map((r) => r.documentId));
      setSelected(new Set(items.filter((i) => failedDocIds.has(i.documentId)).map((i) => i.id)));
      setBulkClient('');
      setBulkCategory('');
      setBulkNotes('');
      void qc.invalidateQueries({ queryKey: ['review-queue'] });
      toast.push('success', `Bulk assignment: ${res.succeeded} of ${res.total} applied`,
        res.failed > 0 ? `${res.failed} failed — see the report below the queue.` : 'Every selected document was assigned.');
    },
    onError: (e: unknown) => toast.push('error', 'Bulk assignment failed', apiErrorDetail(e)),
  });

  const resetFilters = useCallback(() => {
    setSearch('');
    setStatus('');
    setCategory('');
    setDocType('');
    setClient('');
    setReason('');
    setMinConfidence('');
    setFrom('');
    setTo('');
    setPage(0);
  }, []);

  return (
    <div className="rq-content">
      <p className="rq-breadcrumb">Smart Drive&nbsp;&nbsp;/&nbsp;&nbsp;Review queue</p>
      <h1 className="rq-title">Review queue</h1>
      <Link className="rq-btn-ghost" to="/staff/quick-review">Quick review</Link>
      <p className="rq-subtitle">Documents the capture pipeline flagged for a filing decision.</p>

      <div className="rq-card">
        {/* ── filters: Status · Category · Doc type · Client · Confidence · Date · Reason + search ── */}
        <div className="rq-filterbar" role="search">
          <Input
            className="rq-filter-search"
            placeholder="Search by document name or type…"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            aria-label="Search the review queue"
          />
          <label className="rq-filter">
            <span>Status</span>
            <select value={status} onChange={(e) => setStatus(e.target.value)} aria-label="Filter by status">
              <option value="">Open (pending + in review)</option>
              {REVIEW_STATUSES.map((s) => (
                <option key={s} value={s}>
                  {statusLabel(s)}
                </option>
              ))}
            </select>
          </label>
          <label className="rq-filter">
            <span>Category</span>
            <select value={category} onChange={(e) => setCategory(e.target.value)} aria-label="Filter by category">
              <option value="">All categories</option>
              {REVIEW_CATEGORIES.map((c) => (
                <option key={c} value={c}>
                  {categoryLabel(c)}
                </option>
              ))}
            </select>
          </label>
          <label className="rq-filter">
            <span>Document type</span>
            <select value={docType} onChange={(e) => setDocType(e.target.value)} aria-label="Filter by document type">
              <option value="">All types</option>
              {REVIEW_DOC_TYPES.map((t) => (
                <option key={t} value={t}>
                  {docTypeLabel(t)}
                </option>
              ))}
            </select>
          </label>
          <label className="rq-filter">
            <span>Client</span>
            <select value={client} onChange={(e) => setClient(e.target.value)} aria-label="Filter by client">
              <option value="">All clients</option>
              {clientOptions.map(([id, name]) => (
                <option key={id} value={id}>
                  {name}
                </option>
              ))}
            </select>
          </label>
          <label className="rq-filter">
            <span>Confidence</span>
            <select
              value={minConfidence}
              onChange={(e) => setMinConfidence(e.target.value)}
              aria-label="Filter by minimum confidence"
            >
              {CONFIDENCE_CHOICES.map((c) => (
                <option key={c.value} value={c.value}>
                  {c.label}
                </option>
              ))}
            </select>
          </label>
          <label className="rq-filter">
            <span>From</span>
            <input type="date" value={from} onChange={(e) => setFrom(e.target.value)} aria-label="Enqueued from date" />
          </label>
          <label className="rq-filter">
            <span>To</span>
            <input type="date" value={to} onChange={(e) => setTo(e.target.value)} aria-label="Enqueued to date" />
          </label>
          <label className="rq-filter">
            <span>Review reason</span>
            <select value={reason} onChange={(e) => setReason(e.target.value)} aria-label="Filter by review reason">
              <option value="">Any reason</option>
              {REVIEW_REASON_TAGS.map((t) => (
                <option key={t} value={t}>
                  {t.replace(/_/g, ' ')}
                </option>
              ))}
            </select>
          </label>
        </div>

        {list.isError ? (
          <div className="rq-list-error">
            <p>{apiErrorDetail(list.error)}</p>
            <Button variant="secondary" size="sm" onClick={() => void list.refetch()}>
              Retry
            </Button>
          </div>
        ) : list.isLoading ? (
          <p className="rq-list-loading">Loading the queue…</p>
        ) : total === 0 ? (
          <div className="rq-empty">
            <p className="rq-empty-title">Queue is clear</p>
            <p className="rq-empty-sub">No documents match the current filters. New uploads flagged for review will appear here.</p>
            {(status || category || docType || client || reason || minConfidence || from || to || search) && (
              <Button variant="ghost" size="sm" onClick={resetFilters}>
                Clear filters
              </Button>
            )}
          </div>
        ) : (
          <>
            <p className="rq-list-title">
              {total} document{total === 1 ? '' : 's'} awaiting review
            </p>
            {/* H4: bulk-assignment bar — the selection targets the OPEN rows
                of the current page; client / category apply to every one. */}
            <div className="rq-bulkbar">
              <div className="rq-bulkbar-pickers">
                <label className="rq-filter">
                  <span>Assign client</span>
                  <select value={bulkClient} onChange={(e) => setBulkClient(e.target.value)} aria-label="Bulk-assign a client">
                    <option value="">No client change</option>
                    {clientOptions.map(([id, name]) => (
                      <option key={id} value={id}>
                        {name}
                      </option>
                    ))}
                  </select>
                </label>
                <label className="rq-filter">
                  <span>Assign category</span>
                  <select value={bulkCategory} onChange={(e) => setBulkCategory(e.target.value)} aria-label="Bulk-assign a category">
                    <option value="">No category change</option>
                    {REVIEW_CATEGORIES.map((c) => (
                      <option key={c} value={c}>
                        {categoryLabel(c)}
                      </option>
                    ))}
                  </select>
                </label>
                <label className="rq-filter">
                  <span>Notes</span>
                  <input
                    value={bulkNotes}
                    onChange={(e) => setBulkNotes(e.target.value)}
                    placeholder="Reason for the bulk assignment"
                    aria-label="Bulk-assignment notes"
                  />
                </label>
              </div>
              <div className="rq-bulkbar-actions">
                <span className="rq-bulkbar-count">{selected.size} selected</span>
                <Button
                  size="sm"
                  disabled={
                    bulkMut.isPending ||
                    selected.size === 0 ||
                    (!bulkClient && !bulkCategory)
                  }
                  onClick={() => void bulkMut.mutateAsync()}
                >
                  {bulkMut.isPending ? 'Assigning…' : `Assign ${selected.size || 'n'} document${selected.size === 1 ? '' : 's'}`}
                </Button>
                {(selected.size > 0 || bulkReport) && (
                  <Button variant="ghost" size="sm" onClick={() => { setSelected(new Set()); setBulkReport(null); }}>
                    Clear
                  </Button>
                )}
              </div>
            </div>

            {/* The per-document report of the last bulk call (§4 "display
                success/failure in frontend"): failures carry the backend's
                reason and stay selected for a corrected re-submission. */}
            {bulkReport && (
              <div className={`rq-bulkreport ${bulkReport.failed === 0 ? 'rq-bulkreport-ok' : ''}`}>
                <p>
                  Last bulk assignment: <strong>{bulkReport.succeeded}</strong> succeeded,{' '}
                  <strong>{bulkReport.failed}</strong> failed
                  {bulkReport.failed === 0 && ' — all documents were assigned and closed.'}
                </p>
                {bulkReport.failed > 0 && (
                  <ul className="rq-bulkreport-list">
                    {bulkReport.results.filter((r) => !r.success).map((r) => (
                      <li key={r.documentId}>
                        {docDisplayName(items.find((i) => i.documentId === r.documentId)?.originalFilename) || r.documentId}: {r.error}
                      </li>
                    ))}
                  </ul>
                )}
              </div>
            )}

            <div className="rq-table-scroll">
              <div className="rq-cols rq-cols-wide">
                <span className="rq-colhead">Document</span>
                <span className="rq-colhead">Client</span>
                <span className="rq-colhead">Category</span>
                <span className="rq-colhead">Doc type</span>
                <span className="rq-colhead">Confidence</span>
                <span className="rq-colhead">Review reason</span>
                <span className="rq-colhead">Uploaded</span>
                <span className="rq-colhead">Status</span>
                <span className="rq-colhead" />
              </div>
              <div className="rq-row-wrap">
                {items.map((item) => {
                  const open = selectableIds.has(item.id);
                  return (
                    <div key={item.id} className="rq-rowcard">
                      <input
                        type="checkbox"
                        className="rq-row-check"
                        checked={selected.has(item.id)}
                        disabled={!open || bulkMut.isPending}
                        onChange={() => toggle(item.id)}
                        aria-label={`Select ${docDisplayName(item.originalFilename) || item.documentId} for bulk assignment`}
                      />
                      <Link to={`/staff/review-queue/${item.documentId}`} className="rq-row rq-row-wide">
                        <span className="rq-row-name">{docDisplayName(item.originalFilename) || item.documentId}</span>
                        <span className="rq-row-cell">{clientLabel(item, clientNames)}</span>
                        <span className="rq-row-cell">{item.category ? categoryLabel(item.category) : '—'}</span>
                        <span className="rq-row-cell">{item.documentType ? docTypeLabel(item.documentType) : '—'}</span>
                        <span className="rq-row-cell">
                          <ConfidenceCell item={item} />
                        </span>
                        <span className="rq-row-cell rq-row-reason" title={item.reviewReason ?? undefined}>
                          {item.reviewReason ?? '—'}
                        </span>
                        <span className="rq-row-cell">{fmtDate(item.enqueuedAt)}</span>
                        <span className="rq-row-cell">
                          <Badge tone={item.status === 'PENDING' ? 'warning' : item.status === 'IN_REVIEW' ? 'info' : 'default'}>
                            {statusLabel(item.status)}
                          </Badge>
                        </span>
                        <span className="rq-row-view">View →</span>
                      </Link>
                    </div>
                  );
                })}
              </div>
            </div>

            {totalPages > 1 && (
              <div className="rq-pager">
                <button
                  type="button"
                  className="rq-pager-btn"
                  disabled={page === 0}
                  onClick={() => setPage((p) => p - 1)}
                >
                  Previous
                </button>
                <span className="rq-pager-meta">
                  Page {page + 1} of {totalPages} · {total} document{total === 1 ? '' : 's'}
                </span>
                <button
                  type="button"
                  className="rq-pager-btn"
                  disabled={page >= totalPages - 1}
                  onClick={() => setPage((p) => p + 1)}
                >
                  Next
                </button>
              </div>
            )}
          </>
        )}
      </div>

      <div className="rq-actions">
        <Link to="/staff" className="rq-btn-ghost">
          Back to dashboard
        </Link>
      </div>
    </div>
  );
}

// ═══════════════════════════════════════════════════════════════════════════
//  DETAIL — one document, sections A–H + the review actions
// ═══════════════════════════════════════════════════════════════════════════

export function ReviewQueueDetailPage() {
  const { docId } = useParams<{ docId: string }>();
  const navigate = useNavigate();
  const toast = useToast();
  const qc = useQueryClient();
  const canWrite = useAuthStore((s) => s.hasPermission('client_file:write') || s.hasPermission('clients:write'));

  // ── the parallel per-document reads (all gate on the item's existence) ──
  const detail = useQuery({
    queryKey: ['review-queue-detail', docId],
    queryFn: () => reviewApi.detail(docId!),
    enabled: !!docId,
    retry: false,
  });

  const docInfo = useQuery({
    queryKey: ['review-queue-document', docId],
    queryFn: () => reviewApi.document(docId!),
    enabled: !!docId,
    retry: false,
  });
  const ocr = useQuery({
    queryKey: ['review-queue-ocr', docId],
    queryFn: () => reviewApi.ocrText(docId!),
    enabled: !!docId,
    retry: false,
  });
  const metadata = useQuery({
    queryKey: ['review-queue-metadata', docId],
    queryFn: () => reviewApi.metadata(docId!),
    enabled: !!docId,
    retry: false,
  });
  const classification = useQuery({
    queryKey: ['review-queue-classification', docId],
    queryFn: () => reviewApi.classification(docId!),
    enabled: !!docId,
    retry: false,
  });
  const history = useQuery({
    queryKey: ['review-queue-history', docId],
    queryFn: () => reviewApi.history(docId!),
    enabled: !!docId,
    retry: false,
  });
  const corrections = useQuery({
    queryKey: ['review-queue-corrections', docId],
    queryFn: () => reviewApi.corrections(docId!),
    enabled: !!docId,
    retry: false,
  });
  const firmClients = useQuery({
    queryKey: ['review-queue-clients'],
    queryFn: () => reviewApi.clients(),
    retry: false,
  });

  /** Any 404 on the item itself → the document isn't in this firm's queue.
   *  The per-panel queries keep their own error lines; the ITEM one is
   *  fatal (nothing else is addressable without it). */
  const notFound = (detail.error ?? null) !== null;

  // ── actions (§6) ───────────────────────────────────────────────────────
  function refetchAll() {
    void qc.invalidateQueries({ queryKey: ['review-queue'] });
    void qc.invalidateQueries({ queryKey: ['review-queue-detail', docId] });
  }

  const claimMut = useMutation({
    mutationFn: () => reviewApi.claim(docId!),
    onSuccess: () => {
      refetchAll();
      toast.push('success', 'Review opened', 'This document is now in review.');
    },
    onError: (e: unknown) => toast.push('error', 'Could not open the review', apiErrorDetail(e)),
  });

  const approveMut = useMutation({
    mutationFn: () => reviewApi.approve(docId!),
    onSuccess: async (row: ReviewQueueItem) => {
      refetchAll();
      const filename = docDisplayName(row.originalFilename) || docId!;
      try {
        const filing = await reviewApi.filingLocation(docId!);
        if (filing.status === 'FILIED') {
          toast.push('success', 'Document filed', `${filename} was moved to ${filing.finalFolderPath || 'the confirmed Client File'}.`);
        } else if (filing.status === 'EXCEPTION') {
          toast.push('info', 'Document assigned to client', `${filename} is in the Client File root; filing metadata needs follow-up.`);
        } else if (filing.status === 'FAILED') {
          toast.push('error', 'Document assignment needs attention', filing.lastError || 'The review decision was saved, but the file could not be moved.');
        } else {
          toast.push('success', 'Document approved', `The filing decision is sealed for ${filename}.`);
        }
      } catch {
        toast.push('success', 'Document approved', `The filing decision is sealed for ${filename}.`);
      }
      navigate('/staff/review-queue');
    },
    onError: (e: unknown) => toast.push('error', 'Could not approve', apiErrorDetail(e)),
  });

  const rejectMut = useMutation({
    mutationFn: (notes: string) => reviewApi.decide(docId!, { decision: 'REJECTED', notes: notes || null }),
    onSuccess: () => {
      refetchAll();
      setRejectOpen(false);
      setRejectNotes('');
      toast.push('success', 'Document rejected', 'The decision is sealed in the audit trail.');
      navigate('/staff/review-queue');
    },
    onError: (e: unknown) => toast.push('error', 'Could not reject', apiErrorDetail(e)),
  });

  /** "Save Changes" — a CORRECTED decision; at least one correction (client
   *  and/or type and/or category) is required, enforced here AND 400 by the
   *  backend when the form is bypassed. */
  const [correction, setCorrection] = useState({ clientId: '', docType: '', category: '', notes: '' });
  const correctMut = useMutation({
    mutationFn: () =>
      reviewApi.decide(docId!, {
        decision: 'CORRECTED',
        assignedClientId: correction.clientId || null,
        assignedDocumentType: correction.docType || null,
        assignedCategory: correction.category || null,
        notes: correction.notes || null,
      }),
    onSuccess: async () => {
      refetchAll();
      try {
        const filing = await reviewApi.filingLocation(docId!);
        if (filing.status === 'FILIED') {
          toast.push('success', 'Document filed', `The document was moved to ${filing.finalFolderPath || 'the assigned Client File'}.`);
        } else if (filing.status === 'EXCEPTION') {
          toast.push('info', 'Document assigned to client', 'The document is in the assigned Client File root; filing metadata needs follow-up.');
        } else if (filing.status === 'FAILED') {
          toast.push('error', 'Document assignment needs attention', filing.lastError || 'The client assignment was saved, but the file could not be moved.');
        } else {
          toast.push('success', 'Client assignment saved', 'The document is being filed into the assigned Client File.');
        }
      } catch {
        toast.push('success', 'Client assignment saved', 'The client assignment was recorded.');
      }
      navigate('/staff/review-queue');
    },
    onError: (e: unknown) => toast.push('error', 'Could not save the corrections', apiErrorDetail(e)),
  });
  const hasCorrection = !!(correction.clientId || correction.docType || correction.category);
  // Belt-and-braces pair check (the backend gate is the hard stop): an
  // explicitly picked type that no longer matches the effective category
  // (the corrected one when set, else the document's) must not be savable.
  // (item may still be loading here — read through detail.data, which is
  //  null-safe; the correction form below only renders once item exists.)
  const effectiveCategory = correction.category || detail.data?.item?.category || '';
  const pairInvalid =
    effectiveCategory !== '' &&
    correction.docType !== '' &&
    REVIEW_TYPE_CATEGORY[correction.docType] !== undefined &&
    REVIEW_TYPE_CATEGORY[correction.docType] !== effectiveCategory;
  const onConfirmAndApprove = () => {
    // A client chosen in the correction form is the human-confirmed filing
    // destination. Persist that choice as CORRECTED so the backend files to
    // this client instead of approving only the pipeline's old suggestion.
    if (hasCorrection) correctMut.mutate();
    else approveMut.mutate();
  };

  const [rejectOpen, setRejectOpen] = useState(false);
  const [rejectNotes, setRejectNotes] = useState('');

  // ── not-in-queue / fatal state (404 or a hard 403 on the item) ────────
  if (notFound) {
    return (
      <div className="rq-content">
        <div className="rq-card rq-empty">
          <p className="rq-empty-title">Document not in the queue</p>
          <p className="rq-empty-sub">
            {apiErrorDetail(detail.error) === 'You don’t have permission to do this. Ask your firm admin to grant access.'
              ? 'This document is not in your firm’s review queue, or you do not have access to it.'
              : 'It may already have been reviewed, or the link is out of date.'}
          </p>
        </div>
        <div className="rq-actions">
          <Link to="/staff/review-queue" className="rq-btn-ghost">
            Back to queue
          </Link>
        </div>
      </div>
    );
  }

  const item = detail.data?.item ?? null;
  if (detail.isLoading || !item) {
    return (
      <div className="rq-content">
        <p className="rq-list-loading">Loading the review…</p>
      </div>
    );
  }

  const open = item.status === 'PENDING' || item.status === 'IN_REVIEW';
  const hasResolvedClient = Boolean(correction.clientId || item.assignedClientId || item.suggestedClientId);
  const doc: ReviewDocumentInfo | null = docInfo.data ?? null;
  const cls: ReviewClassification | null = classification.data ?? null;
  const ocrData: ReviewOcrText | null = ocr.data ?? null;
  const md: ReviewMetadata | null = metadata.data ?? null;
  const hist: ReviewHistoryResponse | null = history.data ?? null;
  const confidence = detail.data?.confidenceRecord ?? null;
  const clientNames = { ...clientsMap(doc, cls), ...(firmClients.data ?? {}) };
  const hasFilingCategory = Boolean(
    correction.category || correction.docType || item.assignedCategory || item.category || item.assignedDocumentType || item.documentType,
  );
  const hasFinancialYear = Boolean(
    (typeof md?.metadata?.financialYear === 'string' && md.metadata.financialYear.trim()) ||
    corrections.data?.find((row) => row.field === 'financialYear')?.correctedValue.trim(),
  );
  const correctedYear = corrections.data?.find((row) => row.field === 'financialYear')?.correctedValue;
  const extractedYear = typeof md?.metadata?.financialYear === 'string' ? md.metadata.financialYear : null;
  const proposedYear = (correctedYear || extractedYear || '').trim();
  const proposedClientId = correction.clientId || item.assignedClientId || item.suggestedClientId;
  const proposedClient = proposedClientId
    ? clientNames[proposedClientId] ?? proposedClientId
    : 'Client not assigned';
  const proposedType = correction.docType || item.assignedDocumentType || item.documentType || cls?.classification?.documentType || '';
  const proposedCategory = correction.category || item.assignedCategory || item.category || cls?.classification?.category || '';
  const folderTypeName: Record<string, string> = {
    PASSPORT: 'Passport',
    DRIVING_LICENCE: 'Driving Licence',
    IDENTITY_CARD: 'Identity Card',
    SELF_CERTIFICATION: 'Self Certification',
    ENGAGEMENT_LETTER: 'Engagement Letter',
    BANK_STATEMENT: 'Bank Statements',
    INVOICE: 'Invoices',
    PAYROLL: 'Payroll',
    VAT_RETURN: 'Vat Return',
    TAX_COMPUTATION: 'Tax Computation',
    FILING_CONFIRMATION: 'Filing Confirmation',
    SIGNED_APPROVAL: 'Signed Approval',
    RECONCILIATION: 'Reconciliation',
    TRIAL_BALANCE: 'Trial Balance',
    ADVISORY_LETTER: 'Advisory Letter',
    EMAIL_CORRESPONDENCE: 'Email Correspondence',
    FIRM_POLICY: 'Firm Policy',
  };
  const folderCategoryName: Record<string, string> = {
    IDENTITY_AML: 'Identity & AML',
    ENGAGEMENT_LETTERS: 'Engagement Letters',
    SOURCE_FINANCIAL_RECORDS: 'Source Financial Records',
    COMPLIANCE_OUTPUTS: 'Compliance Outputs',
    FILING_EVIDENCE: 'Filing Evidence',
    CLIENT_APPROVALS_SIGNATURES: 'Client Approvals & Signatures',
    WORKING_PAPERS: 'Working Papers',
    ADVICE_CORRESPONDENCE: 'Advice & Correspondence',
    INTERNAL_FIRM_RECORDS: 'Internal Firm Records',
  };
  const proposedParts = [
    proposedClient,
    proposedYear ? `FY ${proposedYear.replace(/^FY\s*/i, '')}` : null,
    proposedCategory ? folderCategoryName[proposedCategory] || categoryLabel(proposedCategory) : null,
    proposedType ? folderTypeName[proposedType] || docTypeLabel(proposedType) : null,
  ].filter((part): part is string => Boolean(part));
  // A confirmed client is required; safe known taxonomy segments still file
  // when the year is unavailable, with an EXCEPTION for the missing year.
  const canApproveAndFile = hasResolvedClient;

  // The selectable clients: the pipeline's candidates (AMBIGUOUS) merged
  // with the firm's live clients for a manual re-assignment; the current
  // suggestion is the default (never shown as "a" change).
  const selectableClients = Object.entries(clientNames)
    .filter(([id]) => id !== item.suggestedClientId)
    .sort((a, b) => a[1].localeCompare(b[1]));

  return (
    <div className="rq-content">
      <p className="rq-breadcrumb">Smart Drive&nbsp;&nbsp;/&nbsp;&nbsp;Review queue&nbsp;&nbsp;/&nbsp;&nbsp;{clientLabel(item, clientNames)}</p>
      <h1 className="rq-title">Review and file</h1>
      <p className="rq-subtitle">
        Review the capture pipeline’s classification for {docDisplayName(item.originalFilename ?? doc?.originalName) || item.documentId} and record the filing decision.
      </p>

      {/* A) original-document preview + B) OCR extracted text */}
      <div className="rq-detail-grid">
        <div className="rq-panels">
          <ReviewPreviewPanel doc={doc} pending={docInfo.isLoading} error={docInfo.error} />

          <Panel title="Extracted text (OCR)" pending={ocr.isLoading} error={ocr.error}>
            {ocrData && <OcrPanel data={ocrData} />}
          </Panel>

          <Panel title="Extracted metadata" pending={metadata.isLoading} error={metadata.error}>
            {md && <MetadataPanel data={md} />}
          </Panel>

          {/* Phase 6 — the staff-editable metadata (versioned, original-preserving) */}
          <MetadataCorrectionPanel documentId={docId!} metadata={md} canWrite={canWrite} />
        </div>

        <div className="rq-panels">
          {/* D) classification + E) suggested client / alternatives */}
          <Panel title="Classification" pending={classification.isLoading} error={classification.error}>
            {cls && <ClassificationPanel data={cls} />}
            {classification.isLoading ? null : !cls && <p className="rq-panel-empty">No classification recorded yet.</p>}
          </Panel>

          <Panel title="Suggested client & alternatives" pending={classification.isLoading} error={classification.error}>
            {cls ? (
              <ClientPanel item={item} data={cls} clientNames={clientNames} />
            ) : (
              <p className="rq-panel-empty">No client matching recorded yet.</p>
            )}
          </Panel>

          {/* F) confidence + G) review reason */}
          <Panel title="Confidence & review reason">
            <ConfidencePanel item={item} record={confidence} />
          </Panel>

          {/* H) the sealed audit trail */}
          <Panel title="Review history" pending={history.isLoading} error={history.error}>
            {hist && <HistoryPanel events={hist.events} />}
          </Panel>

          {/* Phase 6 §4 — assign / reassign an existing firm client (never create) */}
          <ClientAssignmentPanel
            documentId={docId!}
            item={item}
            cls={cls}
            clientNames={clientNames}
            onAssigned={refetchAll}
            canWrite={canWrite}
          />

          {/* Phase 7 §8 — filing status + final destination + retry */}
          <FilingStatusPanel
            documentId={docId!}
            canWrite={canWrite}
            clientName={clientLabel(item, clientNames)}
          />

          <Panel title="Proposed filing destination">
            <div className="space-y-2">
              <p className="text-sm font-medium text-slate-800 break-words">
                {proposedParts.join(' / ') || 'Assign a client and classification to see the destination.'}
              </p>
              {!proposedYear && proposedCategory ? (
                <p className="text-xs text-amber-700">
                  Financial year is missing. The document will go under the client category/type folders and remain in the exception queue until a year is recorded.
                </p>
              ) : null}
              {!proposedType && proposedCategory ? (
                <p className="text-xs text-amber-700">Document type is unclassified; it will use the category folder and require follow-up.</p>
              ) : null}
              <p className="text-xs text-slate-500">
                Original AI suggestion: {item.category ? categoryLabel(item.category) : 'no category'} / {item.documentType ? docTypeLabel(item.documentType) : 'unclassified'}
                {' · '}Classification confidence: {pct(item.classificationConfidence)}
              </p>
            </div>
          </Panel>

          {/* Phase 6 §7 — the sealed correction trail (original + corrected value, staff, when, reason) */}
          <CorrectionsHistoryPanel documentId={docId!} />
        </div>
      </div>

      {/* actions (§6) — write-capability gated; decisions are FINAL */}
      <div className="rq-actions">
        <Link to="/staff/review-queue" className="rq-btn-ghost">
          Back to queue
        </Link>
        {canWrite ? (
          <div className="rq-action-btns">
            {item.status === 'PENDING' && (
              <Button variant="secondary" size="sm" loading={claimMut.isPending} onClick={() => claimMut.mutate()}>
                Open review
              </Button>
            )}
            {open && (
              <>
                <button
                  type="button"
                  className="rq-btn-ghost"
                  onClick={() => setRejectOpen(true)}
                >
                  Reject
                </button>
                <button
                  type="button"
                  className="rq-btn-ghost"
                  onClick={() => window.document.getElementById('rq-correct-panel')?.scrollIntoView({ behavior: 'smooth' })}
                >
                  Save changes
                </button>
                <button
                  type="button"
                  className="rq-btn-ghost rq-btn-file"
                  disabled={!canApproveAndFile || approveMut.isPending || correctMut.isPending}
                  onClick={onConfirmAndApprove}
                >
                  Confirm and approve
                </button>
              </>
            )}
            {open && !canApproveAndFile ? (
              <p className="rq-footnote">
                {!hasResolvedClient
                  ? 'Assign an existing firm client before approving.'
                  : !hasFilingCategory
                    ? 'Add a category before approval to file the document into the client taxonomy.'
                    : !hasFinancialYear
                      ? 'The document will be placed in its client category/type folders without guessing a year, and remain in the exception queue until the year is recorded.'
                      : 'The document will be filed into the assigned client’s year, category, and document-type folder.'}
              </p>
            ) : null}
          </div>
        ) : (
          <p className="rq-readonly-note">Read-only — your role can review but not record decisions.</p>
        )}
      </div>

      {/* the correction form — shown whenever Save changes is in reach */}
      {canWrite && open && (
        <div id="rq-correct-panel" className="rq-card rq-detail-card">
          <p className="rq-details-title">Correct the record</p>
          <p className="rq-footnote">
            Approve this document with a corrected filing record. Choose a different client, document type, or
            category — at least one correction is required (the decision is sealed as CORRECTED).
          </p>
          <div className="rq-correct-grid">
            {/* The dependent pair: the type picker offers only the types of the
                effective category (the corrected one when chosen, else the
                document's current category); changing the category revalidates
                the picked type and an incompatible choice must be replaced. */}
            {(() => {
              const effectiveCategory = correction.category || item.category || '';
              const scopedTypes = reviewTypesForCategory(effectiveCategory);
              const pickedType = correction.docType || '';
              const pickedTypeValid =
                pickedType === '' ||
                (REVIEW_TYPE_CATEGORY[pickedType] === undefined
                  ? true
                  : REVIEW_TYPE_CATEGORY[pickedType] === effectiveCategory);
              return (
                <>
                  <label className="rq-filter">
                    <span>Client</span>
                    <select
                      value={correction.clientId}
                      onChange={(e) => setCorrection((c) => ({ ...c, clientId: e.target.value }))}
                      aria-label="Correct the client"
                    >
                      <option value="">Keep {clientLabel(item, clientNames)}</option>
                      {selectableClients.map(([id, name]) => (
                        <option key={id} value={id}>
                          {name}
                        </option>
                      ))}
                    </select>
                  </label>
                  <label className="rq-filter">
                    <span>Category</span>
                    <select
                      value={correction.category}
                      onChange={(e) => {
                        const next = e.target.value;
                        setCorrection((c) => {
                          const keptType = c.docType;
                          // A kept type that no longer belongs to the new effective
                          // category is cleared so a valid replacement must be
                          // picked. With no effective category there is no pair
                          // to check (the pipeline derives it from the type).
                          const eff = next || item.category || '';
                          const stillValid =
                            keptType === '' ||
                            eff === '' ||
                            REVIEW_TYPE_CATEGORY[keptType] === undefined ||
                            REVIEW_TYPE_CATEGORY[keptType] === eff;
                          return { ...c, category: next, docType: stillValid ? keptType : '' };
                        });
                      }}
                      aria-label="Correct the category"
                    >
                      <option value="">Keep {item.category ? categoryLabel(item.category) : 'uncategorised'}</option>
                      {REVIEW_CATEGORIES.map((c) => (
                        <option key={c} value={c} disabled={c === item.category}>
                          {categoryLabel(c)}
                        </option>
                      ))}
                    </select>
                  </label>
                  <label className="rq-filter">
                    <span>Document type</span>
                    <select
                      value={correction.docType}
                      onChange={(e) => setCorrection((c) => ({ ...c, docType: e.target.value }))}
                      aria-label="Correct the document type"
                    >
                      <option value="">Keep {item.documentType ? docTypeLabel(item.documentType) : 'unclassified'}</option>
                      {scopedTypes.map((t) => (
                        <option key={t} value={t} disabled={t === item.documentType}>
                          {docTypeLabel(t)}
                        </option>
                      ))}
                    </select>
                    {!pickedTypeValid ? (
                      <span className="rq-panel-error">
                        “{docTypeLabel(pickedType)}” doesn’t belong to this category — pick a valid
                        document type for it.
                      </span>
                    ) : null}
                  </label>
                </>
              );
            })()}
            <label className="rq-filter rq-filter-wide">
              <span>Notes (optional)</span>
              <Input
                value={correction.notes}
                onChange={(e) => setCorrection((c) => ({ ...c, notes: e.target.value }))}
                placeholder="Why the correction?"
              />
            </label>
          </div>
          {correctMut.error ? <p className="rq-panel-error">{apiErrorDetail(correctMut.error)}</p> : null}
          <div className="rq-actions">
            <p className="rq-footnote">
              {pairInvalid
                ? 'The picked document type doesn’t match this category — pick a valid type to save.'
                : hasCorrection
                  ? 'Ready to save — the correction is sealed into the audit trail and the document is approved as corrected.'
                  : 'Pick at least one correction to enable saving.'}
            </p>
            <Button
              size="sm"
              disabled={!hasCorrection || pairInvalid || correctMut.isPending}
              loading={correctMut.isPending}
              onClick={() => correctMut.mutate()}
            >
              Save & mark corrected
            </Button>
          </div>
        </div>
      )}

      {/* the reject flow — an inline card (no modal): reason + confirm,
          the decision is FINAL so the confirm repeats the document name */}
      {rejectOpen && (
        <div className="rq-card rq-detail-card rq-reject-card">
          <p className="rq-details-title">Reject this document?</p>
          <p className="rq-footnote">
            Rejecting seals the decision for {docDisplayName(item.originalFilename ?? doc?.originalName) || item.documentId} — it
            cannot be reopened or re-decided. The reason is sealed into the audit trail.
          </p>
          <Input
            value={rejectNotes}
            onChange={(e) => setRejectNotes(e.target.value)}
            placeholder="Why is this document being rejected? (optional)"
            aria-label="Reject reason"
            className="mt-2"
          />
          {rejectMut.error ? <p className="rq-panel-error mt-2">{apiErrorDetail(rejectMut.error)}</p> : null}
          <div className="rq-actions">
            <button
              type="button"
              className="rq-btn-ghost"
              onClick={() => {
                setRejectOpen(false);
                setRejectNotes('');
              }}
            >
              Cancel
            </button>
            <button type="button" className="rq-btn-ghost rq-reject-confirm" onClick={() => rejectMut.mutate(rejectNotes)}>
              {rejectMut.isPending ? 'Rejecting…' : 'Reject document'}
            </button>
          </div>
        </div>
      )}
    </div>
  );
}

/** The client-name map for this document: the firm map embedded in the
 *  detail flows (`/document` resolves the names) + the matching result's
 *  candidate names. Never a frontend guess. */
function clientsMap(doc: ReviewDocumentInfo | null, cls: ReviewClassification | null): Record<string, string> {
  const m: Record<string, string> = {};
  if (doc?.suggestedClientId && doc.suggestedClientName) m[doc.suggestedClientId] = doc.suggestedClientName;
  if (doc?.assignedClientId && doc.assignedClientName) m[doc.assignedClientId] = doc.assignedClientName;
  cls?.clientMatching?.candidates.forEach((c) => {
    m[c.id] = c.name;
  });
  return m;
}

// ── small presentational panels ────────────────────────────────────────────

function Panel({
  title,
  children,
  pending,
  error,
}: {
  title: string;
  children?: React.ReactNode;
  pending?: boolean;
  error?: unknown;
}) {
  return (
    <div className="rq-card rq-detail-card">
      <p className="rq-details-title">{title}</p>
      {pending ? (
        <p className="rq-panel-empty">Loading…</p>
      ) : error ? (
        <p className="rq-panel-error">{apiErrorDetail(error)}</p>
      ) : (
        children
      )}
    </div>
  );
}

/** A) the original document, inline (pdf / image / docx / xlsx viewers;
 *  the capture preview endpoint returns the firm-scoped original bytes). */
function ReviewPreviewPanel({
  doc,
  pending,
  error,
}: {
  doc: ReviewDocumentInfo | null;
  pending: boolean;
  error: unknown;
}) {
  const [blobUrl, setBlobUrl] = useState<string | null>(null);
  const [docxHtml, setDocxHtml] = useState<string | null>(null);
  const [sheets, setSheets] = useState<Record<string, unknown> | null>(null);
  const [sheetName, setSheetName] = useState('');
  const [zoom, setZoom] = useState(1);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const ref = useRef<{ url?: string }>({});

  const kind: string = previewKindOf(doc?.mimeType);

  useEffect(() => {
    let cancelled = false;
    async function load() {
      if (!doc) return;
      setLoading(true);
      setLoadError(null);
      setDocxHtml(null);
      setSheets(null);
      setBlobUrl(null);
      try {
        switch (kind) {
          case 'pdf':
          case 'image': {
            const blob = await reviewApi.previewBlob(doc.documentId);
            if (cancelled) return;
            const url = URL.createObjectURL(blob);
            ref.current.url = url;
            setBlobUrl(url);
            break;
          }
          case 'docx': {
            const blob = await reviewApi.previewBlob(doc.documentId);
            const mammoth = (await import('mammoth')).default;
            const r = await mammoth.convertToHtml({ arrayBuffer: await blob.arrayBuffer() });
            if (!cancelled) setDocxHtml(r.value as string);
            break;
          }
          case 'xlsx': {
            const blob = await reviewApi.previewBlob(doc.documentId);
            const XLSX = await import('xlsx');
            const wb = XLSX.read(await blob.arrayBuffer(), { type: 'array' });
            if (cancelled) return;
            const s: Record<string, unknown> = {};
            for (const name of wb.SheetNames) s[name] = XLSX.utils.sheet_to_json(wb.Sheets[name], { header: 1, defval: null });
            setSheets(s);
            setSheetName(wb.SheetNames[0] ?? '');
            break;
          }
          default:
            break;
        }
      } catch (e) {
        if (!cancelled) setLoadError(apiErrorDetail(e));
      } finally {
        if (!cancelled) setLoading(false);
      }
    }
    void load();
    return () => {
      cancelled = true;
      if (ref.current.url) URL.revokeObjectURL(ref.current.url);
      ref.current = {};
    };
    // doc.documentId is stable per document; doc carries the name for labels
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [doc?.documentId, kind]);

  if (pending) return <Panel title="Original document"><p className="rq-panel-empty">Loading document info…</p></Panel>;
  if (error || !doc)
    return (
      <Panel title="Original document" error={error}>
        {doc && <p className="rq-panel-empty">Document info unavailable.</p>}
      </Panel>
    );

  return (
    <div className="rq-card rq-detail-card">
      <div className="rq-doc-card rq-doc-card-inline">
        <span className="rq-doc-chip">{(docDisplayName(doc.originalName).split('.').pop() ?? '').toUpperCase().slice(0, 4) || 'FILE'}</span>
        <div style={{ minWidth: 0 }}>
          <p className="rq-doc-name">{docDisplayName(doc.originalName) || doc.documentId}</p>
          <p className="rq-doc-meta">
            {doc.mimeType ?? 'Unknown type'}
            {doc.inGeneralInbox ? ' · General inbox' : ' · Client file document'}
          </p>
        </div>
      </div>

      {loading ? (
        <p className="rq-panel-empty">Loading preview…</p>
      ) : loadError ? (
        <p className="rq-panel-error">{loadError}</p>
      ) : kind === 'pdf' && blobUrl ? (
        <iframe src={blobUrl} title={docDisplayName(doc.originalName) || doc.documentId} className="rq-preview-iframe" />
      ) : kind === 'image' && blobUrl ? (
        <div className="rq-preview-imgwrap">
          <div className="rq-preview-imgzoom">
            <Button variant="ghost" size="sm" onClick={() => setZoom((z) => Math.max(0.25, z - 0.25))}>−</Button>
            <span className="text-xs text-slate-500 w-14 text-center">{Math.round(zoom * 100)}%</span>
            <Button variant="ghost" size="sm" onClick={() => setZoom((z) => Math.min(4, z + 0.25))}>+</Button>
            <Button variant="ghost" size="sm" onClick={() => setZoom(1)}>Fit</Button>
          </div>
          <div className="overflow-auto max-w-full">
            <img src={blobUrl!} alt={docDisplayName(doc.originalName) || doc.documentId} style={{ transform: `scale(${zoom})`, transformOrigin: 'top center' }} className="rounded-md" />
          </div>
        </div>
      ) : kind === 'docx' ? (
        docxHtml ? (
          <article
            className="rq-preview-docx"
            dangerouslySetInnerHTML={{ __html: docxHtml }}
          />
        ) : (
          <p className="rq-panel-empty">Reading the document…</p>
        )
      ) : kind === 'xlsx' ? (
        sheets ? (
          <div className="rq-preview-xlsx">
            <div className="rq-preview-sheettabs">
              {Object.keys(sheets).map((n) => (
                <button key={n} type="button" className={n === sheetName ? 'rq-sheet-active' : ''} onClick={() => setSheetName(n)}>
                  {n}
                </button>
              ))}
            </div>
            <table className="text-xs">
              <tbody>
                {(((sheets[sheetName] as Array<unknown[]>) ?? []).map((row, i) => (
                  <tr key={i}>
                    {row.map((cell, j) => (
                      <td key={j} className="border border-slate-100 px-2 py-1 whitespace-nowrap text-slate-700">
                        {cell == null ? '' : String(cell)}
                      </td>
                    ))}
                  </tr>
                )))}
              </tbody>
            </table>
          </div>
        ) : (
          <p className="rq-panel-empty">Reading the spreadsheet…</p>
        )
      ) : kind === 'other' ? (
        <p className="rq-panel-empty">
          No in-app preview for this file type{doc.mimeType ? ` (${doc.mimeType})` : ''} — the pipeline still has the
          extracted text and metadata below.
        </p>
      ) : null}
    </div>
  );
}

/** B) the OCR panel — status chip + combined text + per-page breakdown.
 *
 * `data.status` is the pipeline status from capture-service: PENDING (no
 * extraction row yet), SUCCESS, PARTIAL (some pages failed) or FAILED.
 * A successful image/PDF extraction therefore shows the SUCCESS badge —
 * earlier code checked for 'COMPLETED', which the API never returns, so a
 * healthy result rendered as a warning. */
function OcrPanel({ data }: { data: ReviewOcrText }) {
  if (data.status === 'PENDING')
    return <p className="rq-panel-empty">OCR extraction not recorded yet — the pipeline is still processing this document.</p>;

  const pages = parseJson<Array<{ page: number; method: string | null; confidence: number | null; text?: string | null; error?: string | null }>>(data.pagesJson);
  const methods = parseJson<Record<string, number>>(data.methodCounts);
  const tone = data.status === 'FAILED' ? 'danger' : data.status === 'PARTIAL' ? 'warning' : 'success';

  return (
    <div className="space-y-3">
      <div className="flex items-center gap-2">
        <Badge tone={tone}>
          OCR {data.status.toLowerCase()}
        </Badge>
        {data.totalPages != null && (
          <span className="text-xs text-slate-500">
            {data.totalPages} page{data.totalPages === 1 ? '' : 's'}
            {data.failedPages ? ` · ${data.failedPages} failed` : ''}
            {data.avgConfidence != null ? ` · avg ${Math.round(data.avgConfidence * 100)}% confidence` : ''}
          </span>
        )}
      </div>
      {data.status === 'FAILED' && data.lastError ? <p className="text-xs text-red-600">{data.lastError}</p> : null}
      {methods && Object.keys(methods).length > 0 ? (
        <div className="flex flex-wrap gap-1">
          {Object.entries(methods).map(([m, n]) => (
            <Badge key={m} tone="default">{m} ×{n}</Badge>
          ))}
        </div>
      ) : null}
      {data.combinedText ? (
        <pre className="rq-ocr-text">{data.combinedText}</pre>
      ) : null}
      {pages && pages.length > 0 ? (
        <details className="text-xs text-slate-500">
          <summary className="cursor-pointer hover:text-slate-700">Per-page breakdown ({pages.length} pages)</summary>
          <ul className="mt-1 space-y-1">
            {pages.map((p) => (
              <li key={p.page} className="rounded-md border border-slate-200 p-1.5">
                <div className="flex items-center justify-between">
                  <span className="font-medium text-slate-700">Page {p.page}</span>
                  <span className="text-slate-400">
                    {p.method}
                    {p.confidence != null ? ` · ${Math.round(p.confidence * 100)}%` : ''}
                  </span>
                </div>
                {p.error ? <p className="text-red-600">{p.error}</p> : null}
              </li>
            ))}
          </ul>
        </details>
      ) : null}
    </div>
  );
}

/** C) the extracted metadata — the backend's parsed fields + provenance. */
function MetadataPanel({ data }: { data: ReviewMetadata }) {
  const fields = data.metadata;
  const prov = data.provenance;
  if (data.status === 'PENDING')
    return <p className="rq-panel-empty">Metadata extraction not recorded yet.</p>;

  return (
    <div className="space-y-3">
      {data.errors ? <p className="text-xs text-red-600">{data.errors}</p> : null}
      {fields && Object.keys(fields).length > 0 ? (
        <dl className="rq-kv">
          {Object.entries(fields)
            .filter(([, v]) => v != null && v !== '')
            .map(([k, v]) => (
              <div key={k}>
                <dt className="text-xs text-slate-500">{k}</dt>
                <dd className="text-sm text-slate-800 break-words">{typeof v === 'object' ? JSON.stringify(v) : String(v)}</dd>
              </div>
            ))}
        </dl>
      ) : (
        <p className="rq-panel-empty">No structured metadata extracted.</p>
      )}
      {prov && Object.keys(prov).length > 0 ? (
        <p className="text-xs text-slate-400">
          Extracted {data.extractedAt ? fmtDate(data.extractedAt) : ''} · {JSON.stringify(prov)}
        </p>
      ) : null}
    </div>
  );
}

/** D) classification result + evidence. */
function ClassificationPanel({ data }: { data: ReviewClassification }) {
  const c = data.classification;
  return (
    <div className="space-y-3">
      <div className="rq-kv">
        <div>
          <dt className="text-xs text-slate-500">Document type</dt>
          <dd className="text-sm text-slate-800">{c?.documentType ? docTypeLabel(c.documentType) : '— unclassified —'}</dd>
        </div>
        <div>
          <dt className="text-xs text-slate-500">Category</dt>
          <dd className="text-sm text-slate-800">{c?.category ? categoryLabel(c.category) : '—'}</dd>
        </div>
        <div>
          <dt className="text-xs text-slate-500">Status</dt>
          <dd>
            <Badge tone={c?.status === 'CLASSIFIED' ? 'success' : c?.status === 'UNCLASSIFIED' ? 'danger' : 'warning'}>
              {c?.status ?? 'UNKNOWN'}
            </Badge>
          </dd>
        </div>
        <div>
          <dt className="text-xs text-slate-500">Classification confidence</dt>
          <dd className="text-sm text-slate-800">{pct(c?.confidence)}</dd>
        </div>
      </div>
      {c && c.reasons.length > 0 ? (
        <div>
          <p className="text-xs text-slate-500 mb-1">Evidence</p>
          <ul className="text-sm text-slate-700 list-disc pl-5 space-y-0.5">
            {c.reasons.map((r, i) => (
              <li key={i}>{r}</li>
            ))}
          </ul>
        </div>
      ) : null}
      {data.errors ? <p className="text-xs text-red-600">{data.errors}</p> : null}
    </div>
  );
}

/** E) the matched / suggested client + every viable alternative. */
function ClientPanel({
  item,
  data,
  clientNames,
}: {
  item: ReviewQueueItem;
  data: ReviewClassification;
  clientNames: Record<string, string>;
}) {
  const m = data.clientMatching;
  const candidates = m?.candidates ?? [];
  return (
    <div className="space-y-3">
      <div className="rq-kv">
        <div>
          <dt className="text-xs text-slate-500">Matching status</dt>
          <dd>
            <Badge
              tone={
                m?.status === 'MATCHED' ? 'success' : m?.status === 'UNMATCHED' ? 'danger' : m?.status === 'AMBIGUOUS' ? 'warning' : 'default'
              }
            >
              {m?.status ?? 'UNKNOWN'}
            </Badge>
          </dd>
        </div>
        <div>
          <dt className="text-xs text-slate-500">Suggested client</dt>
          <dd className="text-sm text-slate-800">{clientLabel(item, clientNames)}</dd>
        </div>
        <div>
          <dt className="text-xs text-slate-500">Matching confidence</dt>
          <dd className="text-sm text-slate-800">{pct(m?.confidence)}</dd>
        </div>
        {m && m.matchedFields.length > 0 ? (
          <div>
            <dt className="text-xs text-slate-500">Matched fields</dt>
            <dd className="text-sm text-slate-800">{m.matchedFields.join(', ')}</dd>
          </div>
        ) : null}
      </div>

      {candidates.length > 0 ? (
        <div>
          <p className="text-xs text-slate-500 mb-1">Alternative matches ({candidates.length})</p>
          <ul className="space-y-1.5">
            {candidates.map((cand) => (
              <li key={cand.id} className="rounded-md border border-slate-200 p-2 text-sm">
                <span className="font-medium text-slate-800">{cand.name}</span>
                {cand.postcode ? <span className="text-xs text-slate-500"> · {cand.postcode}</span> : null}
                {cand.clientType ? <span className="text-xs text-slate-400"> · {cand.clientType}</span> : null}
              </li>
            ))}
          </ul>
          <p className="mt-2 text-xs text-slate-400">
            Pick one under “Correct the record” to file the document against a different client.
          </p>
        </div>
      ) : null}
      {m?.status === 'UNMATCHED' ? (
        <p className="text-sm text-amber-700">
          No firm client matched the extracted details. Choose an existing client under Client assignment;
          the document stays unfiled until a reviewer assigns one.
        </p>
      ) : null}
    </div>
  );
}

/** F + G) the two confidences (kept separate) + the human-readable reason. */
function ConfidencePanel({
  item,
  record,
}: {
  item: ReviewQueueItem;
  record: ReviewDetailResponse['confidenceRecord'];
}) {
  const cls = record?.classificationConfidence ?? item.classificationConfidence;
  const match = record?.clientMatchingConfidence ?? item.clientMatchingConfidence;
  return (
    <div className="space-y-3">
      <div>
        <p className="text-xs text-slate-500 mb-1">Classification confidence</p>
        <ConfidenceBar value={cls} />
      </div>
      <div>
        <p className="text-xs text-slate-500 mb-1">Client-matching confidence</p>
        <ConfidenceBar value={match} />
      </div>
      {record ? (
        <div className="rq-kv">
          <div>
            <dt className="text-xs text-slate-500">Overall decision</dt>
            <dd className="text-sm text-slate-800">{record.overallDecision}</dd>
          </div>
          {record.reasons.length > 0 ? (
            <div>
              <dt className="text-xs text-slate-500">Gate reasons</dt>
              <dd className="text-sm text-slate-800">{record.reasons.join(' · ')}</dd>
            </div>
          ) : null}
        </div>
      ) : null}
      <div>
        <p className="text-xs text-slate-500 mb-1">Review reason</p>
        {item.reviewReason ? (
          <p className="text-sm text-slate-800">{item.reviewReason}</p>
        ) : (
          <p className="text-sm text-slate-400">No review reason recorded.</p>
        )}
      </div>
    </div>
  );
}

function ConfidenceBar({ value }: { value: number | null }) {
  const width = value == null ? 0 : Math.round(value * 100);
  return (
    <div className="flex items-center gap-2">
      <div className="rq-confbar">
        <div className="rq-confbar-fill" style={{ width: `${width}%` }} />
      </div>
      <span className="text-sm text-slate-700 w-10">{pct(value)}</span>
    </div>
  );
}

/** H) the sealed audit trail, newest first. */
function HistoryPanel({ events }: { events: ReviewHistoryResponse['events'] }) {
  if (events.length === 0) return <p className="rq-panel-empty">No review events recorded yet.</p>;
  return (
    <ol className="rq-history">
      {events.map((ev, i) => {
        const details = parseJson<Record<string, unknown>>(ev.details);
        return (
          <li key={`${ev.chainSeq}-${i}`}>
            <span className="rq-history-action">{ev.action.replace(/^document_/g, '')}</span>
            <span className="text-xs text-slate-400">{ev.occurredAt ? fmtDate(ev.occurredAt) : ''}</span>
            {details?.notes ? <p className="text-xs text-slate-600">{String(details.notes)}</p> : null}
          </li>
        );
      })}
    </ol>
  );
}
