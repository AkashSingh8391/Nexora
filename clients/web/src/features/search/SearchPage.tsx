/**
 * Sprint 6 — Staff · Search + capture log highlights (PRD F3.2 / F3.4).
 *
 * The F3.4 document search (name fragment + client / type / category /
 * source filters, permission-filtered server-side) and the F3.2 "capture
 * log highlights" card (the five most recent captures). It talks to
 * capture-service's staff facade via `captureApi` (the Bearer token comes
 * from the shared auth store; tenant / firm come from the verified token
 * server-side — no tenant headers, ever).
 *
 * Live mode: the query is keyed on the submitted filter state and runs only
 * on an explicit Search (an on-mount run shows the capture highlights as
 * soon as the page opens). A 403 from the facade — `UNAUTHORIZED_REVIEWER`
 * (the caller holds no client-file access) — renders a plain access notice,
 * never a raw stack.
 *
 * Design-preview frame (`/designs/staff-search`): sample hits + sample
 * captures, zero backend calls, inert row names (the "preview actions apply
 * only to this visit" convention the other design frames follow).
 */

import { useState, useEffect } from 'react';
import { Link, useLocation } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { captureApi, type CaptureLogEntry, type DocumentSearchHit, type DocumentSearchQuery } from '../../lib/api/capture';
import { filesApi } from '../../lib/api/files';
import type { ClientFile } from '../../lib/api/clients';
import { apiStatusOf } from '../../lib/api/error';
import { docDisplayName } from '../files/components/shared';
import { Art } from '../onboarding/Onboarding';
import { Badge, Card, EmptyState, ErrorNotice, Input, SectionTitle, Select, Spinner, useToast } from '../../components/ui';
import './search.css';

// ── Fixed filter option lists (free-text selects, per the house style) ────

/** The document categories the capture pipeline classifies into. */
const CATEGORY_OPTIONS = [
  'IDENTITY_AML',
  'ENGAGEMENT_LETTERS',
  'SOURCE_FINANCIAL_RECORDS',
  'COMPLIANCE_OUTPUTS',
  'FILING_EVIDENCE',
  'CLIENT_APPROVALS_SIGNATURES',
  'WORKING_PAPERS',
  'ADVICE_CORRESPONDENCE',
  'INTERNAL_FIRM_RECORDS',
];

/** The capture channels that produce documents (upload_source). */
const SOURCE_OPTIONS = ['client_file_upload', 'connector_import', 'bulk_import'];

function fmtDateTime(iso: string | null | undefined): string {
  if (!iso) return '—';
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleString('en-GB');
}

function fmtDate(iso: string | null | undefined): string {
  if (!iso) return '—';
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleDateString('en-GB');
}

// ── Design-preview samples (the /designs/staff-search frame) ───────────────

const PREVIEW_CLIENTS: ClientFile[] = [
  {
    id: 'pv-cf-1',
    clientId: 'pv-client-1',
    matterRef: 'FY25',
    name: 'Rivermill Trading — Year-end accounts',
    description: null,
    classification: null,
    tags: [],
    createdAt: '2026-06-01T00:00:00Z',
  },
  {
    id: 'pv-cf-2',
    clientId: 'pv-client-2',
    matterRef: 'PAYROLL',
    name: 'Crestfield Ltd — Payroll',
    description: null,
    classification: null,
    tags: [],
    createdAt: '2026-06-01T00:00:00Z',
  },
];

const PREVIEW_HITS: DocumentSearchHit[] = [
  {
    documentId: 'pv-doc-1',
    clientFileId: 'pv-cf-1',
    clientId: 'pv-client-1',
    clientName: 'Rivermill Trading',
    originalName: 'Trial balance FY25.pdf',
    documentType: 'Trial balance',
    category: 'SOURCE_FINANCIAL_RECORDS',
    source: 'client_file_upload',
    uploadedAt: '2026-06-12T09:30:00Z',
    sizeBytes: 482113,
  },
  {
    documentId: 'pv-doc-2',
    clientFileId: 'pv-cf-2',
    clientId: 'pv-client-2',
    clientName: 'Crestfield Ltd',
    originalName: 'Payroll summary May.xlsx',
    documentType: 'Payroll summary',
    category: 'WORKING_PAPERS',
    source: 'connector_import',
    uploadedAt: '2026-06-11T14:05:00Z',
    sizeBytes: 91240,
  },
  {
    documentId: 'pv-doc-3',
    clientFileId: 'pv-cf-1',
    clientId: 'pv-client-1',
    clientName: 'Rivermill Trading',
    originalName: 'Engagement letter signed.pdf',
    documentType: 'Engagement letter',
    category: 'ENGAGEMENT_LETTERS',
    source: 'bulk_import',
    uploadedAt: '2026-06-09T08:12:00Z',
    sizeBytes: 1337402,
  },
];

