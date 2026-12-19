import ArchivePicker from './ArchivePicker';
import { useEffect, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import { connectorApi, type BackfillDestination, type ConnectionStatus, type DriveOutcome } from '../../lib/api/connector';
import { filesApi } from '../../lib/api/files';
import { apiErrorDetail, apiStatusOf } from '../../lib/api/error';
import { metaFor } from './providerMeta';
import {
  Alert,
  Badge,
  Banner,
  Button,
  Card,
  ErrorNotice,
  Input,
  Modal,
  SectionTitle,
  Select,
  Spinner,
  useToast,
  EmptyState,
} from '../../components/ui';
import { Art } from '../onboarding/Onboarding';

/**
 * Sprint 5 — the Connections page (PRD §5.2 "the designed screen", §6.1–§6.8).
 *
 * What it is: the firm's document sources (the connector registry's
 * `supported()` types) with their live status (§6.5: a broken connection —
 * a failed probe, an expired or revoked token — is surfaced prominently,
 * not silently), connect / reconnect with the per-provider plain-language
 * read-only consent (§5.2), disconnect (the credential is wiped, not
 * flagged), §6.6 client-file provisioning, §6.4 event polling, the §6.7
 * source backfill into a client file (with the designed progress +
 * reconciliation view, not a generic loader) and the F5 §6.8 ZIP bulk
 * import.
 *
 * It talks ONLY to connector-service's staff facade (via `connectorApi`,
 * Bearer from the shared auth store; the tenant/firm come from the
 * verified token server-side — no tenant headers, ever).
 */

const STATUS_TONE: Record<string, 'success' | 'default' | 'danger' | 'warning'> = {
  CONNECTED: 'success',
  DISCONNECTED: 'default',
  ERROR: 'danger',
};

function fmtDate(iso: string | null | undefined): string | null {
  if (!iso) return null;
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleDateString('en-GB');
}

/** Design-preview samples (the /designs/connections frame): a connected
 *  Microsoft 365 row, a broken Xero row (the §6.5 banner shows by
 *  design), and unconnected Drive / Dropbox. No backend in preview. */
const PREVIEW_SOURCES = ['microsoft365', 'xero', 'googledrive', 'dropbox'];
const PREVIEW_STATUS: ConnectionStatus[] = [
  {
    connectionId: 'pv-1',
    sourceType: 'microsoft365',
    sourceName: 'Firm OneDrive',
    status: 'CONNECTED',
    scope: null,
    lastSyncedAt: '2026-06-12T09:30:00Z',
    lastError: null,
    createdAt: '2026-06-01T00:00:00Z',
  },
  {
    connectionId: 'pv-2',
    sourceType: 'xero',
    sourceName: 'Main Xero org',
    status: 'ERROR',
    scope: null,
    lastSyncedAt: null,
    lastError: 'Token expired — reconnect required',
    createdAt: '2026-05-20T00:00:00Z',
  },
];
const PREVIEW_CLIENT_FILES: BackfillDestination[] = [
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
];

// ── the run's designed progress + reconciliation view (§5.2 "not a
//    generic loader"; §6.8 "list pending-review and failed items") ────

function RunReport({
  outcome,
  onResume,
  resuming,
}: {
  outcome: DriveOutcome;
  /** Present when the run is still re-drivable (RUNNING / retryable
   *  failed items) — the §6.6 "resumable and retryable" affordance. */
  onResume?: () => void;
  resuming?: boolean;
}) {
  const report = outcome.report;
  // A run that has retriable pending work re-drives on a background timer
  // (the drain lane is the recovery path; this just keeps the numbers
  // live while it is).
  const polling = useQuery({
    queryKey: ['connectors', 'run-report', outcome.importId],
    enabled: report.status === 'RUNNING',
    queryFn: () => connectorApi.report(outcome.importId),
    refetchInterval: query => query.state.data && query.state.data.status !== 'RUNNING' ? false : 4000,
  });
  const live = report.status === 'RUNNING' && polling.data ? { ...outcome, report: polling.data } : outcome;
  const r = live.report;

  const counts: Array<[string, number, string]> = [
    ['Captured', r.captured, 'text-green-700'],
    ['Skipped (de-duplicated)', r.skipped, 'text-slate-600'],
    ['Filed', r.filed, r.filed > 0 ? 'text-emerald-700' : 'text-slate-600'],
    ['Pending review', r.pendingReview, r.pendingReview > 0 ? 'text-amber-700' : 'text-slate-600'],
    ['Failed', r.failed, r.failed > 0 ? 'text-red-700' : 'text-slate-600'],
    ['Pending (in-flight)', r.pending, r.pending > 0 ? 'text-amber-700' : 'text-slate-600'],
  ];
  // §8: the pipeline's per-document progress, derived server-side from the
  // documents this run captured — shown only when the report carries them
  // (old fixtures / older API responses don't).
  const pipelineReady = r.ocrCompleted != null || r.classificationCompleted != null;
  const unsupported = r.unsupported ?? 0;
  if (unsupported > 0) counts.push(['Unsupported (skipped)', unsupported, 'text-slate-600']);

  return (
    <div className="rounded-lg border border-line bg-surface-card p-4" data-testid="run-report">
      <div className="flex items-center justify-between gap-3">
        <div className="flex items-center gap-2">
          <p className="text-sm font-medium text-slate-700">
            {live.importId ? `Import ${live.importId.slice(0, 8)}…` : 'Import run'}
          </p>
          <Badge tone={r.status === 'COMPLETED' ? 'success' : r.status === 'FAILED' ? 'danger' : 'warning'}>
            {r.status}
          </Badge>
        </div>
        {onResume && (r.status === 'RUNNING' || r.status === 'FAILED') ? (
          <Button size="sm" variant="secondary" loading={resuming} onClick={onResume}>
            Resume
          </Button>
        ) : null}
      </div>

      <div className="mt-3 space-y-2 text-sm" aria-live="polite">
        <p className="break-all">Reconciliation · {r.sourceName} · {r.importId}</p>
        <progress className="w-full accent-violet-700" aria-label="Files accounted for" max={r.total || 1} value={r.captured+r.failed+r.skipped} />
        <p>{r.captured+r.failed+r.skipped} of {r.total} accounted for · Available source checksums verified during capture</p>
        {r.pending>0 && <p>Resume continues pending work without repeating completed files.</p>}
        {polling.isError && <button className="underline" onClick={()=>polling.refetch()}>Status unavailable · Retry refresh</button>}
        {(r.pendingReview>0 || r.captured>0) && <a href="/staff/review-queue" className="text-violet-700 underline">Open processing review queue</a>}
        {pipelineReady ? (
          <p>OCR completed on {r.ocrCompleted ?? 0} · classified {r.classificationCompleted ?? 0} of {r.captured} captured document{r.captured === 1 ? '' : 's'} · {unsupported} unsupported file{unsupported === 1 ? '' : 's'} skipped</p>
        ) : null}
      </div>
      <div className="mt-3 grid grid-cols-2 gap-3 sm:grid-cols-3">
        {counts.map(([label, value, tone]) => (
          <div key={label} className="rounded-md bg-surface-subtle px-3 py-2">
            <p className={`text-lg font-semibold ${tone}`}>{value}</p>
            <p className="text-[11px] uppercase tracking-wide text-slate-500">{label}</p>
          </div>
        ))}
      </div>
      <p className="mt-2 text-xs text-slate-500">
        {live.newDocuments} new document{live.newDocuments === 1 ? '' : 's'} captured in this drive · {r.total} item
        {r.total === 1 ? '' : 's'} total
      </p>

      {r.lastError ? (
        <p className="mt-2 text-xs text-red-700">{r.lastError}</p>
      ) : null}

      {r.failedItems.length > 0 ? (
        <div className="mt-3">
          <p className="text-xs font-medium text-slate-600">Failed items</p>
          <ul className="mt-1 max-h-40 space-y-1 overflow-auto">
            {r.failedItems.map((it, i) => (
              <li key={i} className="rounded bg-red-50 px-2 py-1 text-xs text-red-800">
                <span className="font-mono">{it.item}</span>
                {it.reason?.startsWith('CHECKSUM_MISMATCH') ? <span> — Checksum mismatch. File blocked. Check the source and start a new import. {it.reason.slice(19)}</span> : it.reason ? <span> — {it.reason}</span> : null}
                {it.attempts > 0 ? <span className="text-red-500"> (attempt {it.attempts})</span> : null}
              </li>
            ))}
          </ul>
        </div>
      ) : null}

      {r.skippedItems.length > 0 ? (
        <div className="mt-3">
          <p className="text-xs font-medium text-slate-600">
            Skipped items ({r.skippedItems.length}) — already captured, de-duplicated by content hash, or an unsupported format
          </p>
          <ul className="mt-1 max-h-32 space-y-1 overflow-auto">
            {r.skippedItems.map((it, i) => (
              <li key={i} className="rounded bg-slate-50 px-2 py-1 text-xs text-slate-600">
                <span className="font-mono">{it.item}</span>
                {it.reason ? <span> — {it.reason}</span> : null}
              </li>
            ))}
          </ul>
        </div>
      ) : null}
    </div>
  );
}

// ── one provider's card ─────────────────────────────────────────────────

function ProviderCard({
  captureAllowed,
  type,
  conn,
  preview,
  onConnect,
  onDisconnect,
  onBackfill,
}: {
  type: string;
  conn: ConnectionStatus | undefined;
  /** Design-preview frame: provider actions stay in this visit (no backend). */
  preview: boolean;
  onConnect: (type: string) => void;
  onDisconnect: (type: string) => void;
  captureAllowed: boolean;
  onBackfill: (type: string) => void;
}) {
  const meta = metaFor(type);
  const toast = useToast();
  const qc = useQueryClient();
  const broken = conn?.status === 'ERROR';
  // Preview keeps the buttons legible but inert (the "preview actions apply
  // only to this visit" convention the other design frames follow).
  const previewNote = () => toast.push('info', 'Preview only', 'Provider actions do not call the backend in this design frame.');

  // One shared mutation for the card's quick actions (probe / provision /
  // poll): each resolves to a {kind, title, detail} toast, and any of
  // them invalidates the status query so the badge follows.
  const act = useMutation({
    mutationFn: async (fn: () => Promise<{ kind: 'success' | 'error'; title: string; detail?: string }>) => fn(),
    onSuccess: (res) => {
      if (res.kind === 'success') toast.push('success', res.title, res.detail);
      else toast.push('error', res.title, res.detail);
      void qc.invalidateQueries({ queryKey: ['connectors', 'status'] });
      void qc.invalidateQueries({ queryKey: ['connectors', 'supported'] });
    },
  });

  const statusBadge = conn ? (
    <Badge tone={STATUS_TONE[conn.status] ?? 'default'}>{conn.status}</Badge>
  ) : (
    <Badge tone="default">DISCONNECTED</Badge>
  );

  return (
    <Card className="p-4" data-testid={`provider-card-${type}`}>
      <div className="flex items-start gap-3">
        <Art name={meta.logo} className="h-10 w-10 shrink-0 object-contain" />
        <div className="min-w-0 flex-1">
          <div className="flex flex-wrap items-center gap-2">
            <p className="text-sm font-semibold text-slate-900">{meta.name}</p>
            {statusBadge}
          </div>
          <p className="mt-0.5 text-xs text-slate-500">{meta.tagline}</p>
          {conn && conn.status !== 'DISCONNECTED' && <p className="mt-2 break-all text-sm">Source · {conn.sourceName || meta.name} / {typeof conn.scope?.root==='string' ? conn.scope.root : 'Default scope'}</p>}
          {conn?.lastSyncedAt ? (
            <p className="mt-1 text-[11px] text-slate-400">Last synced {fmtDate(conn.lastSyncedAt)}</p>
          ) : null}
          {conn?.automatic && <div className="mt-2 break-all text-sm">
            <strong>{conn.automatic.failed ? 'Automatic capture needs attention' : broken ? 'Automatic capture paused' : 'Automatic capture on'}</strong>
            <p>{conn.automatic.folders.map(f => f || 'Source root').join(', ')} → {conn.automatic.clientFileId ?? 'auto-match (staff review queue)'}</p>
            {conn.automatic.lastRun && <p>Latest import: {conn.automatic.lastRun}</p>}
            <Button size="sm" variant="secondary" disabled={act.isPending} onClick={() => act.mutate(async () => {
              try { await connectorApi.stopCapture(type); return { kind:'success', title:'Automatic capture stopped' }; }
              catch { return { kind:'error', title:'Could not stop automatic capture' }; }
            })}>Stop automatic capture</Button>
          </div>}
          {broken && conn?.lastError ? (
            <p className="mt-1 rounded bg-red-50 px-2 py-1 text-xs font-medium text-red-800" data-testid={`error-${type}`}>
              {conn.lastError}
            </p>
          ) : null}
          <p className="mt-2 text-xs text-slate-500">Read-only access</p>
        </div>
      </div>

      <div className="mt-3 flex flex-wrap gap-2">
        {conn?.status === 'CONNECTED' || broken ? (
          <>
            <Button
              size="sm"
              variant="secondary"
              loading={!preview && act.isPending}
              onClick={() =>
                preview
                  ? previewNote()
                  : act.mutate(async () => {
                      const r = await connectorApi.probe(type);
                      // §6.5: a failed probe is surfaced immediately, not
                      // hidden behind the badge — the banner above re-appears
                      // from the invalidated status query.
                      return r.status === 'ERROR'
                        ? {
                            kind: 'error' as const,
                            title: `${meta.name} connection is not working`,
                            detail: r.lastError || 'The probe failed.',
                          }
                        : {
                            kind: 'success' as const,
                            title: `${meta.name} probe OK`,
                            detail: r.lastSyncedAt ? `Last synced ${fmtDate(r.lastSyncedAt)}.` : undefined,
                          };
                    })
              }
            >
              {broken ? 'Retry connection check' : 'Probe'}
            </Button>
            <Button size="sm" variant="secondary" disabled={broken || !captureAllowed} onClick={() => onBackfill(type)}>
              Backfill {meta.name}
            </Button>
            {meta.capabilities.includes('contacts:read') ? (
              <Button
                size="sm"
                variant="ghost"
                disabled={!captureAllowed || broken}
                onClick={() =>
                  preview
                    ? previewNote()
                    : act.mutate(async () => {
                        const r = await connectorApi.provisionClients(type);
                        // §6.6: client files from the source's contact list
                        // (Xero; a clean 0 for file-only sources).
                        return {
                          kind: 'success' as const,
                          title:
                            r.clientsCreated > 0
                              ? `Created ${r.clientsCreated} client file${r.clientsCreated === 1 ? '' : 's'} from ${meta.name} contacts`
                              : `No new client files from ${meta.name} contacts`,
                          detail: 'Contact-first provisioning ran before any document backfill.',
                        };
                      })
                }
              >
                Create clients from contacts
              </Button>
            ) : null}
            {meta.capabilities.includes('events:read') ? (
              <Button
                size="sm"
                variant="ghost"
                disabled={!captureAllowed || broken}
                onClick={() =>
                  preview
                    ? previewNote()
                    : act.mutate(async () => {
                        const r = await connectorApi.pollEvents(type);
                        // §6.4: the standard connector-event poll (Xero
                        // invoice-status minimum), de-duplicated server-side.
                        return {
                          kind: 'success' as const,
                          title:
                            r.newEvents > 0
                              ? `Recorded ${r.newEvents} new ${meta.name} event${r.newEvents === 1 ? '' : 's'}`
                              : `No new ${meta.name} events`,
                        };
                      })
                }
              >
                Poll events
              </Button>
            ) : null}
            <Button size="sm" variant="ghost" onClick={() => onDisconnect(type)}>
              Disconnect
            </Button>
          </>
        ) : (
          <Button size="sm" variant="primary" aria-label={'Connect ' + meta.name} onClick={() => onConnect(type)}>
            Connect
          </Button>
        )}
      </div>
    </Card>
  );
}

// ── the connect / reconnect modal (§5.2 plain-language consent) ────────

function ConnectModal({
  type,
  conn,
  preview,
  onClose,
}: {
  type: string;
  conn: ConnectionStatus | undefined;
  /** Design-preview frame: the submit stays in this visit (no backend). */
  preview: boolean;
  onClose: () => void;
}) {
  const meta = metaFor(type);
  const toast = useToast();
  const qc = useQueryClient();
  const reconnect = !!conn;
  // Prefill from the existing connection: the connect endpoint re-writes
  // the consented scope wholesale, so a reconnect that drops the root
  // would silently re-scope the source — carry the current value forward.
  const [sourceName, setSourceName] = useState(conn?.sourceName ?? '');
  const [root, setRoot] = useState(typeof conn?.scope?.root === 'string' ? conn.scope.root : '');
  const [error, setError] = useState<string | null>(null);

  const submit = useMutation({
    mutationFn: () =>
      connectorApi.connect({
        sourceType: type,
        sourceName: sourceName.trim() || null,
        // Re-scope on reconnect: a supplied root replaces the consented
        // folder scope; providers without a root field keep their scope.
        scope: meta.fields.root ? { ...conn?.scope, root: root.trim() || undefined } : conn?.scope,
        credential: null,
      }),
    onSuccess: (r) => {
      toast.push(
        'success',
        `${meta.name} ${r.reconnected ? 'reconnected' : 'connected'}`,
        'The source is now live and can be backfilled.'
      );
      void qc.invalidateQueries({ queryKey: ['connectors'] });
      onClose();
    },
    onError: (e) => {
      const code = apiStatusOf(e);
      // 409 CONNECT_REJECTED (a scope/credential the source refused —
      // including a revoked token) and 503 CREDENTIAL_SEALING_UNAVAILABLE
      // (the deployment's sealing key is missing) get their own copy;
      // everything else shows the server message.
      setError(
        code === 409
          ? 'The source rejected this connection — check the folder / scope and that the token is still valid, then try again.'
          : code === 503
            ? 'This deployment cannot seal provider credentials right now — an administrator needs to configure the sealing key.'
            : apiErrorDetail(e)
      );
    },
  });

  return (
    <Modal
      open
      onClose={onClose}
      title={
        <span className="flex items-center gap-2">
          <Art name={meta.logo} className="h-7 w-7 object-contain" />
          {reconnect ? `Reconnect ${meta.name}` : `Connect ${meta.name}`}
        </span>
      }
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            Cancel
          </Button>
          <Button
            variant="primary"
            loading={!preview && submit.isPending}
            onClick={() =>
              preview
                ? toast.push('info', 'Preview only', 'Connecting a source does not call the backend in this design frame.')
                : submit.mutate()
            }
          >
            {reconnect ? 'Reconnect' : 'Connect'}
          </Button>
        </>
      }
    >
      {/* §5.2: each provider's plain-language READ-ONLY consent, shown at
          connect time — the skip affordance is simply "Cancel": skipping
          means the source is not connected (meta.skipNote). */}
      <Alert tone="info">{meta.consent}</Alert>
      <p className="mt-2 text-xs text-slate-400">{meta.skipNote}</p>

      <div className="mt-4 space-y-3">
        <Input
          label="Label (optional)"
          placeholder={`e.g. ${meta.name === 'Xero' ? 'Main Xero org' : meta.name + ' — primary'}`}
          value={sourceName}
          onChange={(e) => setSourceName(e.target.value)}
        />
        {meta.fields.root ? (
          <Input
            label="Folder / root (optional)"
            hint="Leave empty for the default scope; Nexora only ever reads inside it."
            placeholder="invoices"
            value={root}
            onChange={(e) => setRoot(e.target.value)}
          />
        ) : null}
        {error ? <Alert tone="error">{error}</Alert> : null}
      </div>
    </Modal>
  );
}

