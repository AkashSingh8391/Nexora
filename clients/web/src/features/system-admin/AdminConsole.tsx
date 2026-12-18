import { useState } from 'react';
import { useParams, useSearchParams } from 'react-router-dom';
import { useQueries, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import SystemAdmin, { SA_PAGES, type SaPage } from './SystemAdmin';
import { platformApi, type PlatformData } from './platform';

/**
 * The live /admin console. Same SystemAdmin design as the /designs/sa-*
 * previews, but resolved from the route, pointed at /admin, and fed the REAL
 * cross-tenant data from the platform API — every page shows live firms,
 * verification queue and governance history, not Figma sample copy. Gated by
 * RequireSystemAdmin in App.tsx.
 *
 * /admin            -> overview
 * /admin/<sa-slug>?firm=<id>  -> one of the nine pages.
 */
export default function AdminConsole() {
  const { section } = useParams();
  const [searchParams] = useSearchParams();
  const user = useAuthStore((s) => s.user);

  const page: SaPage = (section && SA_PAGES[section]) || 'overview';

  // ?firm= selection is set only by detail links ("View firm" / "Details"),
  // which carry it; every other navigation (sidebar, "Return to …") links
  // without it, so the selection never lingers onto a page that ignores it.
  const firmId = searchParams.get('firm');

  // Real data for all four slices at once (overview / queue / firms / audit).
  const qc = useQueryClient();
  const [ov, queue, firms, audit] = useQueries({
    queries: [
      { queryKey: ['platform', 'overview'], queryFn: platformApi.overview },
      { queryKey: ['platform', 'queue'], queryFn: platformApi.queue },
      { queryKey: ['platform', 'firms'], queryFn: () => platformApi.firms(200) },
      { queryKey: ['platform', 'audit'], queryFn: () => platformApi.audit(50) },
    ],
  });

  // "Approve" state for the queue: which firm is in flight + the last result,
  // then refresh every platform slice so the counts / queue / directory update.
  const [approvingFirm, setApprovingFirm] = useState<string | null>(null);
  const [approved, setApproved] = useState<{ firmId: string; count: number } | null>(null);
  const [approveError, setApproveError] = useState<string | null>(null);

  async function onApprove(firmId: string) {
    setApprovingFirm(firmId);
    setApproved(null);
    setApproveError(null);
    try {
      const res = await platformApi.approve(firmId);
      setApproved({ firmId, count: res.approved });
      await qc.invalidateQueries({ queryKey: ['platform'] });
    } catch (e: unknown) {
      setApproveError(e instanceof Error ? e.message : 'Approval failed. Try again.');
    } finally {
      setApprovingFirm(null);
    }
  }

  const ready = !ov.isLoading && !queue.isLoading && !firms.isLoading && !audit.isLoading;
  const err = [ov, queue, firms, audit].find((q) => q.isError);

  const data: PlatformData = {
    overview: ready ? ov.data ?? null : null,
    queue: ready ? queue.data ?? null : null,
    firms: ready ? firms.data ?? null : null,
    audit: ready ? audit.data ?? null : null,
  };

  // SCREAMING_SNAKE role codes → display names ("SYSTEM_ADMIN" → "System
  // Admin"). The seeded platform account has no first/last name, so the
  // identity line falls back to the role name itself: avatar "SA".
  const role = (code?: string) =>
    code ? code.split('_').map((w) => w[0] + w.slice(1).toLowerCase()).join(' ') : 'System Admin';
  const displayName = role(user?.roleName);
  const name =
    user?.firstName || user?.lastName
      ? [user?.firstName, user?.lastName].filter(Boolean).join(' ')
      : displayName;

  return (
    <div data-sa-loading={!ready} data-sa-error={err ? '' : undefined}>
      {!err && !ready ? (
        <div className="sa-loading">Loading platform data…</div>
      ) : (
        <SystemAdmin
          key={section ?? 'overview'}
          page={page}
          routeBase="/admin"
          meta={{ name, role: displayName }}
          data={data}
          firmId={firmId}
          onApprove={onApprove}
          approvingFirm={approvingFirm}
          approved={approved}
        />
      )}
      {approveError ? (
        <div className="sa-load-error" role="alert">
          <strong>Approval failed</strong>
          <p>{approveError}</p>
        </div>
      ) : null}
      {err ? (
        <div className="sa-load-error" role="alert">
          <strong>Couldn&apos;t load platform data</strong>
          <p>{String(err.error?.message ?? 'The platform API is unavailable. Try again in a moment.')}</p>
        </div>
      ) : null}
    </div>
  );
}