const PREVIEW_CAPTURE_LOG: CaptureLogEntry[] = [
  { documentId: 'pv-doc-1', originalName: 'Trial balance FY25.pdf', source: 'client_file_upload', uploadedBy: 'Oliver Bennett', capturedAt: '2026-06-12T09:30:00Z', status: 'CAPTURED' },
  { documentId: 'pv-doc-2', originalName: 'Payroll summary May.xlsx', source: 'connector_import', uploadedBy: null, capturedAt: '2026-06-11T14:05:00Z', status: 'CAPTURED' },
  { documentId: 'pv-doc-3', originalName: 'Engagement letter signed.pdf', source: 'bulk_import', uploadedBy: 'Sarah Mitchell', capturedAt: '2026-06-09T08:12:00Z', status: 'CAPTURED' },
  { documentId: 'pv-doc-4', originalName: 'VAT return Q1.pdf', source: 'client_file_upload', uploadedBy: 'Daniel Hughes', capturedAt: '2026-06-08T16:40:00Z', status: 'PENDING_REVIEW' },
  { documentId: 'pv-doc-5', originalName: 'P60 2025.pdf', source: 'connector_import', uploadedBy: null, capturedAt: '2026-06-08T11:02:00Z', status: 'FAILED' },
];

const CAPTURE_TONE: Record<string, 'success' | 'warning' | 'danger'> = {
  CAPTURED: 'success',
  PENDING_REVIEW: 'warning',
  PENDING: 'warning',
  FAILED: 'danger',
};