// ── the disconnect confirm (§"credential wiped, not flagged") ─────────

function DisconnectModal({
  type,
  preview,
  onClose,
}: {
  type: string;
  /** Design-preview frame: disconnect stays in this visit (no backend). */
  preview: boolean;
  onClose: () => void;
}) {
  const meta = metaFor(type);
  const toast = useToast();
  const qc = useQueryClient();

  const disconnect = useMutation({
    mutationFn: () => connectorApi.disconnect(type),
    onSuccess: () => {
      toast.push('success', `${meta.name} disconnected`, 'The stored credential was wiped.');
      void qc.invalidateQueries({ queryKey: ['connectors'] });
      onClose();
    },
    onError: (e) => toast.push('error', `Could not disconnect ${meta.name}`, apiErrorDetail(e)),
  });

  return (
    <Modal
      open
      onClose={onClose}
      size="sm"
      title={`Disconnect ${meta.name}?`}
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            Cancel
          </Button>
          <Button
            variant="danger"
            loading={!preview && disconnect.isPending}
            onClick={() =>
              preview
                ? toast.push('info', 'Preview only', 'Disconnecting a source does not call the backend in this design frame.')
                : disconnect.mutate()
            }
          >
            Disconnect
          </Button>
        </>
      }
    >
      <p className="text-sm text-slate-600">
        Nexora will stop reading {meta.name}. The stored credential is <strong>wiped</strong> — this is not a
        temporary pause — and no documents are captured from it until you connect again.
      </p>
    </Modal>
  );
}

