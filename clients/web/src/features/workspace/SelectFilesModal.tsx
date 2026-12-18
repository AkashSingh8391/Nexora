import { useState, useRef, useEffect, type FormEvent, type DragEvent, type ReactNode } from 'react';
import { CaptureStatusBadge } from '../../components/ui/CaptureStatusBadge';
import { isRetryableUploadError } from '../files/useUploadBatch';
import './firm-dashboard.css';

/** Max files per upload (Figma "Sprint 3 — Upload · Ready to upload").
 *  Reaching the cap hides the "add more" dropzone + picker. */
const MAX_FILES = 10;

/** Human size for a file row in the "Ready to upload" list. */
function fmtSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}

/** Type label shown under the file name ("Spreadsheet · 248 KB"). */
function fileTypeLabel(file: File): string {
  const ext = file.name.split('.').pop()?.toLowerCase() ?? '';
  switch (ext) {
    case 'xls':
    case 'xlsx':
    case 'csv':
      return 'Spreadsheet';
    case 'pdf':
      return 'PDF document';
    case 'doc':
    case 'docx':
      return 'Word document';
    case 'ppt':
    case 'pptx':
      return 'Presentation';
    case 'zip':
    case 'rar':
    case '7z':
      return 'Archive';
    default:
      if (file.type.startsWith('image/')) return 'Image';
      if (file.type.startsWith('video/')) return 'Video';
      if (file.type.startsWith('audio/')) return 'Audio';
      return ext ? `${ext.toUpperCase()} file` : 'Document';
  }
}

interface SelectFilesModalProps {
  open: boolean;
  onClose: () => void;
  /** Modal heading for the pick step (defaults to "Select files"). */
  title?: string;
  /** Context breadcrumb, e.g. "Smith Ltd / VAT returns". */
  context?: string;
  /** HTML `accept` filter for the picker + dropzone (e.g. "video/*"). */
  accept?: string;
  /** Dropzone primary label. */
  dropLabel?: string;
  /** Dropzone secondary label. */
  dropHint?: string;
  /** Pick-step primary button label (defaults to "Choose file"). */
  primaryLabel?: string;
  /**
   * Fired when the user confirms on the "Ready to upload" step. Callers that
   * persist the upload handle the close themselves; this is where they hook in.
   */
  live?: boolean;
  onFilesSelected?: (files: File[]) => void;
  /**
   * Optional "Upload to" block rendered in the Ready step (e.g. the dashboard's
   * client + folder picker). Rendered above the helper line; callers gate the
   * confirm button via [canConfirm].
   */
  destination?: ReactNode;
  /**
   * Returns false to keep the "Upload file" confirm disabled (e.g. a client
   * file must be chosen first). Callers without a destination ignore this.
   */
  canConfirm?: () => boolean;
  /**
   * Caller-driven upload state (the REAL persistence result). When provided,
   * the modal renders the Uploading / Complete / Failed steps from this
   * instead of its synthetic progress timer, so "Uploaded" only ever shows
   * once the backend actually accepted the file — a 400/409 (e.g. the MIME
   * gate rejecting an .html) surfaces as the Failed step, not "Uploaded".
   * Omit it to keep the legacy synthetic animation (design-preview surfaces).
   */
  uploadState?: {
    status: 'uploading' | 'success' | 'error';
    progress?: number;
    error?: string;
    /**
     * Sprint 4: per-file capture status from the upload response,
     * position-matched to the selected file list. Shown as a badge on the
     * Complete step; an undefined entry (or an omitted array — legacy
     * callers / design-preview) renders no badge for that file.
     */
    captureStatuses?: (string | undefined)[];
    /**
     * Phase 1: per-file upload fractions (0–1, position-matched to the
     * selected list). Shown next to each file row on the Uploading step;
     * omit to keep the single overall bar only.
     */
    fileProgress?: number[];
  };
  /** Shown on the Failed step — re-runs the caller's persistence. */
  onRetry?: () => void;
  /**
   * Phase 1: a one-line note under the "Upload complete" heading (e.g. the
   * General Inbox Tray's "documents are being processed and will appear in
   * their Client File after classification" message). Design-preview and
   * legacy callers omit it.
   */
  completeNote?: string;
}

