// OCR extraction status badge — the "accessibility consumer" surface of the
// capture pipeline. Small presentational badge for the four-state OCR
// status the backend returns on GET .../documents/{id}/extraction
// (PENDING / PROCESSING / COMPLETED / FAILED). Wraps the shared `Badge`
// primitive — no new CSS, no global style changes.

import { Badge, type BadgeTone } from './Badge';

export type OcrBadgeStatus = 'PENDING' | 'PROCESSING' | 'COMPLETED' | 'FAILED';

/** Status → (tone, label). PENDING/PROCESSING → warning (work in flight),
 *  COMPLETED → success, FAILED → danger. Mirrors the CaptureStatusBadge
 *  tone convention so the two badges read consistently on a row. */
function ocrBadge(status: OcrBadgeStatus | null | undefined): { tone: BadgeTone; label: string } {
  switch (status) {
    case 'PENDING':
      return { tone: 'warning', label: 'OCR pending' };
    case 'PROCESSING':
      return { tone: 'warning', label: 'OCR processing' };
    case 'COMPLETED':
      return { tone: 'success', label: 'OCR' };
    case 'FAILED':
      return { tone: 'danger', label: 'OCR failed' };
    default:
      // Unknown value → neutral fallback, show the raw value.
      return { tone: 'default', label: status ? `OCR: ${status}` : '' };
  }
}

export interface OcrStatusBadgeProps {
  status: OcrBadgeStatus | null | undefined;
  className?: string;
}

/** Renders the OCR-status badge. Returns `null` for an unknown status
 *  (nothing to display) — callers that always have a value pass it straight. */
export function OcrStatusBadge({ status, className = '' }: OcrStatusBadgeProps) {
  const { tone, label } = ocrBadge(status);
  if (label === '') return null;
  return (
    <Badge tone={tone} className={className}>
      {label}
    </Badge>
  );
}
