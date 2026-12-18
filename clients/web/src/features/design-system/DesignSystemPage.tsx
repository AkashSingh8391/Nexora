import { useMemo, useState } from 'react';
import {
  Alert,
  AuditTable,
  Badge,
  Banner,
  Button,
  Card,
  ConfirmModal,
  EmptyState,
  ErrorPage,
  Input,
  Modal,
  OtpInput,
  PasswordInput,
  roleTone,
  SectionTitle,
  Select,
  Skeleton,
  Spinner,
  Tabs,
  Toggle,
  UploadProgress,
  useToast,
  type AuditRow,
} from '@/components/ui';

// ── token introspection: every swatch below reads its colour from the live
//    CSS variables at runtime, so this page is a QA check that tokens.css is
//    wired — not a second copy of the palette. ────────────────────────────
function cssVar(token: string): string {
  return getComputedStyle(document.documentElement).getPropertyValue(token).trim();
}

function Swatches({ title, items }: { title: string; items: { name: string; token: string }[] }) {
  return (
    <div>
      <h3 className="mb-2 text-xs font-semibold uppercase tracking-wide text-slate-500">{title}</h3>
      <div className="flex flex-wrap gap-2">
        {items.map((s) => (
          <div key={s.name} className="flex items-center gap-2 rounded-md border border-line bg-surface-card p-1.5 pr-2.5 shadow-sm">
            <span className="h-8 w-8 rounded-md border border-slate-200" style={{ backgroundColor: cssVar(s.token) }} title={s.name} />
            <span className="text-xs">
              <span className="block font-medium text-ink">{s.name}</span>
              <span className="font-mono text-slate-400">{cssVar(s.token)}</span>
            </span>
          </div>
        ))}
      </div>
    </div>
  );
}

// sample audit data (mirrors the tenant_common.audit_events shape)
const SAMPLE_AUDIT: AuditRow[] = [
  {
    id: 'a1',
    occurredAt: '2026-11-06 13:41:02',
    actor: 'A. Reeves',
    actorType: 'USER',
    action: 'auth.login_success',
    resourceType: 'session',
    hash: 'a91f3c…3c88',
    status: 'SEALED',
  },
  {
    id: 'a2',
    occurredAt: '2026-11-06 13:39:47',
    actor: 'J. Doyle',
    actorType: 'USER',
    action: 'file.write',
    resourceType: 'client_file',
    hash: '0b7de4…e41a',
    status: 'LOGGED',
    details: { fileId: '8f3a…', bytes: 48200, version: 2 },
  },
  {
    id: 'a3',
    occurredAt: '2026-11-06 13:22:10',
    actor: 'A. Reeves',
    actorType: 'SYSTEM',
    action: 'auth.login_failed',
    resourceType: 'user',
    hash: 'c3e199…99d2',
    status: 'LOGGED',
    details: { reason: 'invalid_password', attempts: 4 },
  },
];

