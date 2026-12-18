import { Routes, Route, Navigate } from 'react-router-dom';
import {
  WorkspaceShell,
  Team,
  StaffAccess,
  Security,
  Invitation,
} from './features/workspace/Workspace';
import FirmDashboard, { FirmInbox, FirmReporting } from './features/workspace/FirmDashboard';
import StaffDashboard from './features/workspace/StaffDashboard';
import FirmClients from './features/workspace/FirmClients';
import ClientDetail from './features/workspace/ClientDetail';
import StaffClientDetail from './features/workspace/StaffClientDetail';
import FirmCreateNew from './features/workspace/FirmCreateNew';
import { FirmVideos, FirmPhotos, FirmAudio } from './features/workspace/FirmMedia';
import {
  FirmTeamChat,
  FirmClientExchange,
} from './features/workspace/FirmMisc';
import { FirmSharedLinks } from './features/workspace/FirmSharedLinks';
import { FirmRecycleBin } from './features/workspace/FirmRecycleBin';
import { ReviewQueuePage, ReviewQueueDetailPage } from './features/workspace/ReviewQueue';
import { ReviewQueuePage as QuickReviewPage, ReviewQueueDetailPage as QuickReviewDetailPage } from './features/workspace/QuickReview';
import SearchPage from './features/search/SearchPage';
import ManageStaffAccess from './features/workspace/ManageStaffAccess';
import FilesPage from './features/files/FilesPage';
import ShareViewPage from './features/files/ShareViewPage';
import { RequireAuth, RequirePermission, RequireSystemAdmin } from './components/guards';
import { useAuthStore } from './features/auth/store';
import { homePathFor } from './features/auth/redirect';
import LoginPage from './features/auth/LoginPage';
import Onboarding from './features/onboarding/Onboarding';
import ForcePasswordChangePage from './features/auth/ForcePasswordChangePage';
import DesignFlows from './features/design-system/DesignFlows';
import AdminConsole from './features/system-admin/AdminConsole';
import DashboardPage from './features/dashboard/DashboardPage';
import SettingsPage from './features/settings/SettingsPage';
import ConnectionsPage from './features/connectors/Connections';
import DesignSystemPage from './features/design-system/DesignSystemPage';
import TeamPage from './features/team/TeamPage';
import AuditPage from './features/audit/AuditPage';
import LandingPage from './features/landing/LandingPage';
import NotFound from './features/errors/NotFound';
import AcceptInvitationPage from './features/invitation/AcceptInvitationPage';

function LoginRedirectIfAuthed() {
  const user = useAuthStore((s) => s.user);
  const authenticated = useAuthStore((s) => Boolean(s.accessToken && s.user));
  // Platform staff (SYSTEM_ADMIN) land in the ops console; STAFF in their own
  // dashboard; everyone else in the firm dashboard.
  if (authenticated) return <Navigate to={homePathFor(user?.roleName)} replace />;
  return <LoginPage />;
}

/** `/dashboard` — firm-admin territory. A STAFF account typed into the URL
 *  is sent to its own dashboard instead of the firm's; every other role
 *  (FIRM_ADMIN, PARTNER, ACCOUNTANT, …) renders the firm dashboard exactly
 *  as before (the in-page capability bounce inside FirmDashboard is kept). */
function DashboardRoute() {
  const roleName = useAuthStore((s) => s.user?.roleName);
  if (roleName === 'STAFF') return <Navigate to="/staff" replace />;
  return <FirmDashboard />;
}

/** `/clients/:clientId` — the STAFF role has no `clients:read`, so the
 *  client record (contacts / lifecycle / activity) is unavailable to it:
 *  serve the file-scoped staff view instead (My Clients → Client Details →
 *  Client Files → Folders → Documents). Roles that CAN read the record keep
 *  the full admin detail page. */
function ClientDetailRoute() {
  const roleName = useAuthStore((s) => s.user?.roleName);
  const can = useAuthStore((s) => s.hasPermission);
  if (roleName === 'STAFF' && !can('clients:read')) return <StaffClientDetail />;
  return <ClientDetail />;
}

