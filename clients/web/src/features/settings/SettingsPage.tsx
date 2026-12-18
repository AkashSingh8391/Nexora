import { useState } from 'react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import { SectionTitle, Card, Badge, roleTone, Button, Input } from '../../components/ui';
import { filesApi } from '../../lib/api/files';
import { apiErrorDetail } from '../../lib/api/error';

export default function SettingsPage() {
  const user = useAuthStore((s) => s.user);
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canWriteFirm = hasPermission('firm:write');

  return (
    <div>
      <SectionTitle hint="Firm configuration and team access.">Settings</SectionTitle>

      <Card className="mt-4">
        <div className="flex items-center justify-between">
          <div>
            <p className="text-sm font-medium text-slate-700">Active role</p>
            <p className="text-xs text-slate-500">Permissions are evaluated server-side on every request.</p>
          </div>
          {user ? <Badge tone={roleTone(user.roleName)}>{user.roleName}</Badge> : null}
        </div>

        <div className="mt-4 space-y-2">
          <PermissionRow label="Manage firm details" perm="firm:write" has={hasPermission} />
          <PermissionRow label="Manage team members" perm="user:manage" has={hasPermission} />
        </div>
      </Card>

      {/* ── Drive v2 (V28): firm-level drive / sharing / retention settings ── */}
      <DriveSettingsCard canWrite={canWriteFirm} />
    </div>
  );
}

/**
 * Firm-level drive settings: recycle-bin recovery window, storage quota,
 * share-watermark default and the share-link expiry ceiling. Reads are
 * firm:read; writes firm:write. Every value is optional — an untouched
 * field keeps its current value (a partial update, server-side COALESCE).
 */
