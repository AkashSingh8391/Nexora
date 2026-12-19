/**
 * Sprint 3 — public share-link view (§10).
 *
 * Tenant-less: an external visitor with a link (and optional password) lands
 * here. No JWT, no workspace chrome. Resolves via /api/share/{token}, shows
 * the document metadata, offers an in-page PREVIEW for all supported types
 * (pdf / image / video / audio / docx / xlsx / pptx) behind an explicit
 * "Preview" button, and — for DOWNLOAD-permission links only — a download.
 * VIEW-only links: preview yes, download no (the Download affordance is
 * hidden AND the backend 403s a real download fetch against a VIEW link, so
 * the restriction is not cosmetic). Wrong password → generic 403 → the
 * password gate. Unknown/expired/revoked token → generic 404.
 */
import { useEffect, useState } from 'react';
import { useParams, useNavigate } from 'react-router-dom';
import { filesApi, type PublicShareInfo } from '../../lib/api/files';
import { Button, Input, Card, Badge } from '../../components/ui';
import { apiErrorDetail, apiStatusOf } from '../../lib/api/error';
import OfficePreview, { type OfficeKind } from './OfficePreview';
import { docDisplayName } from './components/shared';

function fmtSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}

/** Which viewer the bytes open in — mirrors the backend's previewTypeFor
 *  (DocumentOpsService), so the public page and the in-app workspace agree
 *  on "supported" for a given file. */
type PreviewKind = 'pdf' | 'image' | 'video' | 'audio' | OfficeKind | 'unsupported';

function previewKindOf(doc: PublicShareInfo): PreviewKind {
  const m = (doc.mimeType ?? '').toLowerCase();
  const ext = (docDisplayName(doc.originalName).split('.').pop() ?? '').toLowerCase();
  switch (true) {
    case m === 'application/pdf' || ext === 'pdf': return 'pdf';
    case m.startsWith('image/') || ['jpg', 'jpeg', 'png', 'gif', 'webp', 'bmp', 'tiff', 'tif', 'heic', 'heif'].includes(ext):
      return 'image';
    case m.startsWith('video/') || ['mp4', 'mov', 'm4v', 'webm', 'ogv'].includes(ext): return 'video';
    case m.startsWith('audio/') || ['mp3', 'wav', 'ogg', 'oga', 'm4a', 'aac', 'flac', 'opus'].includes(ext):
      return 'audio';
    case m === 'application/vnd.openxmlformats-officedocument.wordprocessingml.document' || ext === 'docx':
      return 'docx';
    case m === 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' || ext === 'xlsx' || ext === 'csv' || m === 'text/csv':
      return 'xlsx';
    case m === 'application/vnd.openxmlformats-officedocument.presentationml.presentation' ||
      m === 'application/vnd.ms-powerpoint' || ['pptx', 'ppt'].includes(ext):
      return 'pptx';
    default: return 'unsupported';
  }
}

/** Fetch the shared document's bytes (same public endpoint, download=1).
 *  Drive v2 (V28): for a FOLDER-scope link, [documentId] selects one of the
 *  folder's listed documents; absent = the first.
 *  [preview] marks an in-page view fetch — the backend answers it for a
 *  VIEW-only link (inline bytes, PREVIEW analytics) and refuses the same
 *  fetch WITHOUT this flag (403), so "View only" can't be bypassed. */
async function fetchSharedBlob(
  token: string,
  password?: string,
  documentId?: string | null,
  preview = false,
): Promise<Blob> {
  const params: Record<string, string> = { download: '1' };
  if (preview) params.preview = '1';
  if (password) params.password = password;
  if (documentId) params.documentId = documentId;
  const url = `/api/share/${encodeURIComponent(token)}?${new URLSearchParams(params)}`;
  let r = await fetch(url);
  // Fargate idle-sleep wake window: the first request on a waking task
  // 502/503s. The page (and the authenticated app) has no other retry path,
  // so retry transient statuses here with backoff before surfacing an error.
  for (let i = 0; i < 3 && (r.status === 502 || r.status === 503 || r.status === 504); i++) {
    await new Promise((res) => setTimeout(res, 800 * 2 ** i));
    r = await fetch(url);
  }
  if (!r.ok) {
    const err = new Error(`share fetch ${r.status}`) as Error & { status?: number };
    err.status = r.status;
    throw err;
  }
  return r.blob();
}

/** Drive v2 (V28): the policy-gated watermark flag (X-Share-Watermark) —
 *  rendered as a repeated, non-selectable overlay over the preview. */
function WatermarkOverlay({ text }: { text: string }) {
  return (
    <div className="fd-share-watermark" aria-hidden="true">
      {Array.from({ length: 24 }).map((_, i) => (
        <span key={i}>{text}</span>
      ))}
    </div>
  );
}

