import { Link, useParams } from 'react-router-dom';
import LoginPage from '../auth/LoginPage';
import Onboarding, { steps } from '../onboarding/Onboarding';
import {
  Documents,
  Invitation,
  Denied,
  Security,
  StaffAccess,
  StaffHome,
  Team,
  WorkspaceShell,
} from '../workspace/Workspace';
import SystemAdmin, { SA_PAGES } from '../system-admin/SystemAdmin';
import FirmDashboard, { FirmInbox, FirmReporting } from '../workspace/FirmDashboard';
import FirmClients from '../workspace/FirmClients';
import FirmCreateNew from '../workspace/FirmCreateNew';
import { FirmVideos, FirmPhotos, FirmAudio } from '../workspace/FirmMedia';
import {
  FirmTeamChat,
  FirmClientExchange,
} from '../workspace/FirmMisc';
import { FirmSharedLinks } from '../workspace/FirmSharedLinks';
import { FirmRecycleBin } from '../workspace/FirmRecycleBin';
import ManageStaffAccess from '../workspace/ManageStaffAccess';
import ConnectionsPage from '../connectors/Connections';
import SearchPage from '../search/SearchPage';

const wizard = [
  'firm-details',
  'verification',
  'administrator',
  'firm-configuration',
  'integrations',
  'review',
  'setup-mfa',
  'verification-pending',
];
const labels: Record<string, string> = {
  login: 'Enter email',
  password: 'Firm admin · Log in with password',
  'verify-email': 'Verify email',
  'verify-mfa': 'Verify sign-in with MFA',
  // Sprint 2 (PRD §5.5): forgot-password — email OTP reset, sample-data
  // preview frame with a prefilled address + dummy code.
  'forgot-password': 'Forgot password · reset with email code',
  ...Object.fromEntries(
    wizard.map((key, i) => [key, [...steps, 'Set up Firm Admin MFA', 'Verification pending'][i]]),
  ),
  dashboard: 'Firm dashboard',
  'fa-review-queue': 'Firm dashboard · Review queue',
  'fa-pending-signatures': 'Firm dashboard · Pending signatures',
  'fa-client-requests': 'Firm dashboard · Client requests',
  inbox: 'Workspace · Inbox (Mailbox)',
  reporting: 'Workspace · Reporting (Tasks)',
  clients: 'Workspace · Empty Clients',
  videos: 'Workspace · Empty Videos',
  photos: 'Workspace · Empty Photos / Images',
  audio: 'Workspace · Empty Audio',
  'team-chat': 'Workspace · Empty Team Chat',
  'client-exchange': 'Workspace · Empty Client Exchange',
  'shared-links': 'Workspace · Empty Shared Links',
  'recycle-bin': 'Workspace · Empty Recycle Bin',
  'create-new': 'New firm · Create new',
  drive: 'Smart Drive',
  // Sprint 5: the firm's document sources (connectors + backfill + F5 ZIP
  // import) — sample-data preview frame, same convention as the others.
  connections: 'Workspace · Connections (Sprint 5)',
  // Sprint 6: the staff document search + capture-log highlights — sample-
  // data preview frame, same zero-backend convention as the others.
  'staff-search': 'Staff · Search (Sprint 6)',
  team: 'Firm members',
  'invite-staff': 'Invite a staff member',
  invitation: 'Accept team invitation',
  'staff-access': 'Manage staff access',
  'manage-access': 'Staff access · Read/Write toggles',
  'staff-home': 'Staff home · no clients',
  'assigned-clients': 'Staff dashboard · assigned clients',
  'access-denied': 'Access denied',
  'account-security': 'Account security',
  'sa-overview': 'System Admin · Overview',
  'sa-queue': 'System Admin · Verification queue',
  'sa-northgate': 'System Admin · Northgate application',
  'sa-registration-review': 'System Admin · Registration review',
  'sa-fenwick': 'System Admin · Fenwick application',
  'sa-firm-directory': 'System Admin · Firm directory',
  'sa-firm-metadata': 'System Admin · Firm metadata',
  'sa-governance': 'System Admin · Governance',
  'sa-platform-settings': 'System Admin · Platform settings',
};
export default function DesignFlows() {
  const { screen = '' } = useParams();
  if (!labels[screen])
    return (
      <main className="flow design-index">
        <h1>Design previews</h1>
        <p>Explore the screens with sample firm data. Preview actions apply only to this visit.</p>
        <div>
          {Object.entries(labels).map(([slug, name]) => (
            <Link key={slug} to={'/designs/' + slug}>
              {name} →
            </Link>
          ))}
        </div>
      </main>
    );
  if (screen === 'login' || screen === 'password' || screen === 'verify-email' || screen === 'verify-mfa' || screen === 'forgot-password')
    return <LoginPage key={screen} preview={screen} />;
  if (wizard.includes(screen))
    return <Onboarding key={screen} initial={wizard.indexOf(screen)} preview />;
  if (SA_PAGES[screen])
    return <SystemAdmin key={screen} page={SA_PAGES[screen]} />;
  if (screen === 'invitation') return <Invitation preview />;
  // Figma "Dashboard and review queues" frames: the dashboard + its three
  // dialog states. The dialog previews open their dialog on load.
  const DIALOG_SCREEN: Record<string, 'queue' | 'signatures' | 'requests'> = {
    'fa-review-queue': 'queue',
    'fa-pending-signatures': 'signatures',
    'fa-client-requests': 'requests',
  };
  if (screen === 'dashboard' || DIALOG_SCREEN[screen])
    return (
      <WorkspaceShell preview screen={screen}>
        <FirmDashboard preview openDialog={DIALOG_SCREEN[screen] ?? null} />
      </WorkspaceShell>
    );
  // Inbox (Mailbox) + Reporting (Tasks) frames (237:680 / 237:808).
  if (screen === 'inbox' || screen === 'reporting')
    return (
      <WorkspaceShell preview screen={screen}>
        {screen === 'inbox' ? <FirmInbox preview /> : <FirmReporting preview />}
      </WorkspaceShell>
    );
  // "Empty workspace states": the Clients + media-trio pages (237:3303).
  if (screen === 'clients')
    return (
      <WorkspaceShell preview screen={screen}>
        <FirmClients preview />
      </WorkspaceShell>
    );
  if (screen === 'videos' || screen === 'photos' || screen === 'audio')
    return (
      <WorkspaceShell preview screen={screen}>
        {screen === 'videos' ? (
          <FirmVideos preview />
        ) : screen === 'photos' ? (
          <FirmPhotos preview />
        ) : (
          <FirmAudio preview />
        )}
      </WorkspaceShell>
    );
  // "Empty workspace states": the four inert-row pages (FirmMisc).
  if (screen === 'team-chat' || screen === 'client-exchange' || screen === 'shared-links' || screen === 'recycle-bin')
    return (
      <WorkspaceShell preview screen={screen}>
        {screen === 'team-chat' ? (
          <FirmTeamChat />
        ) : screen === 'client-exchange' ? (
          <FirmClientExchange />
        ) : screen === 'shared-links' ? (
          <FirmSharedLinks preview />
        ) : (
          <FirmRecycleBin preview />
        )}
      </WorkspaceShell>
    );
  // "Firm Admin Dashboard" section: the Create new page (238:5202).
  if (screen === 'create-new')
    return (
      <WorkspaceShell preview screen={screen}>
        <FirmCreateNew preview />
      </WorkspaceShell>
    );
  const staff = ['assigned-clients', 'staff-home', 'access-denied', 'account-security', 'staff-search'].includes(screen);
  return (
    <WorkspaceShell preview staff={staff} screen={screen}>
      {screen === 'drive' && <Documents preview />}
      {screen === 'connections' && <ConnectionsPage preview />}
      {screen === 'staff-search' && <SearchPage preview />}
      {(screen === 'team' || screen === 'invite-staff') && (
        <Team preview invite={screen === 'invite-staff'} />
      )}
      {screen === 'staff-access' && <StaffAccess preview />}
      {screen === 'manage-access' && <ManageStaffAccess preview />}
      {screen === 'account-security' && <Security preview />}
      {screen === 'access-denied' && <Denied preview />}
      {(screen === 'staff-home' || screen === 'assigned-clients') && (
        <StaffHome preview assigned={screen === 'assigned-clients'} />
      )}
    </WorkspaceShell>
  );
}