function DriveSettingsCard({ canWrite }: { canWrite: boolean }) {
  const qc = useQueryClient();
  const settings = useQuery({
    queryKey: ['firm-settings'],
    queryFn: filesApi.firmSettings,
    enabled: canWrite,
    retry: false,
  });

  const s = settings.data;
  const [recoveryDays, setRecoveryDays] = useState<string>('');
  const [quotaMB, setQuotaMB] = useState<string>('');
  const [expiryDays, setExpiryDays] = useState<string>('');
  const [watermark, setWatermark] = useState<boolean | null>(null);

  const save = useMutation({
    mutationFn: () =>
      filesApi.updateFirmSettings({
        recycleBinRecoveryDays: recoveryDays ? Number(recoveryDays) : undefined,
        storageQuotaBytes: quotaMB !== '' ? Math.round(Number(quotaMB) * 1024 * 1024) : undefined,
        shareLinkMaxExpiryDays: expiryDays ? Number(expiryDays) : undefined,
        shareWatermarkEnabled: watermark ?? undefined,
      }),
    onSuccess: (updated) => {
      qc.setQueryData(['firm-settings'], updated);
      setRecoveryDays('');
      setQuotaMB('');
      setExpiryDays('');
      setWatermark(null);
    },
  });

  if (!canWrite) return null;

  return (
    <Card className="mt-4">
      <div>
        <p className="text-sm font-medium text-slate-700">Smart Drive settings</p>
        <p className="text-xs text-slate-500">Recovery window, storage quota, sharing — apply to the whole firm.</p>
      </div>

      {settings.isLoading ? (
        <p className="mt-3 text-sm text-slate-400">Loading settings…</p>
      ) : settings.error ? (
        <p className="mt-3 text-sm text-red-600">{apiErrorDetail(settings.error)}</p>
      ) : s ? (
        <div className="mt-4 grid gap-4 sm:grid-cols-2">
          {/* Recovery window */}
          <div>
            <p className="text-xs font-medium uppercase tracking-wide text-slate-400">Recycle bin recovery</p>
            <p className="mt-1 text-sm text-slate-700">
              Deleted documents stay restorable for <strong>{s.recycleBinRecoveryDays} days</strong>.
            </p>
            <p className="text-xs text-slate-400">Inside the window, non-retained purges are refused.</p>
            <Input
              className="mt-2 w-32"
              type="number"
              min={1}
              max={365}
              value={recoveryDays}
              onChange={(e) => setRecoveryDays(e.target.value)}
              placeholder={`${s.recycleBinRecoveryDays} days`}
              disabled={!canWrite}
            />
          </div>

          {/* Storage quota */}
          <div>
            <p className="text-xs font-medium uppercase tracking-wide text-slate-400">Storage quota</p>
            <p className="mt-1 text-sm text-slate-700">
              {s.storageQuotaBytes > 0 ? (
                <>Firm limit: <strong>{(s.storageQuotaBytes / 1024 / 1024 / 1024).toFixed(1)} GB</strong></>
              ) : (
                <>No limit (unlimited)</>
              )}
            </p>
            <Input
              className="mt-2 w-32"
              type="number"
              min={0}
              value={quotaMB}
              onChange={(e) => setQuotaMB(e.target.value)}
              placeholder={`${s.storageQuotaBytes > 0 ? (s.storageQuotaBytes / 1024 / 1024 / 1024).toFixed(0) + ' MB (GB)' : '0 = no limit'}`}
              disabled={!canWrite}
            />
          </div>

          {/* Share-link expiry ceiling */}
          <div>
            <p className="text-xs font-medium uppercase tracking-wide text-slate-400">Share link expiry ceiling</p>
            <p className="mt-1 text-sm text-slate-700">
              {s.shareLinkMaxExpiryDays ? (
                <>Links may live at most <strong>{s.shareLinkMaxExpiryDays} days</strong>.</>
              ) : (
                <>Links never expire by default.</>
              )}
            </p>
            <Input
              className="mt-2 w-32"
              type="number"
              min={1}
              max={3650}
              value={expiryDays}
              onChange={(e) => setExpiryDays(e.target.value)}
              placeholder={s.shareLinkMaxExpiryDays ? `${s.shareLinkMaxExpiryDays} days` : 'blank = no ceiling'}
              disabled={!canWrite}
            />
          </div>

          {/* Share watermark default */}
          <div>
            <p className="text-xs font-medium uppercase tracking-wide text-slate-400">Share watermark</p>
            <p className="mt-1 text-sm text-slate-700">
              Shared views {s.shareWatermarkEnabled ? 'are' : 'are not'} watermarked by default.
            </p>
            <div className="mt-2 flex items-center gap-2">
              <button
                className={`rounded-md border px-3 py-1 text-xs ${
                  watermark === true ? 'border-indigo-500 bg-indigo-50 text-indigo-700' : 'border-slate-300 text-slate-600'
                }`}
                onClick={() => setWatermark(true)}
              >
                On
              </button>
              <button
                className={`rounded-md border px-3 py-1 text-xs ${
                  watermark === false ? 'border-indigo-500 bg-indigo-50 text-indigo-700' : 'border-slate-300 text-slate-600'
                }`}
                onClick={() => setWatermark(false)}
              >
                Off
              </button>
            </div>
          </div>
        </div>
      ) : (
        <p className="mt-3 text-sm text-slate-400">No settings available.</p>
      )}

      {canWrite && (recoveryDays || quotaMB !== '' || expiryDays || watermark != null) ? (
        <div className="mt-4 flex items-center gap-3">
          <Button size="sm" loading={save.isPending} onClick={() => save.mutate()}>
            Save changes
          </Button>
          {save.error ? <span className="text-xs text-red-600">{apiErrorDetail(save.error)}</span> : null}
          {save.isSuccess ? <span className="text-xs text-emerald-600">Saved.</span> : null}
        </div>
      ) : null}
    </Card>
  );
}

function PermissionRow({
  label,
  perm,
  has,
}: {
  label: string;
  perm: string;
  has: (p: string) => boolean;
}) {
  const granted = has(perm);
  return (
    <div className="flex items-center justify-between rounded-md bg-slate-50 px-3 py-2">
      <span className="text-sm text-slate-600">{label}</span>
      <Badge tone={granted ? 'success' : 'default'}>{granted ? 'Granted' : 'Not granted'}</Badge>
    </div>
  );
}