// ── the backfill modal (§6.7 pull + §5.2 designed progress screen) ─────

/** The preview's designed backfill receipt (§5.2's screen "not a generic
 *  loader"): a finished run with its failed + de-duplicated items. */
function previewOutcome(type: string): DriveOutcome {
  return {
    importId: 'preview-0000',
    newDocuments: 4,
    report: {
      importId: 'preview-0000',
      sourceName: type,
      sourceKind: 'CONNECTOR_BACKFILL',
      status: 'COMPLETED',
      total: 12,
      captured: 4,
      skipped: 7,
      failed: 1,
      pending: 0,
      noPendingItems: true,
      completedAt: '2026-06-12T09:30:00Z',
      lastError: null,
      failedItems: [{ item: 'invoice:812:att-3', reason: 'source file no longer exists', attempts: 3 }],
      skippedItems: [{ item: 'files:2026-05-14-invoice.pdf', reason: 'already captured (content-hash match)' }],
    },
  } as unknown as DriveOutcome;
}

function BackfillModal({
  type,
  preview,
  onClose,
}: {
  type: string;
  /** Design-preview frame: sample destinations + the designed receipt, no
   *  backend calls. */
  preview: boolean;
  onClose: () => void;
}) {
  const meta = metaFor(type);
  const toast = useToast();
  const qc = useQueryClient();
  const [clientFileId, setClientFileId] = useState('');
  const [outcome, setOutcome] = useState<DriveOutcome | null>(null);
  const [error, setError] = useState<string | null>(null);

  const clientFiles = useQuery({
    queryKey: ['client-files', 'backfill-dest'],
    enabled: !preview,
    queryFn: () => filesApi.clientFiles(),
  });
  const files = preview ? PREVIEW_CLIENT_FILES : (clientFiles.data ?? []);

  const [selected,setSelected] = useState<string[]>([]);
  const sources = useQuery({
    queryKey: ['connectors','sources',type],
    queryFn: () => connectorApi.sources(type),
    enabled: !preview && !outcome,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });
  const folders = preview ? [{path:'Invoices',count:3}] : sources.data ?? [];
  const [automatic, setAutomatic] = useState(false);
  const chosen = folders.filter(f => selected.includes(f.path));

  const backfill = useMutation({
    // Empty = matching-driven backfill: no destination is sent, so the
    // imported items are captured unassigned and the capture pipeline files
    // each document into its matched client (or the staff review queue).
    mutationFn: () => connectorApi.backfill(type, clientFileId || null, chosen.map(f=>f.path), automatic),
    onSuccess: (out) => {
      setOutcome(out);
      void qc.invalidateQueries({queryKey:['connectors']});
      if (automatic && out.report.status === 'COMPLETED' && !out.report.failed)
        toast.push('success', 'Automatic capture enabled for the selected folders');
      else if (automatic) toast.push('error', 'Automatic capture was not enabled. Complete a successful backfill first.');
      void qc.invalidateQueries({ queryKey: ['client-files'] });
      // §6.6 "client files are created for every contact … before document
      // backfill begins" + §6.4 events: both run server-side inside the
      // same backfill pass (Xero) — the report below is the receipt.
      if (out.report.status === 'COMPLETED') {
        toast.push(
          'success',
          `Backfill of ${meta.name} completed`,
          `${out.newDocuments} new document${out.newDocuments === 1 ? '' : 's'} captured.`
        );
      } else if (out.report.status === 'FAILED') {
        toast.push('error', `Backfill of ${meta.name} finished with failures`, out.report.lastError || undefined);
      } else {
        toast.push('success', `Backfill of ${meta.name} started`, 'Re-drivable work remains — watch the run below.');
      }
    },
    onError: (e) => setError(apiErrorDetail(e)),
  });

  const resume = useMutation({
    mutationFn: () => connectorApi.resume(outcome!.importId),
    onSuccess: (out) => {
      setOutcome(out);
      if (out.report.status === 'COMPLETED') {
        toast.push('success', 'Run resumed to completion', `${out.newDocuments} new document(s) captured.`);
      }
    },
    onError: (e) => toast.push('error', 'Resume failed', apiErrorDetail(e)),
  });

  return (
    <Modal
      open
      onClose={onClose}
      title={`Backfill ${meta.name}`}
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            Close
          </Button>
          {!outcome ? (
            <Button
              variant="primary"
              loading={!preview && backfill.isPending}
              disabled={!chosen.length || sources.isFetching || sources.isError}
              onClick={() =>
                preview
                  ? setOutcome(previewOutcome(type))
                  : backfill.mutate()
              }
            >
              Start backfill
            </Button>
          ) : null}
        </>
      }
    >
      {!outcome ? (
        <div className="space-y-3">
          <p className="text-sm text-slate-600">
            Pull the existing {meta.name} documents you consented to read. Each imported document is
            matched to its client by Nexora — company name, reference numbers, email, postcode and the
            original source path — and high-confidence documents are filed automatically. Documents
            Nexora can't place with confidence land in the staff review queue for approval. Files
            already captured are de-duplicated by content hash — they are skipped, never stored twice.
          </p>
          <fieldset className="rounded-lg border border-line p-3 text-sm">
            <legend className="px-1 font-semibold">Select source folders</legend>
            {sources.isLoading ? <Spinner label="Discovering files..." /> : sources.isError ?
              <ErrorNotice title="Could not discover files" message={apiErrorDetail(sources.error)} onRetry={()=>sources.refetch()} /> :
              !folders.length ? <p>No documents in this scope. Check your connection or <button className="underline" onClick={()=>sources.refetch()}>refresh</button>.</p> :
              <div className="max-h-44 overflow-auto">
                {folders.map(({path,count})=><label className="flex items-center gap-2 py-2" key={path}>
                  <input type="checkbox" checked={selected.includes(path)} onChange={e=>setSelected(e.target.checked ? [...selected,path] : selected.filter(p=>p!==path))} />
                  <span className="flex-1 break-all">{path || 'Source root'}</span><span>{count} files</span>
                </label>)}
              </div>}
            {!preview && <label className="mt-3 flex items-start gap-2 text-sm">
              <input type="checkbox" checked={automatic} onChange={e => setAutomatic(e.target.checked)} />
              <span>Keep capturing new and updated files from these exact folders — each new file is matched
                and filed the same way as the backfill.
                This replaces any existing automatic capture for {meta.name} after a successful backfill.</span>
            </label>}
            <p className="mt-2 text-slate-600">Selected: {chosen.reduce((n,f)=>n+f.count,0)} files. Each folder includes only its direct files.</p>
          </fieldset>
          {!preview && files.length > 0 && (
            <fieldset className="rounded-lg border border-dashed border-line p-3 text-sm">
              <legend className="px-1 font-semibold text-slate-500">
                Optional — file everything into one client file
              </legend>
              <p className="mb-2 text-xs text-slate-500">
                Default: leave this empty and Nexora matches every document to its client and files
                it automatically (the rest go to the staff review queue). Choose a client file only
                when you know these files all belong to it.
              </p>
              <Select label="File into client file (skip to auto-match)" value={clientFileId} onChange={(e) => setClientFileId(e.target.value)}>
                <option value="">Auto-match each document (default)</option>
                {files.map((f) => (
                  <option key={f.id} value={f.id}>
                    {f.name}
                    {f.matterRef ? ` (${f.matterRef})` : ''}
                  </option>
                ))}
              </Select>
            </fieldset>
          )}
          {error ? <Alert tone="error">{error}</Alert> : null}
        </div>
      ) : (
        // The designed progress + reconciliation screen (§5.2): the run's
        // live numbers, its failed / skipped items, and the resume
        // affordance while re-drivable work remains.
        <div className="space-y-3">
          <RunReport
            outcome={outcome}
            onResume={preview ? undefined : resume.isPending ? undefined : () => resume.mutate()}
            resuming={!preview && resume.isPending}
          />
        </div>
      )}
    </Modal>
  );
}

