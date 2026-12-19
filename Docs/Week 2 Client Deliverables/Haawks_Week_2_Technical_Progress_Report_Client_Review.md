# Week 2 Technical Progress Report — Client Review

**SPRINT 2 · 18 to 24 November 2026**

## Summary

During Week 2 we tested how people sign in, how their accounts are linked to
a firm and which client records they can open. The development checks passed
for both sign-in methods and the access rules described below. Staging
verification remains open.

### Sign-in and sessions

The authentication verification record reports **31 of 31 checks passed**.
The service run created a firm and its administrator, activated the account by
email, and exercised password and email-code sign-in. A suspended user was
refused access. A refresh token could be used only once.

### Client-file access

The backend test results record **42 passing tests across seven suites**. One
case is especially relevant for firms: when an administrator removes a direct
client-file grant, a staff member can still open folders assigned through a
Work Group. Removing the remaining grant ends that access.

### How to review this update

The last two pages show the current Figma designs for sign-in, administrator
MFA and staff access. You can review the screens directly in the PDF (use the
links in `Nexora_Week_2_Client_Deliverables.md` to open them in Figma). We
welcome feedback on the wording and access rules. The development team owns
the remaining engineering checks.

> **Reporting period:** 18–24 November 2026. The test evidence comes from the
> records identified on page 2. The design images illustrate the workflows
> discussed in this report.

---

## Engineering Evidence

### Engineering results

**Authentication and sessions**
The service checks covered registration, email activation, password and code
sign-in, token renewal, logout and session revocation. The service rejected a
suspended account and applied a cooldown to repeated code requests. Firm Admin
MFA requires an additional challenge after sign-in.

**Firm separation and permissions**
An administrator could access the team endpoint and restricted roles were
denied. A second firm saw only its own team, even when the request supplied
the first firm's identifier. The run also verified separate audit chains for
the two sample firms.

**Backend regression results**
All **22 Core App tests** and **20 Identity tests** passed, with zero
failures, errors or skips. Seven Core App tests covered client-file grants,
including staff with no grants, expired grants and access retained through a
Work Group.

**Web build and browser coverage**
Five web authentication-store tests passed. An earlier production build
stopped on a missing stylesheet import. The later project files contain the
web entry page and its referenced JavaScript and CSS bundles. A repeatable
release-build log and a staging browser walkthrough remain open.

**Engineering records**
The Sprint 2 acceptance review, build report and authentication verification
record are dated 19 November 2026. The seven backend test reports and the
inspected web bundle are dated 24 November 2026.

---

## Figma Design Examples · Sample Data

### Sign-in and administrator security

- **Password or email code** — After entering an email address, the user can
  enter a password or switch to email OTP.
- **Set up Firm Admin MFA** — The Firm Admin enrols an authenticator. The
  setup key and digits shown are demo values.

*(Screens: sign-in · [Figma 313-1944](https://www.figma.com/proto/JqFtlgaOeXBPLVBxvkbGke/Untitled?page-id=0%3A1&scaling=contain&node-id=313-1944) · admin MFA · [Figma 313-1196](https://www.figma.com/proto/JqFtlgaOeXBPLVBxvkbGke/Untitled?page-id=0%3A1&scaling=contain&node-id=313-1196))*

### Staff access and next checks

The Firm Admin can see **why** a staff member has access. In this example,
Daniel has a direct grant to the client file and a narrower Work Group grant
to Working papers. *(Screen: staff access ·
[Figma 60-13](https://www.figma.com/proto/JqFtlgaOeXBPLVBxvkbGke/Untitled?page-id=0%3A1&scaling=contain&node-id=60-13))*

### What we would like you to review

Is it clear which folders Daniel keeps if the direct grant is removed? If you
would change the wording or behaviour, please reply with the page number and
your comment.

### Next engineering checks

Our team will verify compulsory administrator MFA after both sign-in
methods, device review, session termination and idle locking on staging. We
will also exercise role navigation, check client-file ownership across two
firms, and reconcile audit events during concurrent activity.

**Sprint 3** moves into Smart Drive and client files, including folders,
document metadata, upload, download and file permissions.