export default function SelectFilesModal({
  open,
  onClose,
  title = 'Select files',
  context,
  accept,
  dropLabel = 'Drop documents here',
  dropHint = 'or choose a file from your device.',
  primaryLabel = 'Choose file',
  live = false,
  onFilesSelected,
  destination,
  canConfirm,
  uploadState,
  onRetry,
  completeNote,
}: SelectFilesModalProps) {
  /** Controlled mode: the caller owns the real upload outcome (FilesPage,
   *  FirmDashboard). Legacy synthetic mode (no uploadState) is kept for
   *  design-preview surfaces where there is no backend transfer. */
  const controlled = live || uploadState != null;
  const confirming = useRef(false);
  const [step, setStep] = useState<'pick' | 'ready' | 'uploading' | 'complete'>('pick');
  const [dragOver, setDragOver] = useState(false);
  const [selected, setSelected] = useState<File[]>([]);
  /** Overall upload progress (0-100) — one bar, matching the Figma frame. */
  const [progress, setProgress] = useState(0);
  /** "Preview connection loss" pauses the progress bar (a Figma preview affordance). */
  const [paused, setPaused] = useState(false);
  const fileRef = useRef<HTMLInputElement>(null);
  const timerRef = useRef<number | null>(null);
  const pausedRef = useRef(false);

  // Always re-enter at the pick step, with the list cleared, on each open.
  useEffect(() => {
    if (open) {
      confirming.current = false;
      setStep('pick');
      setSelected([]);
      setProgress(0);
      setPaused(false);
      pausedRef.current = false;
      setDragOver(false);
    }
  }, [open]);

  // Clear the progress ticker when the modal unmounts.
  useEffect(() => {
    return () => {
      if (timerRef.current != null) window.clearInterval(timerRef.current);
    };
  }, []);

  // Once the bar reaches 100%, pause briefly then show the complete step.
  // Controlled mode skips this entirely: the outcome is the caller's REAL
  // upload result ([uploadState]), and the synthetic timer must never
  // decide "complete" on its own.
  useEffect(() => {
    if (step !== 'uploading') return;
    if (controlled) return;
    if (progress >= 100) {
      const t = window.setTimeout(() => setStep('complete'), 400);
      return () => window.clearTimeout(t);
    }
  }, [progress, step, controlled]);

  if (!open) return null;

  /** Append chosen files to the list (deduped, capped at MAX_FILES) and go to the ready step. */
  function handleFiles(list: FileList | null) {
    if (!list || list.length === 0) return;
    const picked = Array.from(list);
    const room = MAX_FILES - selected.length;
    if (room <= 0) return; // cap reached: the add-more zone is hidden anyway
    const have = new Set(selected.map((f) => f.name + f.size));
    const fresh = picked.filter((f) => !have.has(f.name + f.size)).slice(0, room);
    if (fresh.length === 0) {
      setStep('ready');
      return;
    }
    setSelected((old) => [...old, ...fresh]);
    setStep('ready');
  }

  function onDrop(e: DragEvent<HTMLDivElement>) {
    e.preventDefault();
    setDragOver(false);
    handleFiles(e.dataTransfer.files);
  }
  function onDragOver(e: DragEvent<HTMLDivElement>) {
    e.preventDefault();
    setDragOver(true);
  }
  function openPicker() {
    fileRef.current?.click();
  }
  function onFileChange(e: React.ChangeEvent<HTMLInputElement>) {
    handleFiles(e.target.files);
    if (fileRef.current) fileRef.current.value = '';
  }

  /** Deselect one file; an empty list drops back to the pick step. */
  function removeFile(file: File) {
    const next = selected.filter((f) => f !== file);
    setSelected(next);
    if (next.length === 0) setStep('pick');
  }

  /** "Upload file" on the ready step: start the Uploading state. The caller
   *  receives the files now (so it can start its own persistence). In
   *  controlled mode the caller then drives Uploading/Complete/Failed via
   *  [uploadState] with the REAL transfer result; in legacy mode the modal
   *  animates the overall progress bar on a timer before the Complete step. */
  function confirm() {
    if (selected.length === 0 || confirming.current) return;
    confirming.current = true;
    onFilesSelected?.(selected);
    if (controlled) {
      setStep('uploading');
      return;
    }
    setProgress(0);
    setPaused(false);
    pausedRef.current = false;
    setStep('uploading');
    // Animate the single progress bar toward 100 — visual progress only;
    // the real transfer is owned by the caller. The bar holds while a
    // "Preview connection loss" pause is active.
    if (timerRef.current != null) window.clearInterval(timerRef.current);
    timerRef.current = window.setInterval(() => {
      if (pausedRef.current) return;
      setProgress((cur) => {
        const next = Math.min(100, cur + 7 + Math.random() * 16);
        if (next >= 100 && timerRef.current != null) {
          window.clearInterval(timerRef.current);
          timerRef.current = null;
        }
        return next;
      });
    }, 180);
  }

  /** Toggle the Figma "Preview connection loss" pause: the bar holds where
   *  it is until resumed. */
  function togglePause() {
    pausedRef.current = !pausedRef.current;
    setPaused(pausedRef.current);
  }

  /** "Cancel" on the uploading step — aborts the visual progress and closes. */
  function cancelUpload() {
    if (timerRef.current != null) {
      window.clearInterval(timerRef.current);
      timerRef.current = null;
    }
    setSelected([]);
    onClose();
  }

  /** "Done" on the complete step — closes the modal. */
  function done() {
    setSelected([]);
    onClose();
  }

  const total = selected.length;
  const atCap = total >= MAX_FILES;

  /* ── Step: Ready to upload (Sprint 3 — Upload · Ready to upload) ─── */
  if (step === 'ready') {
    return (
      <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget) done(); }}>
        <form
          className="fd-modal fd-modal--select-files fd-modal--ready"
          onClick={(e) => e.stopPropagation()}
          onSubmit={(e: FormEvent) => e.preventDefault()}
          role="dialog"
          aria-modal="true"
          aria-label="Ready to upload"
        >
          <h3>Ready to upload</h3>
          <p className="fd-select-files-context">{context ? context : `${total} file${total === 1 ? '' : 's'} selected`}</p>

          <div className="fd-file-list">
            {selected.map((f) => (
              <div key={f.name + f.size} className="fd-file-row">
                <div className="fd-file-meta">
                  <b>{f.name}</b>
                  <p>
                    {fileTypeLabel(f)} · {fmtSize(f.size)}
                  </p>
                </div>
                <button
                  type="button"
                  className="fd-file-remove"
                  aria-label={`Remove ${f.name}`}
                  onClick={() => removeFile(f)}
                >
                  <svg width="14" height="14" viewBox="0 0 14 14" aria-hidden="true">
                    <path d="M2 2l10 10M12 2L2 12" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" />
                  </svg>
                </button>
              </div>
            ))}
          </div>

          {/* Inline "add more" dropzone — hidden once the 10-file cap is
              reached (Figma "Sprint 3 — Upload · Ready to upload"). */}
          {!atCap && (
            <div
              className={`fd-add-more ${dragOver ? 'fd-add-more--active' : ''}`}
              onDrop={onDrop}
              onDragOver={onDragOver}
              onDragLeave={() => setDragOver(false)}
              onClick={openPicker}
              role="button"
              tabIndex={0}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') openPicker();
              }}
            >
              <span className="fd-add-more-plus" aria-hidden="true">+</span>
              <p className="fd-add-more-primary">Drag and drop more documents</p>
              <p className="fd-add-more-secondary">or click to browse</p>
            </div>
          )}

          <input
            ref={fileRef}
            type="file"
            multiple
            accept={accept}
            onChange={onFileChange}
            style={{ display: 'none' }}
          />

          {/* Optional caller-supplied "Upload to" block (client + folder
              picker on the dashboard). Rendered above the helper line. */}
          {destination ? <div className="fd-destination">{destination}</div> : null}

          <div className="fd-new-client-actions">
            <button
              type="button"
              className="fd-btn fd-btn-ghost"
              onClick={() => {
                setSelected([]);
                onClose();
              }}
            >
              Cancel
            </button>
            <button
              type="submit"
              className="fd-btn fd-btn-primary fd-btn-create"
              disabled={total === 0 || (canConfirm ? !canConfirm() : false)}
              onClick={confirm}
            >
              {total === 1 ? 'Upload file' : `Upload ${total} files`}
            </button>
          </div>
        </form>
      </div>
    );
  }

  /* ── Step: Uploading / Complete / Failed ─────────────────────────
     Figma 146:303: white dialog surface (r14, stroke #d9d4e5), "Uploading"
     26 w700 #302a43, context line, lavender document card (#f4f1f9 r8),
     one full-width progress track (#e4dfee r4) with a #7652b9 fill, the
     "Uploading… NN%" label below-left, and Cancel + "Preview connection
     loss" actions right-aligned.

     In controlled mode the displayed step is driven by the caller's REAL
     upload outcome ([uploadState]) — "Uploaded"/complete is only ever
     reached when the backend accepted the file; a rejection (e.g. the
     MIME gate's 400 on an .html) renders the Failed step instead. */
  const displayStep: 'pick' | 'ready' | 'uploading' | 'complete' | 'failed' =
    controlled && step === 'uploading'
      ? uploadState?.status === 'success'
        ? 'complete'
        : uploadState?.status === 'error'
          ? 'failed'
          : 'uploading'
      : step;

  /* ── Step: Failed (controlled mode only — a rejected/failed upload) ── */
  if (displayStep === 'failed') {
    return (
      <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget) done(); }}>
        <div
          className="fd-modal fd-modal--select-files fd-modal--ready fd-modal--complete"
          role="dialog"
          aria-modal="true"
          aria-label="Upload failed"
        >
          <div className="fd-complete-check" aria-hidden="true">
            <svg width="44" height="44" viewBox="0 0 44 44">
              <circle cx="22" cy="22" r="21" fill="#fdecec" stroke="#e5484d" strokeWidth="2" />
              <path d="M15 15l14 14M29 15L15 29" fill="none" stroke="#e5484d" strokeWidth="3" strokeLinecap="round" />
            </svg>
          </div>
          <h3>Upload failed</h3>
          <p className="fd-select-files-context" role="alert">
            {uploadState?.error ?? 'The file could not be uploaded. Check the file type and try again.'}
          </p>

          <div className="fd-file-list">
            {selected.map((f) => (
              <div key={f.name + f.size} className="fd-file-row fd-file-row--failed">
                <div className="fd-file-meta">
                  <b>{f.name}</b>
                  <p>Failed</p>
                </div>
                <span className="fd-file-fail" aria-hidden="true">✕</span>
              </div>
            ))}
          </div>

          <div className="fd-new-client-actions">
            <button type="button" className="fd-btn fd-btn-lav" onClick={done}>
              Close
            </button>
            {onRetry && isRetryableUploadError(uploadState?.error) && (
              <button type="button" className="fd-btn fd-btn-primary" style={{ minWidth: 84, height: 40 }} onClick={onRetry}>
                Retry
              </button>
            )}
          </div>
        </div>
      </div>
    );
  }

  if (displayStep === 'uploading') {
    const pct = controlled
      ? Math.min(100, Math.round((uploadState?.progress ?? 0) * 100))
      : Math.min(100, Math.round(progress));
    return (
      <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget) cancelUpload(); }}>
        <div
          className="fd-modal fd-modal--select-files fd-modal--ready"
          role="dialog"
          aria-modal="true"
          aria-label="Uploading"
        >
          <h3>Uploading</h3>
          <p className="fd-select-files-context">
            {context ? context : `Uploading ${total} file${total === 1 ? '' : 's'}`}
          </p>

          {/* Selected documents — the Figma sample shows one card; multiple
              files each get a lavender row above the shared progress bar.
              Phase 1: when the caller supplies per-file fractions
              ([uploadState.fileProgress]), each row shows its own "NN%" so
              the batch's progress is readable file-by-file (the overall bar
              still tracks the batch average). */}
          <div className="fd-file-list">
            {selected.map((f, i) => {
              const perFile = uploadState?.fileProgress?.[i];
              return (
                <div key={f.name + f.size} className="fd-file-row">
                  <div className="fd-file-meta">
                    <b>{f.name}</b>
                    <p>
                      {fileTypeLabel(f)} · {fmtSize(f.size)}
                      {total > 1 && perFile != null ? (
                        <span className="fd-file-progress-pct">
                          {' '}· {Math.round(perFile * 100)}%
                        </span>
                      ) : null}
                    </p>
                  </div>
                </div>
              );
            })}
          </div>

          {/* One overall progress bar (Figma 146:309/310). */}
          <div className="fd-file-progress">
            <div
              className="fd-file-progress-track"
              role="progressbar"
              aria-valuenow={pct}
              aria-valuemin={0}
              aria-valuemax={100}
            >
              <div className="fd-file-progress-fill" style={{ width: `${pct}%` }} />
            </div>
          </div>
          <p className="fd-uploading-label">
            {paused
              ? `Paused · ${pct}%`
              : pct >= 100
                ? controlled ? 'Finishing upload...' : 'Uploaded'
                : `Uploading… ${pct}%`}
          </p>

          <div className="fd-new-client-actions">
            <button type="button" className="fd-btn fd-btn-lav" onClick={cancelUpload}>
              Cancel
            </button>
            {!controlled && (
              <button
                type="button"
                className="fd-btn fd-btn-preview"
                aria-pressed={paused}
                onClick={togglePause}
              >
                {paused ? 'Resume upload' : 'Preview connection loss'}
              </button>
            )}
          </div>
        </div>
      </div>
    );
  }

  /* ── Step: Complete ────────────────────────────────────────────────── */
  if (displayStep === 'complete') {
    return (
      <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget) done(); }}>
        <div
          className="fd-modal fd-modal--select-files fd-modal--ready fd-modal--complete"
          role="dialog"
          aria-modal="true"
          aria-label="Upload complete"
        >
          <div className="fd-complete-check" aria-hidden="true">
            <svg width="44" height="44" viewBox="0 0 44 44">
              <circle cx="22" cy="22" r="21" fill="#eefbf4" stroke="#2fbf8f" strokeWidth="2" />
              <path d="M14 22.5l5.5 5.5L30 17.5" fill="none" stroke="#2fbf8f" strokeWidth="3" strokeLinecap="round" strokeLinejoin="round" />
            </svg>
          </div>
          <h3>Upload complete</h3>
          <p className="fd-select-files-context">
            {total === 1 ? `1 file uploaded successfully.` : `${total} files uploaded successfully.`}
            {context ? ` · ${context}` : ''}
          </p>
          {completeNote ? (
            <p className="fd-complete-note" role="status">
              {completeNote}
            </p>
          ) : null}

          <div className="fd-file-list">
            {selected.map((f, i) => (
              <div key={f.name + f.size} className="fd-file-row fd-file-row--done">
                <div className="fd-file-meta">
                  <b>{f.name}</b>
                  <p>Uploaded</p>
                </div>
                {/* Sprint 4: capture-workflow status for this file (order-matched
                    to `selected`); hidden when the caller didn't supply one. */}
                <CaptureStatusBadge status={uploadState?.captureStatuses?.[i]} className="flex-none" />
                <span className="fd-file-done" aria-hidden="true">✓</span>
              </div>
            ))}
          </div>

          <div className="fd-new-client-actions">
            <button type="button" className="fd-btn fd-btn-primary fd-btn-create" onClick={done}>
              Done
            </button>
          </div>
        </div>
      </div>
    );
  }

  /* ── Step: Pick files (dropzone + picker) ──────────────────────────── */
  return (
    <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget) done(); }}>
      <form
        className="fd-modal fd-modal--select-files"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e: FormEvent) => e.preventDefault()}
        role="dialog"
        aria-modal="true"
        aria-label={title}
      >
        <h3>{title}</h3>

        {context && <p className="fd-select-files-context">{context}</p>}

        <div
          className={`fd-dropzone ${dragOver ? 'fd-dropzone--active' : ''}`}
          onDrop={onDrop}
          onDragOver={onDragOver}
          onDragLeave={() => setDragOver(false)}
          onClick={openPicker}
          role="button"
          tabIndex={0}
          onKeyDown={(e) => {
            if (e.key === 'Enter' || e.key === ' ') openPicker();
          }}
        >
          <p className="fd-dropzone-primary">{dropLabel}</p>
          <p className="fd-dropzone-secondary">{dropHint}</p>
        </div>

        <input
          ref={fileRef}
          type="file"
          multiple
          accept={accept}
          onChange={onFileChange}
          style={{ display: 'none' }}
        />

        <div className="fd-new-client-actions">
          <button type="button" className="fd-btn fd-btn-ghost" onClick={onClose}>Cancel</button>
          <button type="button" className="fd-btn fd-btn-primary fd-btn-create" onClick={openPicker}>
            {primaryLabel}
          </button>
        </div>
      </form>
    </div>
  );
}