// ── the F5 ZIP bulk import (§6.8) ───────────────────────────────────────

function ZipImportCard({ preview = false }: { preview?: boolean }) {
  const toast = useToast();
  const qc = useQueryClient();
  // Destination: a specific client file, OR "INBOX" = the matching-driven
  // lane (no destination — the archive is captured unassigned into the
  // firm's general inbox and the pipeline's matching + confidence
  // evaluation files each document on its own). The §6.8 "destination
  // Client File OR General Inbox" decision (V7 optional destination).
  const [clientFileId, setClientFileId] = useState('');
  const [sourceName, setSourceName] = useState('');
  const [review,setReview] = useState(false);
  const [zip, setZip] = useState<File | null>(null);
  const [outcome, setOutcome] = useState<DriveOutcome | null>(null);
  const [error, setError] = useState<string | null>(null);
  const INBOX = 'INBOX';
  const destination = clientFileId === INBOX ? null : (clientFileId || null);

  const clientFiles = useQuery({
    queryKey: ['client-files', 'zip-import-dest'],
    enabled: !preview,
    queryFn: () => filesApi.clientFiles(),
  });
  const files = preview ? PREVIEW_CLIENT_FILES : (clientFiles.data ?? []);

  const run = useMutation({
    mutationFn: () => connectorApi.importZip(zip!, destination, sourceName.trim() || undefined),
    onSuccess: (out) => {
      setOutcome(out);
      void qc.invalidateQueries({ queryKey: ['client-files'] });
      if (out.report.status === 'COMPLETED') {
        toast.push('success', 'ZIP import completed', `${out.newDocuments} new document(s) captured.`);
      } else {
        toast.push(
          out.report.status === 'FAILED' ? 'error' : 'success',
          `ZIP import ${out.report.status.toLowerCase()}`,
          out.report.lastError ?? undefined
        );
      }
    },
    onError: (e) => setError(apiErrorDetail(e)),
  });
  const resume = useMutation({
    mutationFn: () => connectorApi.resume(outcome!.importId),
    onSuccess: (out) => {
      setOutcome(out);
      toast.push('success', 'Import run resumed', `${out.newDocuments} new document(s) captured.`);
    },
    onError: (e) => toast.push('error', 'Resume failed', apiErrorDetail(e)),
  });

  // The preview receipt: the F5 card shows its designed reconciliation view
  // (same §5.2 screen language as the backfill frame) without a backend.
  const previewZipOutcome = (): DriveOutcome =>
    ({
      importId: 'preview-zip-0',
      newDocuments: 3,
      report: {
        importId: 'preview-zip-0',
        sourceName: sourceName.trim() || 'Preview ZIP',
        sourceKind: 'BULK',
        status: 'COMPLETED',
        total: 3,
        captured: 3,
        skipped: 0,
        failed: 0,
        pending: 0,
        noPendingItems: true,
        completedAt: '2026-06-12T09:30:00Z',
        lastError: null,
        failedItems: [],
        skippedItems: [],
      },
    } as unknown as DriveOutcome);

  return (
    <Card
      heading="Import archive"
      hint="Choose a client file or the general inbox, review your files and start capture. Existing content is skipped by hash."
    >
      {outcome ? (
        <RunReport
          outcome={outcome}
          onResume={preview ? undefined : resume.isPending ? undefined : () => resume.mutate()}
          resuming={!preview && resume.isPending}
        />
      ) : (
        <div className="grid gap-3 sm:grid-cols-[1fr_auto]">
          <div className="space-y-3">
            <Select
              label="Destination"
              value={clientFileId}
              onChange={(e) => setClientFileId(e.target.value)}
              disabled={clientFiles.isLoading && clientFileId !== INBOX}
            >
              <option value="" disabled>
                {clientFiles.isLoading ? 'Loading client files…' : 'Choose a destination…'}
              </option>
              <option value={INBOX}>
                General inbox (let matching decide each document)
              </option>
              {files.map((f) => (
                <option key={f.id} value={f.id}>
                  {f.name}
                  {f.matterRef ? ` (${f.matterRef})` : ''}
                </option>
              ))}
            </Select>
            <Input
              label="Source label (optional)"
              placeholder="e.g. Archive handover"
              value={sourceName}
              onChange={(e) => setSourceName(e.target.value)}
            />
            <ArchivePicker onChange={file=>{setZip(file);setError(null);}} />
            {clientFiles.isError && <ErrorNotice title="Could not load destinations" message={apiErrorDetail(clientFiles.error)} onRetry={()=>clientFiles.refetch()} />}
            {zip && <p className="break-all text-sm">{zip.name} · {(zip.size/1048576).toFixed(2)} MB</p>}
          </div>
          <div className="flex items-end">
            <Button disabled={!clientFileId || (!preview && !zip)} onClick={()=>setReview(true)}>Review import</Button>
          </div>
        </div>
      )}
      {review && <Modal open title="Review and start import" onClose={()=>{if (!run.isPending) setReview(false);}}>
        <div className="space-y-4 text-sm">
          <p className="break-all">
            {zip?.name || 'Sample archive'} → <strong>{destination ? files.find(f=>f.id===destination)?.name ?? 'General inbox' : 'General inbox'}</strong>
          </p>
          {destination ? (
            <p>Confirm that every file belongs to this client. Capture checks file integrity and skips duplicate content. Failed items appear in the reconciliation report.</p>
          ) : (
            <p>Capture every file into your general inbox. Each document runs the standard matching and classification, then auto-files when confident or waits in the review queue. Folder paths are kept as hints, not treated as the client.</p>
          )}
          {run.isPending && <Spinner label="Uploading archive and starting capture…" />}
          {error && <p role="alert" className="text-red-700">{error}</p>}
          <div className="flex justify-end gap-3">
            <Button variant="secondary" disabled={run.isPending} onClick={()=>setReview(false)}>Back</Button>
            <Button loading={run.isPending} disabled={!preview && (destination ? !files.some(f=>f.id===destination) : false)} onClick={()=>{
              setError(null);
              if(preview){setOutcome(previewZipOutcome());setReview(false);}
              else run.mutate(undefined,{onSuccess:()=>setReview(false)});
            }}>{run.isError && zip && zip.size > 8388608 ? 'Resume upload' : 'Start import'}</Button>
          </div>
        </div>
      </Modal>}
      {outcome && <div className="mt-3"><Button variant="secondary" onClick={()=>{setZip(null);setOutcome(null);setClientFileId('');setSourceName('');}}>Import another archive</Button></div>}
      {error ? (
        <p className="mt-3 text-xs text-red-700">{error}</p>
      ) : null}
    </Card>
  );
}

