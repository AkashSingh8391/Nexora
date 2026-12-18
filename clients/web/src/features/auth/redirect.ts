/**
 * The role a signed-in user lands on after login / MFA / refresh.
 *
 *   SYSTEM_ADMIN → /admin        (the platform ops console)
 *   STAFF        → /staff        (the dedicated staff dashboard)
 *   everyone else → /dashboard    (the firm dashboard)
 *
 * STAFF is carved out explicitly so a staff account NEVER lands on the firm
 * admin dashboard; it opens the staff workflow instead. All other firm roles
 * (FIRM_ADMIN, PARTNER, ACCOUNTANT, CLIENT, READ_ONLY, END_USER) keep the
 * existing firm dashboard — firm admin functionality is unaffected.
 */
export function homePathFor(roleName?: string | null): string {
  if (roleName === 'SYSTEM_ADMIN') return '/admin';
  if (roleName === 'STAFF') return '/staff';
  return '/dashboard';
}
