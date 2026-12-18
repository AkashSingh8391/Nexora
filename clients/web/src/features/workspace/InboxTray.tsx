import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import {
  filesApi,
  type InboxDocumentResponse,
  type OcrExtractionResponse,
} from '../../lib/api/files';
import { apiErrorDetail } from '../../lib/api/error';
import { OcrStatusBadge, Badge, Button } from '../../components/ui';
import { fmtDate, fmtSize, docDisplayName } from '../files/components/shared';
import { StaffHome } from './Workspace';
import './firm-dashboard.css';

/**
 * General Inbox TRAY (PRD §6.7 Mode A) — the firm's unfiled documents
 * (`client_file_id IS NULL`), newest first, from
 * `GET /api/v1/inbox/documents`. Each row shows the four-state OCR status
 * and, on expand, the EXTRACTED TEXT panel: extracted text, per-page
 * breakdown, OCR confidence and processing status/errors. While the capture
 * pipeline is still processing (PENDING / PROCESSING) the extraction query
 * polls every 5 s and stops on a terminal state (COMPLETED / FAILED), so
 * the UI refreshes automatically when OCR completes.
 *
 * Authorization is the active tenant + firm context (no client-file grant
 * applies while the document is unfiled) — the backend 404s cross-firm /
 * cross-tenant ids, and the row's OCR status re-fetches cleanly.
 */

type InboxDoc = InboxDocumentResponse;

function fmtDateTime(iso: string | null | undefined): string {
  if (!iso) return '—';
  return new Date(iso).toLocaleString(undefined, {
    day: '2-digit',
    month: 'short',
    year: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
  });
}

export function InboxTray() {
  const can = useAuthStore((s) => s.hasPermission);
  if (!can('client_file:read')) return <StaffHome />;
  return (
    <section className="fd-panel" aria-label="General inbox tray">
      <h2>General Inbox Tray</h2>
      <p className="px-[19px] py-3 text-sm leading-5 text-slate-600">
        Unfiled documents awaiting OCR, classification and client matching. Filing into a Client
        File removes the document from this tray.
      </p>
      <div className="px-[19px] pb-3">
        <InboxTrayList />
      </div>
    </section>
  );
}

function InboxTrayList() {
  const docs = useQuery({
    queryKey: ['inbox-documents'],
    queryFn: () => filesApi.inboxDocuments(),
    enabled: true,
  });
  const [openId, setOpenId] = useState<string | null>(null);

  if (docs.isError)
    return (
      <div className="space-y-2">
        <p className="text-sm text-red-600">{apiErrorDetail(docs.error)}</p>
        <Button variant="secondary" size="sm" onClick={() => void docs.refetch()}>
          Retry
        </Button>
      </div>
    );
  if (docs.isPending)
    return <p className="text-sm text-slate-500">Loading the general inbox…</p>;

  const rows: InboxDoc[] = docs.data ?? [];
  if (rows.length === 0)
    return <p className="fd-empty-line">No unfiled documents in the inbox tray.</p>;

  return (
    <ul className="divide-y divide-slate-200 border-t border-slate-200">
      {rows.map((d) => (
        <InboxTrayRow key={d.id} doc={d} open={openId === d.id} onToggle={() => setOpenId(openId === d.id ? null : d.id)} />
      ))}
    </ul>
  );
}

function InboxTrayRow({ doc, open, onToggle }: { doc: InboxDoc; open: boolean; onToggle: () => void }) {
  return (
    <li>
      <button
        type="button"
        className="flex w-full flex-col items-start gap-2 py-3 text-left hover:bg-violet-50 focus-visible:outline-violet-600 md:flex-row md:items-center md:gap-4"
        onClick={onToggle}
        aria-expanded={open}
      >
        <span className="min-w-0 w-full md:flex-1">
          <span className="block [overflow-wrap:anywhere] text-sm font-semibold text-slate-800">{docDisplayName(doc.originalName)}</span>
          <span className="mt-1 block text-xs text-slate-500">
            {fmtSize(doc.sizeBytes)} · uploaded {fmtDate(doc.uploadedAt)}
          </span>
        </span>
        <span className="flex max-w-full flex-wrap items-center gap-2 md:max-w-[45%] md:justify-end [&>*]:max-w-full [&>*]:whitespace-normal [&>*]:[overflow-wrap:anywhere]">
          <InboxMatchingBadge doc={doc} />
          <InboxOcrStatus doc={doc} />
        </span>
      </button>
      {open ? <InboxMatchingPanel doc={doc} /> : null}
      {open ? <InboxOcrPanel doc={doc} /> : null}
    </li>
  );
}

/** Row-level OCR status badge. Same queryKey as the panel below, so
 *  react-query dedups: opening the panel (which polls until terminal)
 *  keeps the badge live without a second request stream. */