// ── the page ────────────────────────────────────────────────────────────

function ReportLookup({captureAllowed}: {captureAllowed:boolean}) {
  const [id,setId] = useState('');
  const [result,setResult] = useState<DriveOutcome | null>(null);
  const lookup = useMutation({
    mutationFn: async (resume: boolean) => {
      const key = id.trim();
      if (resume) return connectorApi.resume(key);
      const report = await connectorApi.report(key);
      return {importId:key,report,newDocuments:report.captured};
    },
    onSuccess: setResult,
  });
  return <details className="mt-5 rounded-xl border border-line bg-surface-card p-4">
    <summary className="cursor-pointer font-semibold">Find a previous backfill or archive report</summary>
    <form className="my-4 flex flex-wrap items-end gap-3" onSubmit={e=>{e.preventDefault();lookup.mutate(false);}}>
      <div className="min-w-0 flex-1"><Input label="Import ID" value={id} disabled={lookup.isPending} onChange={e=>{setId(e.target.value);setResult(null);lookup.reset();}} /></div>
      <Button type="submit" disabled={lookup.isPending || !/^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(id.trim())}>Open report</Button>
    </form>
    {lookup.isPending && <Spinner label="Updating report…" />}
    {lookup.isError && <p role="alert" className="text-red-700">{apiErrorDetail(lookup.error)}</p>}
    {result && <RunReport outcome={result} resuming={lookup.isPending} onResume={captureAllowed ? ()=>lookup.mutate(true) : undefined} />}
  </details>;
}

