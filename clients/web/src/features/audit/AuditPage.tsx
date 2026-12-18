import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { auditApi, type AuditEventRow } from '@/lib/api/audit';
import { useToast, AuditTable, type AuditRow, Banner, Button, Card, Spinner, SectionTitle, EmptyState } from '@/components/ui';

/** Map a backend event to the AuditTable row shape. */
function toRow(e: AuditEventRow): AuditRow {
  let details: Record<string, unknown> | undefined;
  try {
    details = e.details ? (JSON.parse(e.details) as Record<string, unknown>) : undefined;
  } catch {
    details = undefined;
  }
  return {
    id: e.id,
    occurredAt: new Date(e.occurredAt).toLocaleString(),
    actor: e.actorUserId ? e.actorUserId.slice(0, 8) : e.actorType,
    actorType: e.actorType,
    action: e.action,
    resourceType: e.resourceType ?? '',
    resourceId: e.resourceId ?? undefined,
    hash: e.eventHash ?? '',
    status: e.eventHash ? 'SEALED' : 'LOGGED',
    details,
  };
}

export default function AuditPage() {
  const qc = useQueryClient();
  const toast = useToast();
  const [verified, setVerified] = useState<{ ok: boolean; events: number; brokenAtSeq: number | null } | null>(null);

  const { data, isLoading } = useQuery({
    queryKey: ['audit-events'],
    queryFn: () => auditApi.events(100),
  });

  const verify = useMutation({
    mutationFn: auditApi.verify,
    onSuccess: (r) => {
      setVerified(r);
      toast.push(r.ok ? 'success' : 'error', r.ok ? 'Audit chain verified' : 'Chain integrity check failed', `${r.events} events`);
    },
    onError: (e: Error) => toast.push('error', 'Could not verify chain', e.message),
  });

  const refresh = () => qc.invalidateQueries({ queryKey: ['audit-events'] });

  // Guarantee "newest first" regardless of backend ordering; fall back to
  // chain sequence when timestamps tie or are missing.
  const rows = (data ?? [])
    .slice()
    .sort(
      (a, b) =>
        new Date(b.occurredAt).getTime() - new Date(a.occurredAt).getTime() ||
        b.chainSeq - a.chainSeq
    )
    .map(toRow);

  return (
    <div>
      <SectionTitle hint="Your firm's security log. Every event is hash-chained (tamper-evident) — verify recomputes the whole chain.">
        Audit Log
      </SectionTitle>

      {verified ? (
        verified.ok ? (
          <div className="mt-3">
            <Banner tone="success" title={`Chain intact — ${verified.events} events verified`} />
          </div>
        ) : (
          <div className="mt-3">
            <Banner tone="danger" title={`Tampering detected at chain #${verified.brokenAtSeq}`}>
              The log no longer hashes from that point. Investigate before relying on it as evidence.
            </Banner>
          </div>
        )
      ) : null}

      <Card
        className="mt-4"
        heading="Events"
        hint="most recent first"
        actions={
          <div className="flex gap-2">
            <Button size="sm" variant="ghost" onClick={refresh}>Refresh</Button>
            <Button size="sm" variant="primary" loading={verify.isPending} onClick={() => verify.mutate()}>
              Verify chain
            </Button>
          </div>
        }
      >
        {isLoading ? (
          <div className="flex justify-center py-8"><Spinner label="Loading audit events…" /></div>
        ) : (
          <AuditTable
            rows={rows}
            emptyState={<EmptyState icon="≡" title="No audit events yet" description="Security events (logins, RBAC denials, team changes) will appear here." />}
          />
        )}
      </Card>
    </div>
  );
}
