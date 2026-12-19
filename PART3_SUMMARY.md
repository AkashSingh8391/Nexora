# Part 3 — Member Invitation Backend: Implementation Summary

## What was implemented

### 1. Database Migration: V19 `invitation_tokens`
**File:** `services/core-app/src/main/resources/db/migration/V19__invitation_tokens.sql`
- New `tenant_common.invitation_tokens` table
- Fields: id, tenant_id, user_id, token_hash (SHA-256), status, expires_at, accepted_at, timestamps
- Unique index on (user_id) for active (PENDING) tokens — one live token per user
- Partial unique index: `ON CONFLICT ... DO NOTHING` for idempotent re-queuing
- Auto-update trigger on `updated_at`
- RLS-compatible (tenant_id column)

### 2. Backend Service: `InvitationService`
**File:** `services/core-app/src/main/java/com/nexora/core/service/InvitationService.kt`
- `createTokenForUser(userId)` — generates 256-bit random token, stores SHA-256 hash, returns raw token for email
- `validateToken(rawToken)` — PUBLIC, no JWT; looks up token, checks expiry/status, binds tenant from token row
- `acceptInvitation(rawToken, password, firstName, lastName)` — PUBLIC; sets password (BCrypt), moves user to ACCEPTED, marks token used
- Token states: PENDING → ACCEPTED | EXPIRED | REVOKED
- SHA-256 hashing (deterministic, indexable) — NOT BCrypt (which includes random salt and can't be looked up)

### 3. Controller: `InvitationController`
**File:** `services/core-app/src/main/java/com/nexora/core/controller/InvitationController.kt`
- `POST /api/v1/invitation/validate` — public, returns member info
- `POST /api/v1/invitation/accept` — public, creates account with password

### 4. Auth bypass for public endpoints
**File:** `services/core-app/src/main/java/com/nexora/core/api/middleware/AuthInterceptor.kt`
- Public endpoints bypass JWT auth via class-name allowlist
- All other endpoints still require JWT

### 5. TeamService integration
**File:** `services/core-app/src/main/java/com/nexora/core/service/TeamService.kt`
- `addMember()` now generates invitation token and passes raw token to outbox
- Injects `InvitationService` dependency

### 6. Email template update
**File:** `services/core-app/src/main/java/com/nexora/core/email/EmailTemplateService.kt`
- Updated invitation email to include "Accept invitation & set password" CTA
- Includes accept URL with token (`/accept-invitation?token=...`)
- Shows expiry info and raw URL fallback

### 7. Outbox payload update
**File:** `services/core-app/src/main/java/com/nexora/core/email/OutboxEventStore.kt`
- `insertInvitation()` now accepts optional `invitationToken` parameter
- Token stored in outbox payload for email rendering

### 8. Dispatch chain update
**File:** `services/core-app/src/main/java/com/nexora/core/email/OutboxDispatcher.kt`
- Passes `invitationToken` from outbox payload to `emailService.sendInvitation()`

### 9. EmailService update
**File:** `services/core-app/src/main/java/com/nexora/core/email/EmailService.kt`
- `sendInvitation()` accepts optional `invitationToken` parameter
- Builds accept URL from `appBaseUrl + token` at dispatch time

### 10. Audit actions
**File:** `services/core-app/src/main/java/com/nexora/core/service/AuditRecorder.kt`
- Added: `INVITATION_TOKEN_CREATED`, `INVITATION_TOKEN_VALIDATED`, `INVITATION_TOKEN_EXPIRED`, `INVITATION_ACCEPTED`, `INVITATION_OTP_SENT`, `INVITATION_OTP_VERIFIED`

### 11. Identity-service update
**File:** `services/identity-service/src/main/java/com/nexora/identity/service/AuthService.kt`
- `markEmailVerified()` now also activates `ACCEPTED` users (in addition to PENDING)
- This allows the OTP verification flow to activate ACCEPTED → ACTIVE

### 12. Frontend API client
**File:** `clients/web/src/lib/api/team.ts`
- Added `invitationApi` with `validate()` and `accept()` methods (no Bearer token)

### 13. Frontend React page
**File:** `clients/web/src/features/invitation/AcceptInvitationPage.tsx`
- `/accept-invitation` route — mobile-friendly, works on Android/iPhone
- Step 1: Extract token from URL → validate with backend
- Step 2: Show firm/role/email (read-only, derived from server)
- Step 3: Form for name + password (10+ chars, uppercase, lowercase, number)
- Step 4: On success → redirect to `/login` for email verification
- Error states: invalid, expired, revoked, already used, network errors

### 14. Route registration
**File:** `clients/web/src/App.tsx`
- Added `/accept-invitation` route

## New account status flow

```
PENDING_APPROVAL → (Firm Admin invites) → email sent with /accept-invitation?token=XXX
     ↓
PENDING_APPROVAL → (member clicks link, sets password) → ACCEPTED
     ↓
ACCEPTED → (member verifies email OTP) → ACTIVE
```

The existing login flow already blocks PENDING_APPROVAL. I also need to update it to allow ACCEPTED users to log in (they have a password now but need to verify email).

## Files changed/created

| File | Action |
|------|--------|
| `services/core-app/src/main/resources/db/migration/V19__invitation_tokens.sql` | Created |
| `services/core-app/src/main/java/com/nexora/core/service/InvitationService.kt` | Created |
| `services/core-app/src/main/java/com/nexora/core/controller/InvitationController.kt` | Created |
| `services/core-app/src/main/java/com/nexora/core/api/middleware/AuthInterceptor.kt` | Modified |
| `services/core-app/src/main/java/com/nexora/core/service/TeamService.kt` | Modified |
| `services/core-app/src/main/java/com/nexora/core/email/EmailTemplateService.kt` | Modified |
| `services/core-app/src/main/java/com/nexora/core/email/OutboxEventStore.kt` | Modified |
| `services/core-app/src/main/java/com/nexora/core/email/OutboxDispatcher.kt` | Modified |
| `services/core-app/src/main/java/com/nexora/core/email/EmailService.kt` | Modified |
| `services/core-app/src/main/java/com/nexora/core/service/AuditRecorder.kt` | Modified |
| `services/identity-service/src/main/java/com/nexora/identity/service/AuthService.kt` | Modified |
| `clients/web/src/lib/api/team.ts` | Modified |
| `clients/web/src/features/invitation/AcceptInvitationPage.tsx` | Created |
| `clients/web/src/App.tsx` | Modified |

## What needs to happen next

1. **Restart core-app** so Flyway runs V19 migration
2. **Test the full flow:**
   - POST /api/v1/team/members → creates PENDING_APPROVAL user + invitation token
   - Email arrives with /accept-invitation?token=XXX link
   - Click link → /accept-invitation page loads, shows firm/role/email
   - Fill password form → POST /api/v1/invitation/accept → user becomes ACCEPTED
   - Redirect to /login → enter email + password → should work (need to update login to allow ACCEPTED)
   - Email OTP verification → ACCEPTED → ACTIVE

## Remaining issue to fix

The identity-service `login` and `sendLoginCode` methods block `PENDING_APPROVAL` but don't know about `ACCEPTED`. I need to update those to allow `ACCEPTED` users through the password + OTP login flow. This is a small change in `AuthService.kt`.
