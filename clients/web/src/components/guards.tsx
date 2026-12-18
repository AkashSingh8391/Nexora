import type { ReactNode } from 'react';
import { Denied } from '../features/workspace/Workspace';
import { Navigate, Outlet, useLocation } from 'react-router-dom';
import { useAuthStore } from '../features/auth/store';

/** Redirect to /login when there is no authenticated session. */
export function RequireAuth({ children }: { children: ReactNode }) {
  const isAuthenticated = useAuthStore((s) => Boolean(s.accessToken && s.user));
  const location = useLocation();

  if (!isAuthenticated) {
    return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  }
  return <>{children}</>;
}

/**
 * Gate a route on a permission. Render inside RequireAuth so it only runs for
 * signed-in users; denial shows an access-denied state instead of a redirect.
 */
export function RequirePermission({
  permission,
  children,
}: {
  permission: string;
  children: ReactNode;
}) {
  const hasPermission = useAuthStore((s) => s.hasPermission);


  if (!hasPermission(permission)) {
    return <Denied />;
  }
  return <>{children}</>;
}

/**
 * Platform-ops gate: only a SYSTEM_ADMIN may enter the /admin console.
 * Unauthenticated → /login; any other role → access-denied state.
 * Rendered as a layout route so the nested /admin pages fall through <Outlet/>.
 */
export function RequireSystemAdmin() {
  const location = useLocation();
  const isAuthenticated = useAuthStore((s) => Boolean(s.accessToken && s.user));
  const roleName = useAuthStore((s) => s.user?.roleName);

  if (!isAuthenticated) {
    return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  }
  if (roleName !== 'SYSTEM_ADMIN') {
    return <Denied />;
  }
  return <Outlet />;
}