export default function App() {
  return (
    <Routes>
      <Route path="/" element={<LandingPage />} />
      <Route path="/login" element={<LoginRedirectIfAuthed />} />
      {/* PRD §5.5 forgot-password: the login page's reset flow (email OTP).
          Public — a signed-in user who lands here just gets the sign-in UI. */}
      <Route path="/forgot-password" element={<LoginPage />} />
      <Route path="/register" element={<Onboarding />} />
      <Route path="/force-password-change" element={<ForcePasswordChangePage />} />
      <Route path="/invitation" element={<Invitation />} />
      {/* Public, tenant-less shared-document view (no JWT). */}
      <Route path="/share/:token" element={<ShareViewPage />} />
      <Route path="/accept-invitation" element={<AcceptInvitationPage />} />
      <Route path="/designs/:screen?" element={<DesignFlows />} />

      <Route
        element={
          <RequireAuth>
            <WorkspaceShell />
          </RequireAuth>
        }
      >
        <Route path="/dashboard" element={<DashboardRoute />} />
        <Route path="/dashboard/activity" element={<DashboardPage />} />
        {/* Sprint 3: the dedicated STAFF dashboard — the staff workflow's
            start (My Clients → Client Details → Client Files → Documents). */}
        <Route path="/staff" element={<StaffDashboard />} />
        {/* Sprint 4 — Staff · Review and filing (Figma section 671:676):
            the review queue list and its per-document detail. */}
        <Route path="/staff/review-queue" element={<ReviewQueuePage />} />
        <Route path="/staff/review-queue/:docId" element={<ReviewQueueDetailPage />} />
        <Route path="/staff/quick-review" element={<QuickReviewPage />} />
        <Route path="/staff/quick-review/:docId" element={<QuickReviewDetailPage />} />
        {/* Sprint 6 (F3) — the staff document search + capture-log feed:
            the same staff territory, same gating as /staff and
            /staff/review-queue (DashboardRoute bounces STAFF to /staff,
            the capture facade enforces the caller's client-file grants). */}
        <Route path="/staff/search" element={<SearchPage />} />
        {/* Figma "Dashboard and review queues" section (257:685): the Inbox
            (Mailbox) and Reporting pages sit inside the same workspace shell. */}
        <Route path="/inbox" element={<FirmInbox />} />
        <Route path="/reporting" element={<FirmReporting />} />
        {/* Figma "Empty workspace states": the Clients page (237:3303), now
            backed by the Client Management module; detail page hosts the
            Phase 4–7 actions (status / archive / file / assignments / activity). */}
        <Route path="/clients" element={<FirmClients />} />
        <Route path="/clients/:clientId" element={<ClientDetailRoute />} />
        {/* Figma "Empty workspace states": the media trio, same card language. */}
        <Route path="/videos" element={<FirmVideos />} />
        <Route path="/photos" element={<FirmPhotos />} />
        <Route path="/audio" element={<FirmAudio />} />
        {/* Figma "Empty workspace states": the four inert sidebar rows, now
            empty-state pages (FirmMisc) — Team Chat / Client Exchange /
            Shared Links / Recycle Bin. */}
        <Route path="/team-chat" element={<FirmTeamChat />} />
        <Route path="/client-exchange" element={<FirmClientExchange />} />
        <Route path="/shared-links" element={<FirmSharedLinks />} />
        <Route path="/recycle-bin" element={<FirmRecycleBin />} />
        {/* Figma "Firm Admin Dashboard" section: the Create new page (238:5202). */}
        <Route path="/create" element={<FirmCreateNew />} />
        <Route path="/account/security" element={<Security />} />
        <Route path="/files" element={<FilesPage />} />
        {/* Figma "Sprint 3 — Client File · Folders" drill-down: one page
            component, two deeper routes. /files/:cfId shows that client
            file's root docs + folder list; /files/:cfId/folders/:folderId
            shows the opened folder's documents. */}
        <Route path="/files/:cfId" element={<FilesPage />} />
        <Route path="/files/:cfId/folders/:folderId" element={<FilesPage />} />
        <Route
          path="/team"
          element={
            <RequirePermission permission="user:manage">
              <Team />
            </RequirePermission>
          }
        />
        <Route
          path="/team/invite"
          element={
            <RequirePermission permission="user:manage">
              <Team invite />
            </RequirePermission>
          }
        />
        <Route
          path="/team/access"
          element={
            <RequirePermission permission="user:manage">
              <StaffAccess />
            </RequirePermission>
          }
        />
        {/* Firm Admin → Staff Management: per-member client-file Read/Write
            permissions (select client → file, independent toggles, save /
            revoke). Same admin gate as the other /team/* management routes. */}
        <Route
          path="/team/manage-access"
          element={
            <RequirePermission permission="user:manage">
              <ManageStaffAccess />
            </RequirePermission>
          }
        />
        <Route path="/design-system" element={<DesignSystemPage />} />
        <Route
          path="/team/roles"
          element={
            <RequirePermission permission="user:manage">
              <TeamPage />
            </RequirePermission>
          }
        />
        <Route
          path="/settings"
          element={
            <RequirePermission permission="firm:write">
              <SettingsPage />
            </RequirePermission>
          }
        />
        {/* Sprint 5 — the firm's document sources (connector-service
            §6.1–§6.8): connect / status / backfill + the F5 ZIP import.
            Firm-admin territory, like /settings. */}
        <Route
          path="/connections"
          element={
            <RequirePermission permission="firm:write">
              <ConnectionsPage />
            </RequirePermission>
          }
        />
        <Route
          path="/audit"
          element={
            <RequirePermission permission="user:manage">
              <AuditPage />
            </RequirePermission>
          }
        />
        <Route path="*" element={<NotFound />} />
      </Route>

      {/* Platform-ops console — only the SYSTEM_ADMIN role. Rendered without
          the firm WorkspaceShell so firm file/email/chat chrome never shows. */}
      <Route element={<RequireSystemAdmin />}>
        <Route path="/admin" element={<AdminConsole />} />
        <Route path="/admin/:section" element={<AdminConsole />} />
      </Route>

      <Route path="*" element={<LandingPage />} />
    </Routes>
  );
}
