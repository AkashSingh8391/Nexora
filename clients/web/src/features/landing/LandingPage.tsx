import { Link } from 'react-router-dom';
import { useAuthStore, useIsAuthenticated } from '../auth/store';
import { homePathFor } from '../auth/redirect';
import logoUrl from '../../assets/figma/logo.png';
import heroIllustration from '../../assets/figma/hero-illustration.png';
import './LandingPage.css';

/**
 * Public marketing / entry page — mirrors the Figma "Start here" frame
 * (node 160:815): hero + tool strip, How it works, Inside the workspace,
 * FAQs, CTA band and footer. Copy and colors are the design's verbatim.
 */

const TOOLS = ['Microsoft 365', 'Xero', 'Google Drive', 'Dropbox'];

const STEPS = [
  {
    n: '01',
    title: 'Capture',
    body: 'Bring in a document from a connected source or a client upload.',
    tag: 'Microsoft 365',
    theme: 'purple',
  },
  {
    n: '02',
    title: 'File',
    body: 'Match the document to a client. Review uncertain matches.',
    tag: 'Rivermill Trading',
    theme: 'blue',
  },
  {
    n: '03',
    title: 'Verify',
    body: 'Trace the source and verify its integrity in an evidence pack.',
    tag: 'Integrity check passed',
    theme: 'green',
  },
];

const WORKSPACE_FILES = [
  { name: 'VAT return Q3.pdf', status: 'Received' },
  { name: 'Engagement letter.pdf', status: 'Signed' },
  { name: 'Year-end accounts.pdf', status: 'Filed' },
];

const FAQS = [
  {
    q: 'Do my clients need an account?',
    a: 'Clients can use an invitation link to upload requested documents or sign.',
  },
  {
    q: 'Who can see a client file?',
    a: 'Firm Admins grant access directly or through a Work Group.',
  },
  {
    q: 'Can we bring in older files?',
    a: 'Use historical backfill or import existing folders and ZIP archives.',
  },
  {
    q: 'What happens before verification?',
    a: 'Prepare your profile and connect your tools. Capture begins after approval.',
  },
];

