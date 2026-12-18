import { Art } from '../onboarding/Onboarding';
import './firm-dashboard.css';

/**
 * Figma "Empty workspace states" layer — the remaining inert sidebar rows
 * (Team Chat, Client Exchange, Shared Links), rendered in the same card
 * language as the empty Clients / media pages (237:3303): page head
 * (34 w700 #282337) + one 1125×112 card (white r12, stroke #e4e2eb,
 * 18px title / 14px body). No CTA: these features have no backend yet,
 * so the cards are pure empty states — a fake action would only promise
 * behaviour that doesn't exist.
 *
 * Recycle Bin is the exception: it is backed by the real per-client-file
 * `recycle-bin` endpoints, so [FirmRecycleBin] below aggregates them into
 * one sortable firm-wide table (existing APIs only — no backend changes).
 */
interface MiscPageSpec {
  title: string;
  subtitle: string;
  icon: string;
  emptyTitle: string;
  emptyBody: string;
}

function MiscEmpty({ spec }: { spec: MiscPageSpec }) {
  // Read-only for everyone; a firm admin sees the same empty state — there
  // is nothing to manage on these surfaces yet.
  return (
    <div className="fd">
      <div className="fd-page-head">
        <div>
          <h1>{spec.title}</h1>
          <p>{spec.subtitle}</p>
        </div>
      </div>

      <div className="fd-listcard">
        <div className="fd-listcard-text">
          <h3>
            <span className="fd-file-icon" aria-hidden="true">
              <Art name={spec.icon} />
            </span>
            {spec.emptyTitle}
          </h3>
          <p>{spec.emptyBody}</p>
        </div>
      </div>
    </div>
  );
}

const TEAM_CHAT: MiscPageSpec = {
  title: 'Team Chat',
  subtitle: 'Conversations with your team.',
  icon: 'chat.svg',
  emptyTitle: 'No conversations yet',
  emptyBody: 'Messages your team shares about client files and work groups will appear here.',
};

const CLIENT_EXCHANGE: MiscPageSpec = {
  title: 'Client Exchange',
  subtitle: 'Secure exchanges with your clients.',
  icon: 'exchange.svg',
  emptyTitle: 'No client exchanges yet',
  emptyBody: 'Document requests and client submissions will appear here when a client starts an exchange.',
};

export function FirmTeamChat() {
  return <MiscEmpty spec={TEAM_CHAT} />;
}

export function FirmClientExchange() {
  return <MiscEmpty spec={CLIENT_EXCHANGE} />;
}

// Shared Links now lives in its own module (FirmSharedLinks.tsx) — the
// firm-wide aggregate of every share link across the client files (create /
// copy / access logs / revoke), not the inert empty-card sketch that was
// here. The route in App.tsx imports it directly; nothing in this file is
// needed for it.

