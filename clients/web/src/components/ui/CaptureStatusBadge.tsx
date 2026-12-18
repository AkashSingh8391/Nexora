// Sprint 4 — Document Capture Status visibility.
//
// Small presentational badge for the capture-workflow status the backend
// returns on document upload (PENDING / CAPTURED / FAILED). Wraps the shared
// `Badge` primitive — no new CSS, no global style changes.

import { Badge, type BadgeTone } from './Badge';

/** Status → (tone, label). Mirrors the tone convention used in AuditTable:
 *  PENDING → warning, done → success, bad → danger. Unknown/missing values
 *  fall back to a neutral default tone so they can never render as an error. */
function captureBadge(status: string | null | undefined): { tone: BadgeTone; label: string } {
  switch (status) {
    case 'PENDING':
      return { tone: 'warning', label: 'Pending capture' };
    case 'CAPTURED':
      return { tone: 'success', label: 'Captured' };
    case 'FAILED':
      return { tone: 'danger', label: 'Capture failed' };
    default:
      // Missing/blank status (e.g. a pre-Sprint-4 response) → no badge.
      if (status == null || status === '') return { tone: 'default', label: '' };
      // Unknown non-blank value → neutral fallback, show the raw value.
      return { tone: 'default', label: `Capture: ${status}` };
  }
}

export interface CaptureStatusBadgeProps {
  /** The captureStatus from a DocumentUploadResponse (may be missing). */
  status: string | null | undefined;
  className?: string;
}

/** Renders the capture-status badge for a document. Returns `null` when the
 *  status is missing or blank (nothing to display); renders a neutral badge
 *  for unknown non-blank values. */
export function CaptureStatusBadge({ status, className = '' }: CaptureStatusBadgeProps) {
  const { tone, label } = captureBadge(status);
  if (label === '') return null;
  return (
    <Badge tone={tone} className={className}>
      {label}
    </Badge>
  );
}
