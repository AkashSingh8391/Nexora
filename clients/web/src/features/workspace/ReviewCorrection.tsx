/**
 * Phase 6 — Staff correction + approval + filing surface, wired to the
 * capture-service staff facade (`/api/v1/staff/documents/…`).
 *
 * These panels drop into the review-queue detail screen (`ReviewQueue.tsx`)
 * and drive the real, database-backed endpoints:
 *
 *   - MetadataCorrectionPanel  — edit the 12 correctable metadata fields,
 *     each a versioned, original-preserving correction (`/documents/{id}/corrections`);
 *                               the ORIGINAL value is shown and never overwritten.
 *   - CorrectionsHistoryPanel  — the sealed correction trail (§7: field,
 *     previous + new value, staff, timestamp, reason).
 *   - ClientAssignmentPanel    — search firm clients, view suggested +
 *     alternatives, assign/reassign an EXISTING client (never create one).
 *   - FilingStatusPanel        — filing status + final destination + retry
 *     (`/documents/{id}/filing-location`, `/documents/{id}/file`).
 *
 * All writes are backend-gated on a review capability (403 for a read-only
 * reviewer); the tenant/firm is bound from the verified JWT — the frontend
 * never sends or guesses a tenant/firm id (§7/§9 "validate ownership").
 */

import { useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useToast, Badge, Button, Input, Select } from '../../components/ui';
import { apiErrorDetail, apiStatusOf } from '../../lib/api/error';
import {
  reviewApi,
  CORRECTABLE_METADATA_FIELDS,
  type CorrectionRecord,
  type FilingLocation,
  type ReviewClassification,
  type ReviewMetadata,
  type ReviewQueueItem,
  type ClientCandidate,
} from '../../lib/api/review';

/** The firm-client search box (§4 "search existing firm clients"). Returns the
 *  firm-scoped live clients — the backend validates ownership; the UI only
 *  offers ids it was given. */
export function useFirmClients(search: string) {
  const q = useQuery({
    queryKey: ['review-queue-clients'],
    queryFn: () => reviewApi.clients(),
    retry: false,
  });
  const needle = search.trim().toLocaleLowerCase();
  return Object.entries(q.data ?? {})
    .filter(([, name]) => !needle || name.toLocaleLowerCase().includes(needle))
    .map(([id, name]) => ({ id, name }));
}

/** A single correctable field: the extracted original value shown read-only,
 *  an editable "corrected" input, and a per-field Correct action. Blank input
 *  = "leave as extracted" (the backend rejects an empty correction value). */
