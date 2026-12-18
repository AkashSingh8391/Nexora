import { Link } from 'react-router-dom';
import { useAuthStore } from '../auth/store';
import { StaffHome } from './Workspace';
import './firm-dashboard.css';

/**
 * Figma "New firm · Create new" (238:5202): "Create new" head (34 w700
 * #282337) + sub, and three 1125×112 cards (white r12, stroke #e4e2eb,
 * 18px title / 14px body) with 220×38 secondary #f2f1f6 actions:
 * Folder → "Add client", Work Group → "Choose client", File → "Add file".
 * In preview the actions link into the design flows; live, into the
 * nearest real destination (Clients / Smart Drive).
 */
export default function FirmCreateNew({ preview = false, compact = false }: { preview?: boolean; compact?: boolean }) {
  const can = useAuthStore((s) => s.hasPermission);

  // Live mode without the firm-admin capability → the staff home view.
  if (!preview && !can('user:manage')) return <StaffHome />;

  const cards: Array<{ title: string; body: string; action: string; href: string }> = [
    {
      title: 'Folder',
      body: 'Create a client file to give the folder a home.',
      action: 'Add client',
      // Live: absolute routes (a relative `clients`/`drive` from /create
      // would resolve to /create/clients — unregistered → 404, D-015).
      // Preview: the /designs/:screen flows, both of which are registered.
      href: preview ? '/designs/clients' : '/clients',
    },
    {
      title: 'Work Group',
      body: 'Create a group for a client engagement.',
      action: 'Choose client',
      href: preview ? '/designs/clients' : '/clients',
    },
    {
      title: 'File',
      body: 'Choose a client file to store the document.',
      action: 'Add file',
      href: preview ? '/designs/drive' : '/files',
    },
  ];

  return (
    <div className={compact ? "fd fd-create-options" : "fd"}>
      {!compact && <div className="fd-page-head">
        <div>
          <h1>Create new</h1>
          <p>Choose what to add to your new workspace.</p>
        </div>
      </div>}
      {cards.map((c) => (
        <div className="fd-listcard" key={c.title}>
          <div className="fd-listcard-text">
            <h3>{c.title}</h3>
            <p>{c.body}</p>
          </div>
          <Link className="fd-btn fd-listcard-btn" to={c.href}>
            {c.action}
          </Link>
        </div>
      ))}
    </div>
  );
}