export default function SearchPage({ preview = false }: { preview?: boolean }) {
  const toast = useToast();
  const location = useLocation();
  const [q, setQ] = useState('');
  const [clientId, setClientId] = useState('');
  const [type, setType] = useState('');
  const [category, setCategory] = useState('');
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [source, setSource] = useState('');
  /** The filter snapshot the last Search actually ran on. */
  const [submitted, setSubmitted] = useState<DocumentSearchQuery | null>(null);

  useEffect(() => {
    const term = new URLSearchParams(location.search).get('q');
    if (term === null) return;
    setQ(term);
    setClientId('');
    setType('');
    setCategory('');
    setSource('');
    setFrom('');
    setTo('');
    setSubmitted({q: term || undefined, limit: 50});
  }, [location.key, location.search]);

  const clientFiles = useQuery({
    queryKey: ['client-files', 'search'],
    enabled: !preview,
    queryFn: () => filesApi.clientFiles(),
  });

  const query: DocumentSearchQuery = submitted ?? {};
  const search = useQuery({
    queryKey: ['staff-documents', 'search', submitted ? submitted : ''],
    enabled: !preview && submitted !== null,
    queryFn: () => captureApi.search(query),
  });

  const captureLog = useQuery({
    queryKey: ['staff-documents', 'capture-log'],
    enabled: !preview,
    queryFn: () => captureApi.captureLog(5),
  });

  const clientFileId = (hit: DocumentSearchHit): string | undefined =>
    hit.clientFileId || clientFiles.data?.find((f) => f.clientId === hit.clientId)?.id;
  const clientLabel = (hit: DocumentSearchHit): string => {
    const cf = clientFiles.data?.find((f) => hit.clientFileId ? f.id === hit.clientFileId : f.clientId === hit.clientId);
    return hit.clientName ? (cf?.name ? `${hit.clientName} · ${cf.name}` : hit.clientName) : (cf?.name ?? '—');
  };

  // Preview keeps the button inert (the "preview actions apply only to this
  // visit" convention): samples only, nothing is ever submitted.
  const handleSearch = () => {
    if (preview) {
      toast.push('info', 'Preview only', 'Searching does not call the backend in this design frame.');
      return;
    }
    if (from && to && from > to) {
      toast.push('error', 'Invalid date range', 'Choose an end date on or after the start date.');
      return;
    }
    const next = {
      from: from || undefined,
      to: to || undefined,
      q: q.trim() || undefined,
      clientId: clientId || undefined,
      type: type || undefined,
      category: category || undefined,
      source: source || undefined,
      limit: 50,
    };
    if (JSON.stringify(next) === JSON.stringify(submitted)) void search.refetch();
    else setSubmitted(next);
  };

  const resetSearch = () => {
    setQ('');
    setClientId('');
    setType('');
    setCategory('');
    setSource('');
    setFrom('');
    setTo('');
    setSubmitted(null);
  };

  // 403 UNAUTHORIZED_REVIEWER: the caller holds no client-file access — a
  // plain notice, no fabricated detail. (http.ts collapses the body to a
  // plain Error, so the code is known only when the raw AxiosError reaches
  // us — the generic line below is the expected copy in that case.)
  const searchDenied =
    !preview && search.isError && (apiStatusOf(search.error) === 403 || (search.error as Error).message?.includes('UNAUTHORIZED_REVIEWER'));

  const logEntries: CaptureLogEntry[] = preview ? PREVIEW_CAPTURE_LOG : (captureLog.data ?? []);
  const results: DocumentSearchHit[] = preview ? PREVIEW_HITS : (search.data ?? []);

  return (
    <div className="search-page">
      <SectionTitle hint="Find documents you can access by name, client or upload date.">
        Search &amp; capture log
      </SectionTitle>

      <Card className="search-form-card" data-testid="search-form">
        <form className="search-form-grid" onSubmit={(event) => {
          event.preventDefault();
          handleSearch();
        }}>
          <Input label="Document name" placeholder="e.g. trial balance" value={q} onChange={(e) => setQ(e.target.value)} />
          <Select label="Client" value={clientId} onChange={(e) => setClientId(e.target.value)} disabled={clientFiles.isLoading}>
            <option value="">All clients</option>
            {Array.from(new Map((preview ? PREVIEW_CLIENTS : clientFiles.data ?? [])
              .filter((file) => file.clientId)
              .map((file) => [file.clientId, file.name.split(' \u2014 ')[0]]))).map(([id, name]) => (
              <option key={id} value={id}>{name}</option>
            ))}
          </Select>
          <Select label="Type" value={type} onChange={(e) => setType(e.target.value)}>
            <option value="">All types</option>
            <option value="Trial balance">Trial balance</option>
            <option value="Working paper">Working paper</option>
            <option value="Engagement letter">Engagement letter</option>
            <option value="Payroll summary">Payroll summary</option>
            <option value="VAT return">VAT return</option>
            <option value="Bank statement">Bank statement</option>
          </Select>
          <Select label="Category" value={category} onChange={(e) => setCategory(e.target.value)}>
            <option value="">All categories</option>
            {CATEGORY_OPTIONS.map((c) => (
              <option key={c} value={c}>
                {c}
              </option>
            ))}
          </Select>
          <Select label="Source" value={source} onChange={(e) => setSource(e.target.value)}>
            <option value="">All sources</option>
            {SOURCE_OPTIONS.map((s) => (
              <option key={s} value={s}>
                {s}
              </option>
            ))}
          </Select>
          <Input label="Uploaded from" type="date" value={from} onChange={(e) => setFrom(e.target.value)} />
          <Input label="Uploaded to" type="date" value={to} onChange={(e) => setTo(e.target.value)} />
          <div className="search-form-actions">
            <button type="button" className="search-clear" onClick={resetSearch}>Clear</button>
            <button
              type="submit"
              className="search-form-btn"
              disabled={!preview && search.isFetching}
            >
              {search.isFetching ? 'Searching…' : 'Search'}
            </button>
          </div>
        </form>
        {!preview && clientFiles.isError && (
          <ErrorNotice title="Could not load clients" message="Retry to filter by client." onRetry={() => clientFiles.refetch()} />
        )}
      </Card>

      <Card className="search-results-card" data-testid="search-results">
        <p className="search-results-title">
          {preview
            ? 'Sample results'
            : !submitted || search.isFetching || search.isError ? 'Search results'
            : `${results.length} result${results.length === 1 ? '' : 's'}`}
        </p>
        {!preview && submitted === null ? (
          <div className="search-results-empty">
            <EmptyState
              icon="🔎"
              title="No search run yet"
              description="Set the filters and press Search — captured documents will appear here."
            />
          </div>
        ) : !search.isError && !search.isFetching && results.length === 0 ? (
          <div className="search-results-empty" data-testid="empty-results">
            <EmptyState
              icon="🔎"
              title="No documents match"
              description={
                preview
                  ? 'Try a different name fragment or clear some filters.'
                  : search.data
                    ? 'Try a different name fragment or clear some filters.'
                    : 'Documents captured by uploads, connectors or bulk imports will appear here.'
              }
            />
          </div>
        ) : null}
        {!preview && search.isError ? (
          searchDenied ? (
            <div className="search-results-empty" data-testid="denied-access">
              <EmptyState
                icon="🔒"
                title="No client-file access"
                description="You need client-file access to search documents. Ask your Firm Admin to grant access to a client file."
              />
            </div>
          ) : (
            <div className="search-results-empty">
              <ErrorNotice
                title="Could not search documents"
                message={(search.error as Error).message}
                onRetry={() => search.refetch()}
              />
            </div>
          )
        ) : null}
        {!preview && search.isFetching ? (
          <div className="search-results-loading" data-testid="search-loading">
            <Spinner label="Searching…" />
          </div>
        ) : null}
        {(preview || (submitted && !search.isError)) && results.length > 0 ? (
          <div className="search-results-table">
            <div className="search-results-head">
              <span>Document</span>
              <span>Client</span>
              <span>Type</span>
              <span>Category</span>
              <span>Source</span>
              <span>Uploaded</span>
            </div>
            {results.map((hit) => {
              const cfId = clientFileId(hit);
              const nameCell = preview ? (
                <span className="search-hit-name" title="Preview — links are inert in this design frame">
                  <Art name="search.svg" className="search-hit-icon" />
                  {docDisplayName(hit.originalName) || 'Document'}
                </span>
              ) : cfId ? (
                <Link className="search-hit-name" to={`/files/${cfId}?document=${encodeURIComponent(hit.documentId)}`}>
                  <Art name="search.svg" className="search-hit-icon" />
                  {docDisplayName(hit.originalName) || 'Document'}
                </Link>
              ) : (
                <span className="search-hit-name">
                  <Art name="search.svg" className="search-hit-icon" />
                  {docDisplayName(hit.originalName) || 'Document'}
                </span>
              );
              return (
                <div className="search-hit-row" key={hit.documentId}>
                  <span className="search-hit-cell search-hit-cell-name">{nameCell}</span>
                  <span className="search-hit-cell" data-label="Client">{clientLabel(hit)}</span>
                  <span className="search-hit-cell" data-label="Type">{hit.documentType ?? '—'}</span>
                  <span className="search-hit-cell" data-label="Category">
                    {hit.category ? (
                      <Badge tone="brand" mono>
                        {hit.category}
                      </Badge>
                    ) : (
                      '—'
                    )}
                  </span>
                  <span className="search-hit-cell" data-label="Source">{hit.source ?? '—'}</span>
                  <span className="search-hit-cell" data-label="Uploaded">{fmtDate(hit.uploadedAt)}</span>
                </div>
              );
            })}
          </div>
        ) : null}
      </Card>

      <Card
        className="capture-log-card"
        heading="Capture log"
        hint="The five most recent captures you can access — uploads, connectors and bulk imports."
        data-testid="capture-log-card"
      >
        {preview ? (
          <CaptureLogRows entries={PREVIEW_CAPTURE_LOG} inert />
        ) : captureLog.isError ? (
          <div data-testid="capture-log-error">
            <ErrorNotice title="Could not load the capture log" message={(captureLog.error as Error).message} onRetry={() => captureLog.refetch()} />
          </div>
        ) : captureLog.isLoading ? (
          <div>
            <Spinner label="Loading capture log…" />
          </div>
        ) : logEntries.length === 0 ? (
          <div data-testid="capture-log-empty">
            <EmptyState icon="📥" title="No captures yet" description="Captured documents will appear here as they come in." />
          </div>
        ) : (
          <CaptureLogRows entries={logEntries} />
        )}
      </Card>

      {preview ? (
        <p className="search-preview-note">Preview — search and capture log use sample data; no backend is called.</p>
      ) : null}
    </div>
  );
}

// ── the F3.2 capture-log highlight rows ────────────────────────────────────

function CaptureLogRows({ entries, inert = false }: { entries: CaptureLogEntry[]; inert?: boolean }) {
  // The log's entries carry no clientFileId, so their names are plain text
  // in both modes (the preview's inert-links convention); `inert` just adds
  // the frame's explanatory title.
  const nameCell = (entry: CaptureLogEntry) => (
    <span className="capture-log-name" title={inert ? 'Preview — sample data, no backend' : undefined}>
      {docDisplayName(entry.originalName)}
    </span>
  );
  return (
    <div>
      {entries.map((entry) => (
        <div className="capture-log-row" key={entry.documentId}>
          <div className="capture-log-main">
            <p className="capture-log-line">
              {nameCell(entry)}
              <Badge tone={CAPTURE_TONE[entry.status] ?? 'default'}>{entry.status}</Badge>
            </p>
            <p className="capture-log-meta">
              {entry.source}
              {entry.uploadedBy ? ` · captured by ${entry.uploadedBy}` : ''} · {fmtDateTime(entry.capturedAt)}
            </p>
          </div>
        </div>
      ))}
    </div>
  );
}