function InboxOcrStatus({ doc }: { doc: InboxDoc }) {
  const q = useQuery({
    queryKey: ['inbox-extraction', doc.id],
    queryFn: () => filesApi.inboxOcrExtraction(doc.id),
    enabled: true,
    staleTime: 30_000,
    refetchInterval: (q) => {
      const s = q.state.data?.status;
      return s === 'COMPLETED' || s === 'FAILED' ? false : 5_000;
    },
  });
  if (q.data) return <OcrStatusBadge status={q.data.status} />;
  return <Badge tone="default">OCR…</Badge>;
}

/** PRD §10 — the client-matching status chip on each inbox row. Derived
 *  from REAL pipeline rows (the §10 read surface): the evaluator's decision
 *  when present (AUTO_PROCESS / UNMATCHED / AMBIGUOUS / …), else the
 *  matcher's own status, else "Pending". No mock data. */
function InboxMatchingBadge({ doc }: { doc: InboxDoc }) {
  const m = doc.matching;
  const tone: import('../../components/ui').BadgeTone = !m
    ? 'default'
    : m.confidenceDecision === 'AUTO_PROCESS'
      ? 'success'
      : m.confidenceDecision === 'UNMATCHED' || m.confidenceDecision === 'AMBIGUOUS'
        ? 'danger'
        : 'warning';
  const label = !m
    ? 'Matching pending'
    : m.confidenceDecision ?? m.matchingStatus ?? 'Matching pending';
  const suggested = m?.suggestedClientName || m?.assignedClientName || m?.finalClientName;
  return (
    <Badge tone={tone}>
      {label}
      {suggested ? ` · ${suggested}` : ''}
    </Badge>
  );
}

/** PRD §10 — the matching + review read panel: the suggested client,
 *  matching status + confidence, the extracted matching info, the
 *  evaluator's explanation / review-required reason, and (once the pipeline
 *  has a filing record) the final assigned client + final location. */
