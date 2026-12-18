/**
 * Sprint 4 — Staff review queue state.
 *
 * The classification/filing backend does not exist yet (no review endpoints
 * in core-app). The queue starts EMPTY — no static rows — and fills up as
 * soon as the review API lands (replace this module store with a
 * react-query call and keep these shapes; the UI only reads these fields).
 */

import { useSyncExternalStore } from 'react';

export interface ReviewQueueItem {
  id: string;
  fileName: string;
  client: string;
  /** Model confidence, e.g. "81%". */
  confidence: string;
  /** Why a human must look, e.g. "Check filing folder". */
  reason: string;
  /** Confirmed document type; `undefined` = still to classify. */
  docType?: string;
  /** Destination folder the document would be filed into. */
  folder: string;
  /** Display format line, e.g. "PDF document". */
  format: string;
  /** Short chip label derived from the extension, e.g. "PDF". */
  chip: string;
}

export const reviewTypeOptions = ['Trial balance', 'Working paper'] as const;

/* ── In-memory queue (until the classification/filing API lands) ── */

/** No static rows: the queue stays empty until real review items arrive
 *  from the backend (or a test enqueues one). */
let items: ReviewQueueItem[] = [];
const listeners = new Set<() => void>();

function emit() {
  for (const l of [...listeners]) l();
}

export function setDocumentType(id: string, docType: string) {
  items = items.map((it) => (it.id === id ? { ...it, docType } : it));
  emit();
}

/** Removes the item from the queue and returns it (for the toast message). */
export function fileDocument(id: string): ReviewQueueItem | undefined {
  const target = items.find((it) => it.id === id);
  if (!target) return undefined;
  items = items.filter((it) => it.id !== id);
  emit();
  return target;
}

/** Plain (non-hook) snapshot of the current queue — for tests. */
export function getReviewQueue(): readonly ReviewQueueItem[] {
  return items;
}

/** Adds an item to the queue — used by tests until the API lands. */
export function enqueueReviewItem(item: ReviewQueueItem) {
  items = [...items, item];
  emit();
}

/** Clears the queue — used by tests. */
export function resetReviewQueue() {
  items = [];
  emit();
}

export function useReviewQueue(): ReviewQueueItem[] {
  return useSyncExternalStore(
    (cb) => {
      listeners.add(cb);
      return () => listeners.delete(cb);
    },
    () => items,
  );
}