export default function ConnectionsPage({ preview = false }: { preview?: boolean }) {
  const can = useAuthStore((s) => s.hasPermission);
  const qc = useQueryClient();
  const [notice,setNotice] = useState('');
  const [inProgress,setInProgress] = useState(false);
  const allowed = !preview && can('firm:write');
  const storageKey = 'nexora.connector.signin';
  async function startConnection(type:string) {
    if (type === 'local_folder') return setConnectType(type);
    if (preview) return setNotice('Provider sign-in is available in the live workspace.');
    if (inProgress) return;
    setInProgress(true);
    setNotice('Opening ' + metaFor(type).name + ' sign-in...');
    try {
      const {url} = await connectorApi.authorize(type);
      const target = new URL(url);
      const state = target.searchParams.get('state');
      if (!state || target.protocol !== 'https:') throw new Error('Sign-in unavailable.');
      sessionStorage.setItem(storageKey,state);
      window.location.assign(target.href);
    } catch (err) {
      setInProgress(false);
      setNotice(/not set up/.test(apiErrorDetail(err)) ?
        metaFor(type).name + ' sign-in is not set up yet. Please contact your administrator.' :
        'Could not start sign-in. Please try again.');
    }
  }
  useEffect(()=>{
    if (!allowed) return;
    const params = new URLSearchParams(window.location.search);
    if (!params.has('code') && !params.has('error')) return;
    const state = params.get('state');
    const code = params.get('code');
    window.history.replaceState(window.history.state,'',window.location.pathname);
    if (!state || sessionStorage.getItem(storageKey)!==state) {
      setNotice('This sign-in has expired. Please connect again.');
      return;
    }
    sessionStorage.removeItem(storageKey);
    if (!code || params.has('error')) {
      setNotice('Sign-in cancelled. Your connections are unchanged.');
      return;
    }
    setInProgress(true);
    setNotice('Finishing sign-in...');
    connectorApi.finishAuthorization(code,state).then(()=>{
      setNotice('Sign-in complete. Check your connection status below.');
      void qc.invalidateQueries({queryKey:['connectors']});
    }).catch((error: unknown) => {
      const messages: Record<string, string> = {
        DRIVE_API_DISABLED: 'Enable the Google Drive API in the Google Cloud project that owns this OAuth client, then reconnect.',
        DRIVE_SCOPE_REQUIRED: 'Reconnect and select the permission to read your Google Drive files.',
        DRIVE_FORBIDDEN: 'Google denied Drive access. Check your Workspace app policy and Drive permissions.',
        DRIVE_CHECK_FAILED: 'Google sign-in succeeded, but Nexora could not verify Drive access.',
        OAUTH_CLIENT_INVALID: 'The provider rejected the app credentials. Ask your administrator to check the client ID and secret.',
        OAUTH_GRANT_INVALID: 'The sign-in code expired or was rejected. Start a new connection in this tab.',
        OAUTH_REDIRECT_INVALID: 'The registered callback URL does not match the connector settings.',
        OAUTH_EXCHANGE_FAILED: 'The provider rejected the sign-in exchange. Try connecting again.',
        CREDENTIAL_SEALING_UNAVAILABLE: 'Secure connection storage is unavailable. Contact your administrator.',
        CONNECT_REJECTED: 'The provider access check failed. Check your account permissions.',
        'Sign-in expired. Please connect again.': 'Sign-in expired. Please connect again.',
        'Request failed with status code 401': 'Your Nexora session expired. Sign in to Nexora again.',
      };
      const key = error instanceof Error ? error.message : '';
      setNotice(Object.prototype.hasOwnProperty.call(messages,key) ? messages[key] : 'Could not finish sign-in. Please contact your administrator.');
    })
      .finally(()=>setInProgress(false));
  },[allowed,qc]);
  const [connectType, setConnectType] = useState<string | null>(null);
  const [disconnectType, setDisconnectType] = useState<string | null>(null);
  const [backfillType, setBackfillType] = useState<string | null>(null);

  // Preview has no backend: the queries stay off and the page renders the
  // samples above (the /designs/connections frame's "by design" state).
  const supported = useQuery({
    queryKey: ['connectors', 'supported'],
    enabled: !preview && can('firm:write'),
    queryFn: () => connectorApi.supported(),
  });
  const status = useQuery({
    queryKey: ['connectors', 'status'],
    enabled: !preview && can('firm:write'),
    queryFn: () => connectorApi.status(),
  });

  const captureAllowed = preview || supported.data?.captureAllowed === true;
  const sourceTypes = preview ? PREVIEW_SOURCES : (supported.data?.sourceTypes ?? []);
  const connByType = new Map<string, ConnectionStatus>(
    ((preview ? PREVIEW_STATUS : status.data) ?? []).map((s) => [s.sourceType, s])
  );
  const broken = Array.from(connByType.values()).filter((s) => s.status === 'ERROR');

  // Preview bypasses the capability check like the other design frames
  // (the /designs routes are public; FirmDashboard does the same).
  if (!preview && !can('firm:write')) {
    return (
      <div className="max-w-4xl">
        <SectionTitle>Connections</SectionTitle>
        <Card className="mt-4">
          <EmptyState
            icon="🔒"
            title="No access"
            description="Connecting document sources is a firm-admin capability."
          />
        </Card>
      </div>
    );
  }

  return (
    <div className="max-w-4xl" data-testid="connections-page">
      <SectionTitle hint="Connect document sources and backfill their files into your client files.">
        Connections
      </SectionTitle>

      {/* §6.5: a broken connection (failed probe — an expired or revoked
          token, a scope the source no longer reaches) is surfaced
          prominently here, with the reconnect path, not just a red badge. */}
      {notice && <div role="status" className="mt-4 rounded-lg bg-violet-50 px-4 py-3 text-sm text-violet-900">{notice}</div>}
      {broken.length > 0 ? (
        <div className="mt-4 space-y-2">
          {broken.map((s) => (
            <Banner
              key={s.connectionId}
              tone="danger"
              title={`${metaFor(s.sourceType).name} connection is not working`}
              action={{ label: 'Reconnect ›', onClick: () => startConnection(s.sourceType) }}
            >
              {s.lastError || 'The last probe failed. Reconnect to restore capture.'}
            </Banner>
          ))}
        </div>
      ) : null}

      {!preview && supported.data && !captureAllowed && (
        <p role="status" className="mt-4 rounded-lg bg-amber-50 p-4 text-sm text-amber-900">
          Firm verification required. You can configure connections now. Capture, backfill and archive imports unlock after approval.
        </p>
      )}
      {status.isError && <ErrorNotice title="Could not refresh connections" message={apiErrorDetail(status.error)} onRetry={()=>status.refetch()} />}
      {supported.isError ? (
        <div className="mt-4">
          <ErrorNotice
            title="Could not load the source list"
            message={apiErrorDetail(supported.error)}
            onRetry={() => supported.refetch()}
          />
        </div>
      ) : null}

      {!preview && (supported.isLoading || status.isLoading) ? (
        <div className="mt-6">
          <Spinner label="Loading connections…" />
        </div>
      ) : sourceTypes.length === 0 ? (
        <div className="mt-6">
          <Card>
            <EmptyState
              icon="🔌"
              title="No document sources are enabled on this deployment"
              description={supported.data?.note || 'Ask your system administrator to enable a connector source type.'}
            />
          </Card>
        </div>
      ) : (
        <>
          <div className="mt-6 grid gap-4 sm:grid-cols-2">
            {sourceTypes.map((type) => (
              <ProviderCard
                key={type}
                type={type}
                conn={connByType.get(type)}
                preview={preview}
                onConnect={startConnection}
                onDisconnect={setDisconnectType}
                captureAllowed={captureAllowed}
                onBackfill={setBackfillType}
              />
            ))}
          </div>
          <div className="mt-4">
            <p className="text-xs text-slate-400">
              {preview
                ? 'Preview — provider actions stay in this design frame; no backend is called.'
                : 'Sign in with your provider to connect. You can disconnect at any time.'}
            </p>
          </div>

        </>
      )}

      {captureAllowed && <div className="mt-6"><ZipImportCard preview={preview} /></div>}
      {!preview && <ReportLookup captureAllowed={captureAllowed} />}
      {connectType ? (
        <ConnectModal type={connectType} conn={connByType.get(connectType)} preview={preview} onClose={() => setConnectType(null)} />
      ) : null}
      {disconnectType ? (
        <DisconnectModal type={disconnectType} preview={preview} onClose={() => setDisconnectType(null)} />
      ) : null}
      {captureAllowed && backfillType ? (
        <BackfillModal type={backfillType} preview={preview} onClose={() => setBackfillType(null)} />
      ) : null}
    </div>
  );
}