function ArrowRight() {
  return (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" aria-hidden="true">
      <path
        d="M4 12h15m0 0-6-6m6 6-6 6"
        stroke="currentColor"
        strokeWidth="2.2"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

export default function LandingPage() {
  const authenticated = useIsAuthenticated();
  const roleName = useAuthStore((s) => s.user?.roleName);
  // Role-aware home for the "Open dashboard" affordance (STAFF → /staff).
  const primaryHref = authenticated ? homePathFor(roleName) : '/register';

  return (
    <div className="lp">
      {/* ── Navigation ────────────────────────────────────────────── */}
      <header className="lp-nav">
        <div className="lp-nav-inner">
          <Link to="/" className="lp-logo" aria-label="Haawks Decloud home">
            <img src={logoUrl} alt="" />
          </Link>
          <nav aria-label="Page sections">
            <a href="#how">How it works</a>
            <a href="#workspace">Workspace</a>
            <a href="#faq">FAQs</a>
          </nav>
          <Link className="lp-signin" to={authenticated ? primaryHref : '/login'}>
            {authenticated ? 'Open dashboard' : 'Sign in'}
            <ArrowRight />
          </Link>
        </div>
      </header>

      <main>
        {/* ── Hero ────────────────────────────────────────────────── */}
        <section className="lp-hero">
          <div>
            <p className="lp-kicker">For UK accountancy practices</p>
            <h1>
              One client file.
              <br />
              Every document.
              <br />
              <em className="lp-serif">Clear evidence.</em>
            </h1>
            <p className="lp-hero-sub">
              Bring scattered documents into one client file. Track who shared, signed or changed
              each record along the way.
            </p>
            <div className="lp-hero-actions">
              <Link className="lp-btn-primary" to={authenticated ? primaryHref : '/register'}>
                {authenticated ? 'Open dashboard' : 'Set up your firm'}
                <ArrowRight />
              </Link>
              <a className="lp-link" href="#workspace">
                Explore the workspace ↓
              </a>
            </div>
          </div>
          <img className="lp-hero-art" src={heroIllustration} alt="" aria-hidden="true" />
        </section>

        {/* ── Connected tools strip ───────────────────────────────── */}
        <section className="lp-tools">
          <span>Connect your existing tools</span>
          {TOOLS.map((t) => (
            <strong key={t}>{t}</strong>
          ))}
        </section>

        {/* ── How it works ────────────────────────────────────────── */}
        <section id="how" className="lp-section">
          <div>
            <h2>How it works</h2>
            <p>Follow a document from arrival to audit.</p>
          </div>
          <div className="lp-steps">
            {STEPS.map((s) => (
              <article key={s.n} className={'lp-step lp-step--' + s.theme}>
                <span className="lp-step-n">{s.n}</span>
                <h3>{s.title}</h3>
                <p>{s.body}</p>
                <footer>{s.tag}</footer>
              </article>
            ))}
          </div>
        </section>

        {/* ── Inside the workspace ────────────────────────────────── */}
        <section id="workspace" className="lp-workspace">
          <div className="lp-workspace-inner">
          <div>
            <h2>Inside the workspace</h2>
            <p className="lp-serif">
              From a client request
              <br />
              to a filed record.
            </p>
            <div className="lp-workspace-body">
              Request a missing document, check the upload and keep its history alongside the client
              file.
            </div>
          </div>
          <div className="lp-preview">
            <p className="lp-preview-crumb">Smart Drive&nbsp; / &nbsp;Client files</p>
            <h3>Rivermill Trading</h3>
            <p>Working papers</p>
            <ul>
              {WORKSPACE_FILES.map((f) => (
                <li key={f.name}>
                  <span className="lp-file-type">PDF</span>
                  <span className="lp-file-name">{f.name}</span>
                  <span className="lp-file-status">{f.status}</span>
                </li>
              ))}
            </ul>
          </div>
          </div>
        </section>

        {/* ── FAQs ────────────────────────────────────────────────── */}
        <section id="faq" className="lp-faq">
          <h2>
            Frequently asked
            <br />
            questions
          </h2>
          <div>
            {FAQS.map((f) => (
              <div key={f.q}>
                <h3>{f.q}</h3>
                <p>{f.a}</p>
              </div>
            ))}
          </div>
        </section>

        {/* ── CTA band ────────────────────────────────────────────── */}
        <section className="lp-cta">
          <div className="lp-cta-band">
            <div>
              <h2>Bring your client files together.</h2>
              <p>Start with your firm details and connect the tools your practice uses.</p>
            </div>
            <Link className="lp-cta-btn" to={primaryHref}>
              Set up your firm
              <ArrowRight />
            </Link>
          </div>
        </section>
      </main>

      {/* ── Footer ───────────────────────────────────────────────── */}
      <footer className="lp-footer">
        <div className="lp-footer-grid">
          <div>
            <span className="lp-footer-brand">
              <img src={logoUrl} alt="" />
              Haawks Decloud
            </span>
            <p>Document management for UK accountancy practices.</p>
          </div>
          <nav aria-label="Explore">
            <h3>Explore</h3>
            <a href="#how">How it works</a>
            <a href="#workspace">Workspace</a>
            <a href="#faq">FAQs</a>
          </nav>
          <nav aria-label="Your firm">
            <h3>Your firm</h3>
            <Link to="/login">Sign in&nbsp; →</Link>
            <Link to="/register">Set up your firm&nbsp; →</Link>
          </nav>
        </div>
        <div className="lp-footer-bottom">
          <span>Haawks Decloud</span>
          <button type="button" onClick={() => window.scrollTo({ top: 0, behavior: 'smooth' })}>
            Back to top&nbsp; ↑
          </button>
        </div>
      </footer>
    </div>
  );
}