export default function ShareViewPage() {
  const { token = '' } = useParams<{ token: string }>();
  const navigate = useNavigate();
  const [password, setPassword] = useState('');
  /** The password last SUBMITTED via "Unlock" — the only value ever sent to
   *  the backend. Kept separate from the live [password] field so that typing
   *  does NOT fire a request on every keystroke (that flooded the console
   *  with 403s). Requests only re-fire when the visitor explicitly unlocks. */
  const [submittedPw, setSubmittedPw] = useState<string | null>(null);
  const [attempt, setAttempt] = useState(0);
  const [info, setInfo] = useState<PublicShareInfo | null>(null);
  const [error, setError] = useState<string | null>(null);
  /** HTTP status of [error] (0 when unknown) — drives WHICH error card
   *  renders: 403 = wrong-password gate, 404 = link unavailable. Without
   *  it the page always falls through to the generic "other error" card
   *  and shows the raw backend message. */
  const [errorStatus, setErrorStatus] = useState(0);
  /** Store the error message AND its HTTP status together so the render can
   *  branch on 403 (wrong-password gate) vs 404 (unavailable) vs other. */
  const fail = (e: unknown) => {
    setError(apiErrorDetail(e));
    setErrorStatus(apiStatusOf(e) || (e as { status?: number } | null)?.status || 0);
  };
  const [loading, setLoading] = useState(true);
  // ── Explicit-preview state (the "Preview" button) ──────────────────────────
  // Media types render as a blob URL; office types render in-browser via
  // OfficePreview. [previewBusy] covers the fetch; [previewFailed] a
  // rejected one (surfaced inline, never a broken silent view).
  const [previewUrl, setPreviewUrl] = useState<string | null>(null);
  const [officePreview, setOfficePreview] = useState<{ kind: OfficeKind; blob: Blob } | null>(null);
  const [previewBusy, setPreviewBusy] = useState(false);
  const [previewFailed, setPreviewFailed] = useState<string | null>(null);
  /** A Preview click happened for the current document — drives the
   *  "no in-page preview for this type" hint for unsupported formats
   *  (the viewer itself stays closed in that case). */
  const [previewRequested, setPreviewRequested] = useState(false);
  /** Drive v2 (V28): the document currently previewed. FOLDER-scope links
   *  list several; a DOCUMENT-scope link previews itself (info). */
  const [previewDoc, setPreviewDoc] = useState<PublicShareInfo | null>(null);
  const isFolder = info?.scope === 'FOLDER';
  const docs: PublicShareInfo[] = isFolder ? (info?.documents ?? []) : [];
  /** Recipient permission for this link: a VIEW link may only be previewed
   *  in-page — the download affordance is hidden (the backend also 403s a
   *  direct download fetch against a VIEW link). */
  const isViewOnly = ((info?.accessKind ?? 'DOWNLOAD') || 'DOWNLOAD').toUpperCase() === 'VIEW';

  // The only password value that is ever sent to the backend is the one the
  // visitor explicitly SUBMITTED. (Typing in the field must not hit the
  // network — a wrong-password link 403s every request, so per-keystroke
  // resolution would hammer the API.)
  const pw = submittedPw ?? undefined;

  // Resolve the link whenever the token, the submitted password, or an
  // explicit re-attempt (Unlock) changes — NOT on every keystroke.
  useEffect(() => {
    let live = true;
    setLoading(true);
    setError(null);
    setErrorStatus(0);
    filesApi.publicShareInfo(token, pw ?? undefined)
      .then((d) => { if (live) { setInfo(d); setError(null); setErrorStatus(0); } })
      .catch((e) => { if (live) { setInfo(null); fail(e); } })
      .finally(() => { if (live) setLoading(false); });
    return () => { live = false; };
  }, [token, pw, attempt]);

  // Picking a different document (or going back to the folder) drops the
  // previous preview so its object URL is not left behind.
  useEffect(() => {
    setPreviewUrl((u) => { if (u) URL.revokeObjectURL(u); return null; });
    setOfficePreview(null);
    setPreviewFailed(null);
    setPreviewRequested(false);
    setPreviewDoc(isFolder ? null : info);
  }, [info, isFolder]);

  /** The document the action buttons act on: the selected folder document,
   *  or the linked document itself for DOCUMENT-scope links. */
  const activeDoc: PublicShareInfo | null = isFolder ? previewDoc : info;

  /** Fetch the bytes (preview=1 → allowed for BOTH link kinds; the inline
   *  disposition keeps the browser from auto-saving them) and open the
   *  matching viewer. VIEW-only links reach this path too — that is the
   *  intended "preview but not download" behavior. */
  async function openPreview(doc: PublicShareInfo) {
    const kind = previewKindOf(doc);
    setPreviewRequested(true);
    setPreviewBusy(true);
    setPreviewFailed(null);
    setPreviewUrl((u) => { if (u) URL.revokeObjectURL(u); return null; });
    setOfficePreview(null);
    if (kind === 'unsupported') {
      setPreviewBusy(false);
      return;
    }
    try {
      const blob = await fetchSharedBlob(token, pw, isFolder ? doc.documentId : null, true);
      if (kind === 'docx' || kind === 'xlsx' || kind === 'pptx') {
        setOfficePreview({ kind, blob });
      } else {
        setPreviewUrl(URL.createObjectURL(blob));
      }
    } catch (e) {
      setPreviewFailed(apiErrorDetail(e));
    } finally {
      setPreviewBusy(false);
    }
  }

  function download(doc: PublicShareInfo) {
    return (async () => {
      setError(null);
      setErrorStatus(0);
      try {
        const blob = await fetchSharedBlob(token, pw, isFolder ? doc.documentId : null);
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = docDisplayName(doc.originalName);
        document.body.appendChild(a);
        a.click();
        a.remove();
        URL.revokeObjectURL(url);
      } catch (e) {
        fail(e);
      }
    })();
  }

  const activeKind = activeDoc ? previewKindOf(activeDoc) : 'unsupported';
  // The viewer panel opens only with REAL content (a fetched blob):
  //  - media / office: previewUrl or officePreview is set;
  //  - unsupported: nothing renders, but a preview REQUESTED shows the
  //    "no in-page preview for this type" hint.
  const previewOpen =
    activeDoc != null &&
    (previewUrl != null || officePreview != null || previewRequested);

  const status = errorStatus;

  return (
    <div className="min-h-screen bg-slate-50 py-10 px-4">
      <div className="mx-auto max-w-2xl">
        <Card>
          <div className="flex items-center gap-2 flex-wrap">
            <Badge tone="brand">{isFolder ? 'Shared folder' : 'Shared document'}</Badge>
            {info && isViewOnly && <Badge tone="info">view only</Badge>}
            {(isFolder ? docs.some((d) => d.watermarkEnabled) : !!info?.watermarkEnabled) && (
              <Badge tone="warning">watermarked</Badge>
            )}
          </div>

          {loading && !info && <p className="mt-4 text-sm text-slate-500">Loading shared document…</p>}

          {isFolder && docs.length === 0 && !previewDoc ? (
            <p className="mt-4 text-sm text-slate-500">
              This folder has no available documents right now — the sender may have moved or removed them. Ask for a new link.
            </p>
          ) : isFolder && docs.length > 0 && !previewDoc ? (
            /* ── Drive v2 (V28): FOLDER-scope link — the folder's document
               listing; pick one to preview / download ── */
            <div className="mt-4 space-y-3">
              <div>
                <h1 className="text-lg font-semibold break-words">{info.folderName ?? 'Shared folder'}</h1>
                <p className="text-sm text-slate-500">{docs.length} document{docs.length === 1 ? '' : 's'} shared by the sender</p>
              </div>
              <ul className="space-y-2">
                {docs.map((d) => (
                  <li key={d.documentId} className="rounded-md border border-slate-200 bg-white p-3 text-sm">
                    <div className="flex items-center justify-between gap-3">
                      <div className="min-w-0">
                        <p className="font-medium break-words">{docDisplayName(d.originalName)}</p>
                        <p className="text-xs text-slate-500">
                          {fmtSize(d.sizeBytes)} · version {d.version} · {d.mimeType ?? 'file'}
                        </p>
                      </div>
                      <div className="flex gap-2 shrink-0">
                        <button className="text-xs text-indigo-600 hover:underline" onClick={() => setPreviewDoc(d)}>
                          Preview
                        </button>
                        {!isViewOnly && (
                          <button className="text-xs text-slate-700 hover:underline" onClick={() => void download(d)}>
                            Download
                          </button>
                        )}
                      </div>
                    </div>
                  </li>
                ))}
              </ul>
            </div>
          ) : info ? (
            <div className="mt-4 space-y-3">
              <h1 className="text-lg font-semibold break-words">
                {isFolder && previewDoc ? docDisplayName(previewDoc.originalName) : docDisplayName(info.originalName)}
              </h1>
              <p className="text-sm text-slate-500">
                {isFolder && previewDoc ? `${fmtSize(previewDoc.sizeBytes)} · version ${previewDoc.version} · ${previewDoc.mimeType ?? 'file'}` : `${fmtSize(info.sizeBytes)} · version ${info.version} · ${info.mimeType ?? 'file'}`}
              </p>

              {(previewDoc ?? info)?.watermarkEnabled && <WatermarkOverlay text="WATERMARKED · NEXORA DECLoud" />}

              {/* ── In-page preview (opened via the Preview button) ── */}
              {previewOpen && activeDoc && (
                <div className="relative">
                  {previewUrl && activeKind === 'pdf' && (
                    <iframe
                      src={previewUrl}
                      title="Document preview"
                      className="w-full h-96 rounded-md border border-slate-200 bg-white"
                    />
                  )}
                  {previewUrl && activeKind === 'image' && (
                    <img
                      src={previewUrl}
                      alt={docDisplayName(activeDoc.originalName)}
                      className="max-w-full rounded-md border border-slate-200"
                    />
                  )}
                  {previewUrl && activeKind === 'video' && (
                    <video src={previewUrl} controls className="w-full rounded-md bg-black" />
                  )}
                  {previewUrl && activeKind === 'audio' && (
                    <audio src={previewUrl} controls className="w-full" />
                  )}
                  {officePreview && activeDoc && (
                    <div className="mt-3">
                      <OfficePreview blob={officePreview.blob} kind={officePreview.kind} fileName={docDisplayName(activeDoc.originalName)} />
                    </div>
                  )}
                  {previewBusy && <p className="text-sm text-slate-500">Loading preview…</p>}
                  {previewFailed && (
                    <p className="text-sm text-red-600" role="alert">{previewFailed}</p>
                  )}
                  {activeKind === 'unsupported' && (
                    <p className="text-sm text-slate-500">
                      No in-page preview is available for this file type{activeDoc.mimeType ? ` (${activeDoc.mimeType})` : ''}.
                      {!isViewOnly && ' Use Download to get the file.'}
                    </p>
                  )}
                </div>
              )}

              <div className="flex gap-2 flex-wrap items-center">
                {activeDoc && (
                  <Button onClick={() => void openPreview(activeDoc)} disabled={previewBusy} className="mr-auto">
                    {previewBusy ? 'Loading…' : previewOpen ? 'Preview again' : 'Preview'}
                  </Button>
                )}
                {!isViewOnly && activeDoc && (
                  <Button onClick={() => void download(activeDoc)} disabled={isFolder && !previewDoc}>
                    {isFolder && !previewDoc ? 'Pick a document to download' : 'Download'}
                  </Button>
                )}
                {isViewOnly && activeDoc && (
                  <p className="text-xs text-slate-500">
                    View-only link — preview is available, downloading is disabled.
                  </p>
                )}
                {isFolder && previewDoc && (
                  <Button variant="ghost" onClick={() => setPreviewDoc(null)}>
                    Back to folder
                  </Button>
                )}
              </div>

              {error && <p className="text-sm text-red-600">{error}</p>}
            </div>
          ) : null}

          {/* 403 → password gate. A visitor who has NOT typed a password yet
              only sees the generic "password-protected" line (the backend 403
              is deliberate so a probe can't confirm a password is set). After
              they submit a wrong password and 403 again, the message tightens
              to "Incorrect password" — which is safe: they're already trying. */}
          {!info && error && status === 403 && (
            <div className="mt-4">
              <p className="text-sm text-slate-600">
                {submittedPw ? 'Incorrect password.' : 'This shared document is password-protected.'}
              </p>
              <div className="mt-2 flex gap-2">
                <Input
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  placeholder="Password"
                  type="password"
                  className="max-w-xs"
                />
                <Button
                  size="sm"
                  onClick={() => {
                    // Submit the typed password (only now does it hit the
                    // backend) and force a re-check even if it's unchanged.
                    setSubmittedPw(password);
                    setAttempt((a) => a + 1);
                  }}
                >
                  Unlock
                </Button>
              </div>
            </div>
          )}

          {/* 404 → unknown / expired / revoked link (same message for all). */}
          {!info && error && status === 404 && (
            <p className="mt-4 text-sm text-slate-600">
              This shared link is not available — it may have expired, been revoked, or
              reached its download limit. Ask the sender for a new link.
            </p>
          )}

          {/* Other errors (5xx etc). */}
          {!info && error && status !== 403 && status !== 404 && (
            <p className="mt-4 text-sm text-red-600">{error}</p>
          )}
        </Card>

        <p className="mt-4 text-center text-xs text-slate-400">
          Powered by Nexora DeCloud ·{' '}
          <button className="underline" onClick={() => navigate('/')}>Home</button>
        </p>
      </div>
    </div>
  );
}