function MetadataField({
  docId,
  fieldKey,
  label,
  original,
  canWrite,
  reason,
  onSaved,
}: {
  docId: string;
  fieldKey: string;
  label: string;
  original: string;
  canWrite: boolean;
  reason: string;
  onSaved: () => void;
}) {
  const [value, setValue] = useState(original);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [done, setDone] = useState(false);
  const toast = useToast();

  const dirty = value.trim() !== '' && value.trim() !== original;

  async function correct() {
    if (!dirty) return;
    setBusy(true);
    setErr(null);
    try {
      await reviewApi.correct(docId, { field: fieldKey, value: value.trim(), reason: reason || null });
      setDone(true);
      toast.push('success', 'Correction saved', `${label} corrected (original preserved).`);
      onSaved();
    } catch (e) {
      setErr(apiErrorDetail(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="rq-meta-field">
      <div className="rq-meta-field-head">
        <span className="rq-meta-label">{label}</span>
        <span className="rq-meta-original" title="Extracted original (never overwritten)">
          {original || '— not extracted —'}
        </span>
      </div>
      {canWrite ? (
        <div className="rq-meta-edit">
          <Input
            value={value}
            onChange={(e) => { setValue(e.target.value); setDone(false); setErr(null); }}
            placeholder={fieldKey === 'financialYear'
              ? 'e.g. 2026/27'
              : original ? 'corrected value…' : 'value not extracted — supply one if known'}
            aria-label={`Correct ${label}`}
            className="rq-meta-input"
          />
          <Button
            variant="secondary"
            size="sm"
            disabled={!dirty || busy}
            loading={busy}
            onClick={() => void correct()}
          >
            {done ? 'Corrected' : 'Correct'}
          </Button>
        </div>
      ) : (
        <p className="rq-meta-readonly">Read-only — your role cannot record corrections.</p>
      )}
      {fieldKey === 'financialYear' ? (
        <p className="rq-meta-readonly">
          Required for the client-file year folder. Use the client’s actual tax or financial year; it is not inferred from the invoice date.
        </p>
      ) : null}
      {err ? <p className="rq-panel-error">{err}</p> : null}
    </div>
  );
}

/** §2 — the editable metadata. Prefilled from the extracted values; each field
 *  is a versioned correction (original preserved, staff + timestamp recorded). */
export function MetadataCorrectionPanel({
  documentId,
  metadata,
  canWrite,
}: {
  documentId: string;
  metadata: ReviewMetadata | null;
  canWrite: boolean;
}) {
  const qc = useQueryClient();
  const [reason, setReason] = useState('');
  const meta = metadata?.metadata ?? {};
  const orig = useMemo(() => {
    const o: Record<string, string> = {};
    for (const { key } of CORRECTABLE_METADATA_FIELDS) {
      const v = meta[key];
      o[key] = v == null ? '' : typeof v === 'object' ? JSON.stringify(v) : String(v);
    }
    return o;
  }, [meta]);

  function onSaved() {
    void qc.invalidateQueries({ queryKey: ['review-queue-corrections', documentId] });
    void qc.invalidateQueries({ queryKey: ['review-queue-metadata', documentId] });
  }

  return (
    <div className="rq-card rq-detail-card">
      <p className="rq-details-title">Metadata correction</p>
      <p className="rq-footnote">
        Correct the extracted values below. Each change is a new version — the original is preserved and
        the correction (field, value, you, timestamp, reason) is sealed into the audit trail. Leave a field
        blank to keep the extracted value; do not fill in data you do not know.
      </p>
      <Input
        value={reason}
        onChange={(e) => setReason(e.target.value)}
        placeholder="Reason (optional, sealed with each correction)"
        aria-label="Correction reason"
        className="rq-meta-reason"
      />
      <div className="rq-meta-grid">
        {CORRECTABLE_METADATA_FIELDS.map(({ key, label }) => (
          <MetadataField
            key={key}
            docId={documentId}
            fieldKey={key}
            label={label}
            original={orig[key]}
            canWrite={canWrite}
            reason={reason}
            onSaved={onSaved}
          />
        ))}
      </div>
    </div>
  );
}

/** §7 — the sealed correction history: field, previous → new, staff, when, reason. */
export function CorrectionsHistoryPanel({ documentId }: { documentId: string }) {
  const q = useQuery({
    queryKey: ['review-queue-corrections', documentId],
    queryFn: () => reviewApi.corrections(documentId),
    retry: false,
  });

  if (q.isLoading) return <p className="rq-panel-empty">Loading correction history…</p>;
  if (q.error) return <p className="rq-panel-error">{apiErrorDetail(q.error)}</p>;
  const rows: CorrectionRecord[] = q.data ?? [];
  if (rows.length === 0)
    return <p className="rq-panel-empty">No corrections recorded yet for this document.</p>;

  return (
    <div className="rq-card rq-detail-card">
      <p className="rq-details-title">Correction history</p>
      <div className="rq-corrections">
        {rows.map((r, i) => (
          <div key={`${r.field}-${r.version}-${i}`} className="rq-corr-row">
            <div className="rq-corr-top">
              <span className="rq-corr-field">{r.field}</span>
              <Badge tone="default" mono>
                v{r.version}
              </Badge>
            </div>
            <div className="rq-corr-values">
              <span className="rq-corr-orig" title="Original (previous) value">
                {r.originalValue ?? '—'}
              </span>
              <span aria-hidden className="rq-corr-arrow">→</span>
              <span className="rq-corr-new">{r.correctedValue}</span>
            </div>
            <div className="rq-corr-meta">
              <span>by {r.correctedBy}</span>
              {r.correctedAt ? <span>· {new Date(r.correctedAt).toLocaleString('en-GB')}</span> : null}
              {r.reason ? <span>· {r.reason}</span> : null}
            </div>
          </div>
        ))}
      </div>
    </div>
  );
}

/** §4 — client assignment: search the firm's live clients, view the suggested +
 *  alternatives, assign / reassign an EXISTING client. Never creates one.
 *  The assignment is a CORRECTED decision (client-only) sealed via `/decision`. */
export function ClientAssignmentPanel({
  documentId,
  item,
  cls,
  clientNames,
  onAssigned,
  canWrite,
}: {
  documentId: string;
  item: ReviewQueueItem;
  cls: ReviewClassification | null;
  clientNames: Record<string, string>;
  onAssigned: () => void;
  canWrite: boolean;
}) {
  const [search, setSearch] = useState('');
  const [assigned, setAssigned] = useState('');
  const [confirming, setConfirming] = useState(false);
  const firmClients = useFirmClients(search);
  const toast = useToast();
  const current = item.assignedClientId ?? item.suggestedClientId ?? '';

  const alternatives: ClientCandidate[] = cls?.clientMatching?.candidates ?? [];

  const mu = useMutation({
    mutationFn: (clientId: string) =>
      reviewApi.decide(documentId, { decision: 'CORRECTED', assignedClientId: clientId || null }),
    onSuccess: async () => {
      try {
        const filing = await reviewApi.filingLocation(documentId);
        if (filing.status === 'FILIED') {
          toast.push('success', 'Document filed', `Moved to ${filing.finalFolderPath || 'the assigned Client File'}.`);
        } else if (filing.status === 'EXCEPTION') {
          toast.push('info', 'Document assigned to client', 'Moved into the Client File root; filing metadata needs follow-up.');
        } else if (filing.status === 'FAILED') {
          toast.push('error', 'Document assignment needs attention', filing.lastError || 'The file could not be moved to this Client File.');
        } else {
          toast.push('success', 'Client assigned', 'The filing client was recorded (no new client created).');
        }
      } catch {
        toast.push('success', 'Client assigned', 'The filing client was recorded (no new client created).');
      }
      setConfirming(false);
      onAssigned();
    },
    onError: (e: unknown) => toast.push('error', 'Could not assign the client', apiErrorDetail(e)),
  });

  const options = useMemo(() => {
    // The firm's live clients (search results) + any suggested/alternative not in the list.
    const seen = new Set<string>();
    const list: { id: string; name: string; tag?: string }[] = [];
    firmClients.forEach((c) => { seen.add(c.id); list.push({ id: c.id, name: c.name }); });
    alternatives.forEach((a) => {
      if (!seen.has(a.id)) list.push({ id: a.id, name: a.name, tag: 'suggested' });
    });
    if (item.suggestedClientId && !seen.has(item.suggestedClientId))
      list.push({ id: item.suggestedClientId, name: clientNames[item.suggestedClientId] ?? item.suggestedClientId, tag: 'suggested' });
    return list;
  }, [firmClients, alternatives, item.suggestedClientId, clientNames]);

  return (
    <div className="rq-card rq-detail-card">
      <p className="rq-details-title">Client assignment</p>
      <p className="rq-footnote">
        Assign or reassign an <b>existing</b> client of this firm. No client is ever created by a correction.
        {alternatives.length > 0 ? ` ${alternatives.length} alternative match${alternatives.length === 1 ? '' : 'es'} were found by the pipeline.` : ''}
      </p>

      <div className="rq-client-assign">
        <Input
          value={search}
          onChange={(e) => setSearch(e.target.value)}
          placeholder="Search this firm's clients…"
          aria-label="Search firm clients"
          className="rq-client-search"
        />
        <div className="rq-client-assign-grid">
          <div>
            <label className="rq-filter-label">Suggested client</label>
            <p className="rq-client-val">
              {item.suggestedClientId ? clientNames[item.suggestedClientId] ?? item.suggestedClientId : '— none —'}
            </p>
          </div>
          <div>
            <label className="rq-filter-label">Currently assigned</label>
            <p className="rq-client-val">
              {current ? clientNames[current] ?? current : '— unassigned —'}
            </p>
          </div>
        </div>

        {canWrite ? (
          <>
            <div className="rq-client-pick">
              <Select
                value={assigned}
                onChange={(e) => { setAssigned(e.target.value); setConfirming(false); }}
                aria-label="Assign an existing client"
              >
                <option value="">
                  {current ? `Keep ${clientNames[current] ?? current}` : 'Choose a client to assign…'}
                </option>
                {options.map((o) => (
                  <option key={o.id} value={o.id}>
                    {o.name}{o.id === item.suggestedClientId ? '  (suggested)' : o.tag === 'suggested' ? '  (alternative)' : ''}
                  </option>
                ))}
              </Select>
              <Button
                variant="secondary"
                size="sm"
                disabled={assigned === '' || assigned === current || mu.isPending}
                loading={mu.isPending}
                onClick={() => setConfirming(true)}
              >
                Assign client
              </Button>
            </div>
            <p className="rq-footnote">
              Confirming records a CORRECTED decision for this client — it is sealed into the audit trail and
              cannot be silently undone.
            </p>
          </>
        ) : (
          <p className="rq-readonly-note">Read-only — your role can view but not assign clients.</p>
        )}
      </div>

      {confirming && (
        <div className="rq-reject-card">
          <p className="rq-details-title">Assign client {clientNames[assigned] ?? assigned}?</p>
          <p className="rq-footnote">
            This seals a CORRECTED decision for {item.originalFilename ?? documentId}. The original suggestion is
            preserved in the correction/audit trail.
          </p>
          <div className="rq-actions">
            <button type="button" className="rq-btn-ghost" onClick={() => setConfirming(false)}>
              Cancel
            </button>
            <button
              type="button"
              className="rq-btn-ghost rq-reject-confirm"
              onClick={() => mu.mutate(assigned)}
            >
              Confirm assignment
            </button>
          </div>
        </div>
      )}
    </div>
  );
}

/** Phase 7 §8 — filing status + final destination + retry. Read-only unless the
 *  reviewer has a write capability; the placement itself is the auto-file
 *  switch / an authorized trigger, never a UI move of the object. */
export function FilingStatusPanel({
  documentId,
  canWrite,
  clientName,
}: {
  documentId: string;
  canWrite: boolean;
  clientName?: string;
}) {
  const qc = useQueryClient();
  const q = useQuery({
    queryKey: ['review-queue-filing', documentId],
    queryFn: () => reviewApi.filingLocation(documentId),
    retry: false,
    // a 404 = "no filing record yet" — treat as an empty state, not an error.
    throwOnError: false,
  });
  const toast = useToast();

  const mu = useMutation({
    mutationFn: () => reviewApi.fileDocument(documentId, 'STAFF_ASSISTED'),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: ['review-queue-filing', documentId] });
      toast.push('success', 'Filing triggered', 'Placement was requested for this document.');
    },
    onError: (e: unknown) => toast.push('error', 'Could not trigger filing', apiErrorDetail(e)),
  });

  let loc: FilingLocation | null = null;
  // a 404 = "no filing record yet" — treat as an empty state, not an error.
  const is404 = apiStatusOf(q.error) === 404;
  if (!q.error || !is404) loc = q.data ?? null;

  return (
    <div className="rq-card rq-detail-card">
      <p className="rq-details-title">Filing status</p>
      {q.isLoading ? (
        <p className="rq-panel-empty">Loading filing record…</p>
      ) : q.error && !is404 ? (
        <p className="rq-panel-error">{apiErrorDetail(q.error)}</p>
      ) : !loc || loc.status === 'NOT_STARTED' ? (
        <p className="rq-panel-empty">No filing record yet — this document has not been approved for filing.</p>
      ) : (
        <div className="rq-filing">
          <div className="rq-filing-status">
            <span>
              <Badge tone={loc.status === 'FILIED' ? 'success' : loc.status === 'FAILED' ? 'danger' : 'warning'}>
                Filing {loc.status}
              </Badge>
            </span>
            {loc.method ? <Badge tone="default" mono>{loc.method}</Badge> : null}
          </div>
          <dl className="rq-kv">
            <div>
              <dt className="text-xs text-slate-500">Final folder</dt>
              <dd className="text-sm text-slate-800 break-words">
                {loc.finalFolderPath
                  ? [clientName, loc.finalFolderPath].filter(Boolean).join(' / ')
                  : loc.finalFolderId ?? '—'}
              </dd>
            </div>
            <div>
              <dt className="text-xs text-slate-500">Financial year</dt>
              <dd className="text-sm text-slate-800">{loc.financialYear ?? '—'}</dd>
            </div>
            <div>
              <dt className="text-xs text-slate-500">Filed at</dt>
              <dd className="text-sm text-slate-800">
                {loc.filedAt ? new Date(loc.filedAt).toLocaleString('en-GB') : '—'}
              </dd>
            </div>
            <div>
              <dt className="text-xs text-slate-500">Source (original)</dt>
              <dd className="text-xs text-slate-500 break-all">{loc.originalStorageKey ?? '—'}</dd>
            </div>
          </dl>
          {loc.lastError ? <p className="rq-panel-error">Last error: {loc.lastError}</p> : null}
          {canWrite && loc.status !== 'FILIED' ? (
            <div className="rq-actions">
              <Button variant="secondary" size="sm" loading={mu.isPending} onClick={() => mu.mutate()}>
                {loc.status === 'FAILED' ? 'Retry filing' : 'File now'}
              </Button>
            </div>
          ) : null}
        </div>
      )}
    </div>
  );
}