export default function DesignSystemPage() {
  const toast = useToast();
  const [modalOpen, setModalOpen] = useState(false);
  const [confirmOpen, setConfirmOpen] = useState(false);
  const [otp, setOtp] = useState('');
  const [pw, setPw] = useState('');
  const [on, setOn] = useState(true);
  const [tab, setTab] = useState('files');
  const [upload, setUpload] = useState(60);

  const tokens = useMemo(
    () => ({
      brand: ['--color-brand-50', '--color-brand-100', '--color-brand-500', '--color-brand-600', '--color-brand-900'].map((t) => ({
        name: t.replace('--color-brand-', ''),
        token: t,
      })),
      status: [
        { name: 'success', token: '--color-success' },
        { name: 'warning', token: '--color-warning' },
        { name: 'danger', token: '--color-danger' },
        { name: 'info', token: '--color-info' },
      ],
      slate: [
        '--color-slate-50',
        '--color-slate-200',
        '--color-slate-400',
        '--color-slate-500',
        '--color-slate-600',
        '--color-slate-900',
      ].map((t) => ({ name: t.replace('--color-slate-', ''), token: t })),
    }),
    [],
  );

  return (
    <div className="space-y-6">
      <SectionTitle hint="Sprint 01 — live component + token QA. Every swatch and value below reads from CSS variables at runtime; if a colour renders wrong here, tokens.css is mis-wired, not the components.">
        Design System
      </SectionTitle>
      <a className="font-semibold text-brand-600" href="/designs">Explore the 21 screen previews →</a>

      <Card heading="Design tokens" hint="Resolved live from src/styles/tokens.css (1:1 with figma/01-DESIGN-SYSTEM/tokens.json)">
        <div className="space-y-4">
          <Swatches title="Brand (per-firm overridable)" items={tokens.brand} />
          <Swatches title="Semantic status (fixed)" items={tokens.status} />
          <Swatches title="Neutrals (fixed)" items={tokens.slate} />
        </div>
      </Card>

      <Card heading="Button" hint="5 variants × 3 sizes · loading keeps width · one primary per screen">
        <div className="space-y-3">
          <div className="flex flex-wrap gap-2">
            <Button variant="primary">Sign in</Button>
            <Button variant="secondary">Secondary</Button>
            <Button variant="ghost">Ghost</Button>
            <Button variant="danger">Delete</Button>
            <Button variant="success">Confirm</Button>
            <Button disabled>Disabled</Button>
            <Button loading>Saving…</Button>
          </div>
          <div className="flex items-center gap-2">
            <Button size="sm" variant="secondary">
              Small
            </Button>
            <Button size="md" variant="secondary">
              Medium
            </Button>
            <Button size="lg" variant="secondary">
              Large
            </Button>
          </div>
        </div>
      </Card>

      <Card heading="Inputs & form" hint="field states · OTP (mono, auto-advance) · password strength · select · toggle">
        <div className="grid gap-4 md:grid-cols-2">
          <div className="space-y-3">
            <Input label="Email *" placeholder="you@firm.co.uk" defaultValue="you@firm.co.uk" />
            <Input label="Firm name" error="Required field" />
            <Select label="Role" defaultValue="FIRM_ADMIN">
              <option value="END_USER">End User</option>
              <option value="FIRM_ADMIN">Firm Admin</option>
              <option value="CLIENT">Client</option>
            </Select>
            <PasswordInput label="Password" value={pw} onChange={setPw} hint="12+ chars recommended" />
            <Toggle checked={on} onChange={setOn} label="Allow concurrent sessions" />
          </div>
          <div className="space-y-3">
            <div>
              <OtpInput label="Verification code" value={otp} onChange={setOtp} onComplete={(c) => toast.push('success', 'OTP accepted', c)} />
              <p className="mt-1 text-xs text-slate-400">resend in 0:42</p>
            </div>
            <div className="rounded-md border border-line p-3">
              <p className="mb-2 text-xs font-medium uppercase tracking-wide text-slate-400">Role / status badges</p>
              <div className="flex flex-wrap gap-1.5">
                <Badge tone={roleTone('Firm Admin')}>Firm Admin</Badge>
                <Badge tone={roleTone('End User')}>End User</Badge>
                <Badge tone={roleTone('Client')}>Client</Badge>
                <Badge tone="warning">READ_ONLY</Badge>
                <Badge tone="success">ACTIVE</Badge>
                <Badge tone="danger">SUSPENDED</Badge>
                <Badge tone="default" mono>
                  PDF
                </Badge>
              </div>
            </div>
          </div>
        </div>
      </Card>

      <Card heading="Alerts & banners" hint="inline result (Alert) vs top-of-page account status (Banner)">
        <div className="space-y-3">
          <Alert tone="error">Invalid credentials</Alert>
          <Alert tone="info">Your audit export is being prepared.</Alert>
          <Banner tone="warning" title="Verification pending" action={{ label: 'Finish ›', onClick: () => toast.push('info', 'Go to verification') }}>
            Client-document and e-signature features are locked.
          </Banner>
          <Banner tone="danger" title="Account suspended" action={{ label: 'Sign out', onClick: () => {} }}>
            Contact your firm admin.
          </Banner>
        </div>
      </Card>

      <Card heading="Audit events table" hint="mono hash · copy-on-click · row click → JSON drawer · SEALED/LOGGED status">
        <AuditTable
          rows={SAMPLE_AUDIT}
          emptyState={
            <EmptyState
              title="No audit events yet"
              description="Events appear here as your firm uses Haawks. Click a row to inspect the full JSON details."
            />
          }
        />
      </Card>

      <Card heading="Modal & confirm" hint="modal for editing · destructive confirm with type-guard">
        <div className="flex flex-wrap gap-2">
          <Button variant="secondary" onClick={() => setModalOpen(true)}>
            Open modal
          </Button>
          <Button variant="danger" onClick={() => setConfirmOpen(true)}>
            Suspend user…
          </Button>
        </div>
      </Card>

      <Card heading="Data states" hint="empty · skeleton loading · upload progress · tabs">
        <div className="grid gap-4 md:grid-cols-2">
          <div className="space-y-3">
            <EmptyState
              icon="◫"
              title="No files yet"
              description="Upload your first client document."
              action={
                <Button size="sm" variant="primary" onClick={() => toast.push('info', 'Upload dialog (Sprint 3 Smart Drive)')}>
                  Upload
                </Button>
              }
            />
            <div>
              <Tabs
                items={[
                  { id: 'files', label: 'Files' },
                  { id: 'folders', label: 'Folders' },
                  { id: 'clients', label: 'Clients' },
                ]}
                active={tab}
                onChange={setTab}
              />
              <div className="mt-3">
                <Skeleton rows={3} />
              </div>
            </div>
          </div>
          <div className="space-y-3">
            <UploadProgress filename="contractor_invoices_oct.pdf" percent={upload} resumable onCancel={() => setUpload(0)} />
            <div className="text-right">
              <button
                type="button"
                className="text-xs font-medium text-brand-600 hover:text-brand-500"
                onClick={() => setUpload((p) => Math.min(100, p + 20))}
              >
                advance upload →
              </button>
            </div>
            <Spinner label="Refreshing session…" />
          </div>
        </div>
      </Card>

      <Card heading="Error & denied states" hint="403 names the missing permission · 500 shows the correlation ref">
        <div className="grid gap-4 lg:grid-cols-2">
          <div className="rounded-md border border-dashed border-slate-300 p-4">
            <ErrorPage
              code="403"
              title="You don't have access to this"
              tag="user:manage"
              body="Your role does not include this permission. Contact your firm admin."
              primary={
                <Button variant="primary" onClick={() => toast.push('info', 'Request sent to firm admin')}>
                  Request access
                </Button>
              }
              secondary={
                <Button variant="ghost" onClick={() => toast.push('info', 'Back to files')}>
                  Back to files
                </Button>
              }
            />
          </div>
          <div className="rounded-md border border-dashed border-slate-300 p-4">
            <ErrorPage
              code="500"
              title="Something went wrong"
              tag="8f2c1ab9-4e7d-4c1a"
              body="Our team has been notified. If this continues, share the reference above with your system administrator."
              primary={
                <Button variant="primary" onClick={() => toast.push('info', 'Retrying…')}>
                  Try again
                </Button>
              }
              secondary={
                <Button variant="ghost" onClick={() => toast.push('info', 'Opened the dashboard')}>
                  Back to dashboard
                </Button>
              }
            />
          </div>
        </div>
      </Card>

      <Modal
        open={modalOpen}
        onClose={() => setModalOpen(false)}
        title="Firm details"
        footer={
          <>
            <Button variant="secondary" onClick={() => setModalOpen(false)}>
              Cancel
            </Button>
            <Button
              variant="primary"
              onClick={() => {
                setModalOpen(false);
                toast.push('success', 'Firm details saved');
              }}
            >
              Save
            </Button>
          </>
        }
      >
        <div className="space-y-3">
          <Input label="Firm name" defaultValue="Acme & Whitmore LLP" />
          <Input label="Company number" defaultValue="OC881234" />
        </div>
      </Modal>

      <ConfirmModal
        open={confirmOpen}
        onClose={() => setConfirmOpen(false)}
        onConfirm={() => {
          setConfirmOpen(false);
          toast.push('success', 'User suspended', 'Sessions revoked · audit event recorded');
        }}
        title="Suspend user?"
        body="J. Doyle will lose access. All sessions are revoked immediately."
        confirmLabel="Suspend"
        typeToConfirm="CONFIRM"
      />
    </div>
  );
}
