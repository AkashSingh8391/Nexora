import { Link } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import { connectorApi } from '../../lib/api/connector';

/**
 * §5.2: the dashboard's persistent, NON-BLOCKING prompt while the firm has
 * no connected document source — it stays visible until at least one is
 * connected (a fresh fetch on each dashboard mount), then quietly goes
 * away. Shown on the firm dashboard only; the page behind it is fully
 * usable.
 */
export default function ConnectorsPrompt({ preview }: { preview?: boolean }) {
  const can = useAuthStore((s) => s.hasPermission);
  const status = useQuery({
    queryKey: ['connectors', 'status'],
    enabled: !preview && can('firm:write'),
    queryFn: () => connectorApi.status(),
    refetchInterval: 60_000,
  });

  // Hidden in preview (no backend), for non-firm-writers, while the status
  // is still unknown, and — the whole point — once a source is connected.
  if (preview || !can('firm:write') || !status.data) return null;
  const anyConnected = status.data.some((s) => s.status === 'CONNECTED');
  if (anyConnected) return null;

  return (
    <div className="fd-connectors-prompt" role="note">
      <div>
        <b>Connect a document source</b>
        <p>
          Capture and backfill start as soon as a source is connected — Nexora only reads, never edits.
        </p>
      </div>
      <Link className="fd-btn fd-btn-primary" to="/connections">
        Connect a source
      </Link>
    </div>
  );
}