function InboxMatchingPanel({ doc }: { doc: InboxDoc }) {
  const m = doc.matching;
  if (!m)
    return (
      <p className="mt-2 text-xs text-slate-500">
        Matching pipeline has not produced a result for this document yet.
      </p>
    );

  const pct = (v: number | null) => (v == null ? '–' : `${Math.round(v * 100)}%`);
  const e = m.extracted;
  return (
    <div className="mt-2 space-y-2 rounded-md border border-slate-200 bg-white p-3 text-xs">
      <div className="flex flex-wrap items-center gap-2">
        <span className="font-medium text-slate-700">Client matching</span>
        <Badge tone="default" mono>
          {m.matchingStatus ?? '–'}
        </Badge>
        {m.classificationStatus ? (
          <Badge tone="default" mono>
            {m.classificationStatus}
          </Badge>
        ) : null}
        <span className="text-slate-500">
          match {pct(m.matchingConfidence)} · classification {pct(m.classificationConfidence)}
        </span>
        {m.confidenceDecision ? (
          <Badge
            tone={m.confidenceDecision === 'AUTO_PROCESS' ? 'success' : m.confidenceDecision === 'PROCESSING_FAILED' ? 'danger' : 'warning'}
            mono
          >
            {m.confidenceDecision}
          </Badge>
        ) : null}
      </div>

      <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
        <div>
          <div className="text-slate-400">Suggested client</div>
          <div className="font-medium text-slate-700">
            {m.suggestedClientName || m.suggestedClientId || '—'}
          </div>
        </div>
        <div>
          <div className="text-slate-400">Extracted matching info</div>
          <div className="text-slate-600">
            {[
              e?.companyName || e?.clientName,
              e?.companyRegistrationNumber && `reg ${e.companyRegistrationNumber}`,
              e?.clientReferenceNumber && `ref ${e.clientReferenceNumber}`,
              e?.postcodes.length ? e.postcodes.join(', ') : null,
              e?.emails.length ? e.emails.join(', ') : null,
            ]
              .filter(Boolean)
              .join(' · ') || '—'}
          </div>
        </div>
      </div>

      {m.explanation.length > 0 ? (
        <div>
          <div className="text-slate-400">Why</div>
          <ul className="list-disc pl-4 text-slate-600">
            {m.explanation.map((r, i) => (
              <li key={i}>{r}</li>
            ))}
          </ul>
        </div>
      ) : null}

      {m.reviewStatus ? (
        <div>
          <div className="text-slate-400">
            Review {m.reviewStatus === 'PENDING' ? 'required' : `(${m.reviewStatus})`}
            {m.assignedClientName ? ` — assigned to ${m.assignedClientName}` : ''}
          </div>
          {m.reviewReason ? <p className="text-slate-600">{m.reviewReason}</p> : null}
        </div>
      ) : null}

      {(m.filingStatus || m.finalClientName || m.finalLocation) ? (
        <div className="rounded-md border border-slate-100 bg-slate-50 p-2">
          <div className="flex flex-wrap items-center gap-2">
            <span className="text-slate-400">Final client</span>
            <span className="font-medium text-slate-700">{m.finalClientName || '—'}</span>
            {m.filingStatus ? (
              <Badge
                tone={m.filingStatus === 'FILIED' ? 'success' : m.filingStatus === 'FAILED' || m.filingStatus === 'EXCEPTION' ? 'danger' : 'default'}
                mono
              >
                {m.filingStatus}
              </Badge>
            ) : null}
          </div>
          {m.finalLocation ? (
            <div className="mt-1 text-slate-600">
              Filed to <span className="font-mono">{m.finalLocation}</span>
            </div>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}

/** The EXTRACTED TEXT panel for one inbox document: status chip,
 *  confidence, combined + per-page text, and processing / failure detail.
 *  Auto-refreshes (5 s poll) while the capture pipeline is working. */
function InboxOcrPanel({ doc }: { doc: InboxDoc }) {
  const q = useQuery({
    queryKey: ['inbox-extraction', doc.id],
    queryFn: () => filesApi.inboxOcrExtraction(doc.id),
    refetchInterval: (q) => {
      const s = q.state.data?.status;
      return s === 'COMPLETED' || s === 'FAILED' ? false : 5_000;
    },
  });

  if (q.isError)
    return (
      <div className="mt-2 space-y-2 rounded-md border border-slate-200 bg-slate-50 p-2">
        <p className="text-sm text-red-600">{apiErrorDetail(q.error)}</p>
        <Button variant="secondary" size="sm" onClick={() => void q.refetch()}>
          Retry
        </Button>
      </div>
    );
  const data: OcrExtractionResponse | undefined = q.data;
  if (!data)
    return <p className="mt-2 text-sm text-slate-500">Loading OCR status…</p>;

  return (
    <div className="mt-2 space-y-3 rounded-md border border-slate-200 bg-slate-50 p-3">
      <div className="flex items-center gap-2">
        <OcrStatusBadge status={data.status} />
        {data.status === 'COMPLETED' && data.ocrStatus === 'PARTIAL' ? (
          <span className="text-xs text-amber-600">
            ({data.failedPages ?? 0}/{data.totalPages ?? '–'} pages failed)
          </span>
        ) : null}
        {data.status === 'COMPLETED' && data.avgConfidence != null ? (
          <span className="text-xs text-slate-500">
            avg confidence {Math.round(data.avgConfidence * 100)}%
          </span>
        ) : null}
      </div>

      {data.status === 'FAILED' ? (
        <p className="text-xs text-red-600">{data.lastError || 'OCR processing failed.'}</p>
      ) : null}

      {data.status === 'COMPLETED' ? (
        <>
          {data.pages && data.pages.length > 0 ? (
            <details className="text-xs text-slate-500">
              <summary className="cursor-pointer hover:text-slate-700">
                Per-page breakdown ({data.pages.length} pages)
              </summary>
              <ul className="mt-1 space-y-1">
                {data.pages.map((p) => (
                  <li key={p.page} className="rounded-md border border-slate-200 bg-white p-1.5">
                    <div className="flex items-center justify-between">
                      <span className="font-medium text-slate-700">Page {p.page}</span>
                      <span className="text-slate-400">
                        {p.method}
                        {p.confidence != null ? ` · ${Math.round(p.confidence * 100)}%` : ''}
                      </span>
                    </div>
                    {p.error ? <p className="text-red-600">{p.error}</p> : null}
                    {p.text ? <p className="mt-0.5 whitespace-pre-wrap text-slate-600">{p.text}</p> : null}
                  </li>
                ))}
              </ul>
            </details>
          ) : null}
          <div>
            <div className="mb-1 text-xs text-slate-500">Extracted text</div>
            <pre className="max-h-80 overflow-auto rounded-md border border-slate-200 bg-white p-2 text-xs whitespace-pre-wrap text-slate-700">
              {data.combinedText || 'No extracted text.'}
            </pre>
          </div>
          {data.extractedAt ? (
            <p className="text-xs text-slate-400">Extracted {fmtDateTime(data.extractedAt)}</p>
          ) : null}
        </>
      ) : null}

      {data.status === 'PROCESSING' || data.status === 'PENDING' ? (
        <p className="text-xs text-slate-500">
          {data.enqueuedAt ? `Queued ${fmtDateTime(data.enqueuedAt)}. ` : ''}
          OCR is running on the capture pipeline — this panel updates automatically.
        </p>
      ) : null}
    </div>
  );
}
