// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useState } from 'react';
import { useMutation } from '@tanstack/react-query';
import { Button, Modal, Input } from '../../../components/ui';
import { filesApi, type DocumentResponse } from '../../../lib/api/files';
import { apiErrorDetail } from '../../../lib/api/error';
import { defaultTimezone, findTimezone, utcOffsetLabel, zonedWallClockToUtcMs, utcMsToZonedWallClock } from '../timezones';
import { TimezonePicker } from './TimezonePicker';

export function RetentionModal({
  cfId,
  documentId,
  doc,
  onClose,
  onDone,
}: {
  cfId: string;
  documentId: string;
  doc?: DocumentResponse;
  onClose: () => void;
  onDone: () => void;
}) {
  const [klass, setKlass] = useState('RETENTION_7YR');
  const [timezone, setTimezone] = useState(() => doc?.retentionTimezone ?? defaultTimezone());
  const [until, setUntil] = useState(() => {
    // Preserve the existing expiry when the document already has an active
    // retention; otherwise the previous default (now + 7 years).
    if (doc?.retentionUntil && new Date(doc.retentionUntil).getTime() > Date.now()) return doc.retentionUntil;
    return new Date(Date.now() + 7 * 365 * 86_400_000).toISOString();
  });
  const setMut = useMutation({
    mutationFn: () => filesApi.setRetention(cfId, documentId, klass, until, timezone),
    onSuccess: () => {
      onClose();
      onDone();
    },
  });
  const clearMut = useMutation({
    mutationFn: () => filesApi.clearRetention(cfId, documentId),
    onSuccess: () => {
      onClose();
      onDone();
    },
  });

  return (
    <Modal
      open
      onClose={onClose}
      title="Retention (delete-protection)"
      footer={
        <>
          <Button variant="ghost" loading={clearMut.isPending} onClick={() => clearMut.mutate()}>
            Lift protection
          </Button>
          <Button loading={setMut.isPending} onClick={() => setMut.mutate()}>
            Set retention
          </Button>
        </>
      }
    >
      <p className="text-sm text-slate-500 mb-3">
        A document under retention cannot be deleted or purged until the clock passes.
      </p>
      <div className="space-y-2">
        <Input value={klass} onChange={(e) => setKlass(e.target.value)} placeholder="Retention class (e.g. LEGAL_HOLD)" />
        <div>
          <label className="mb-1 block text-xs text-slate-500">Time zone (per your country / preference)</label>
          <TimezonePicker value={timezone} onChange={setTimezone} />
          <p className="mt-1 text-xs text-slate-500">
            Expiry is shown and entered in {findTimezone(timezone)?.label ?? timezone} ({utcOffsetLabel(timezone, Date.parse(until))}); the stored instant is unchanged.
          </p>
        </div>
        <div>
          <label className="mb-1 block text-xs text-slate-500">Retention expiry</label>
          <Input
            type="datetime-local"
            value={utcMsToZonedWallClock(Date.parse(until), timezone)}
            onChange={(e) => {
              if (!e.target.value) return;
              setUntil(new Date(zonedWallClockToUtcMs(e.target.value, timezone)).toISOString());
            }}
          />
        </div>
      </div>
      {setMut.error ? <p className="mt-2 text-xs text-red-600">{apiErrorDetail(setMut.error)}</p> : null}
    </Modal>
  );
}
