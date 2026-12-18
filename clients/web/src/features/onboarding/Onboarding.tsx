import { useEffect, useId, useRef, useState, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { createPortal } from 'react-dom';
import { useAuthStore } from '../auth/store';
import { OtpInput } from '../../components/ui';
import { countryList } from '../../lib/countries';
import './flows.css';

export const steps = [
  'Firm Details',
  'Verification',
  'Administrator',
  'Firm Configuration',
  'Integrations',
  'Review & Approval',
];
const headings = ['Firm Details', 'Verification Details', 'Firm Administrator', ...steps.slice(3)];
const descriptions = [
  'Provide your firm’s core information.',
  'Regulatory and registration information for your firm.',
  'Add the primary administrator for your firm and set up multi-factor authentication (MFA).',
  'Tell us about your practice.',
  'Connect your tools now or continue and set them up later.',
  'Check your details before submitting your firm for verification.',
];
const fields = [
  [
    'Legal name',
    'Trading name',
    'Registered address',
    'Postcode',
    'Country',
    'Business email',
    'Phone',
    'Website',
    'Billing contact',
  ],
  [
    'AML supervisor',
    'Membership / registration number',
    'Type of firm',
    'Companies House number',
    'ACSP registration',
  ],
  ['Full name', 'Job title', 'Work email', 'Mobile number', 'Password', 'Confirm password'],
  ['Number of staff', 'Approximate number of clients'],
];
const choices: Record<string, string[]> = {
  Country: countryList.map(([, name]) => name),
  'AML supervisor': ['ICAEW', 'ACCA', 'AAT', 'ICAS', 'HMRC', 'Other'],
  'Type of firm': [
    'Limited company (Ltd)',
    'Limited liability partnership (LLP)',
    'Partnership',
    'Sole practitioner',
  ],
};
const countryCodesByName = new Map(countryList.map(([code, name]) => [name, code]));
const fieldIcons: Record<string, string> = {
  'Business email': 'mail.svg',
  'Work email': 'mail.svg',
  Phone: 'phone.svg',
  'Mobile number': 'phone.svg',
  Website: 'link.svg',
  'Billing contact': 'profile.svg',
  Password: 'lock.svg',
  'Confirm password': 'lock.svg',
};

function CountryDropdown({
  value,
  onChange,
}: {
  value: string;
  onChange: (value: string) => void;
}) {
  const [open, setOpen] = useState(false);
  const [activeIndex, setActiveIndex] = useState(0);
  const [menuPosition, setMenuPosition] = useState<{
    top: number;
    left: number;
    width: number;
    maxHeight: number;
    fontSize: string;
  } | null>(null);
  const id = useId();
  const rootRef = useRef<HTMLDivElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const menuRef = useRef<HTMLUListElement>(null);
  const optionRefs = useRef<Array<HTMLLIElement | null>>([]);
  const selectedIndex = countryList.findIndex(([, name]) => name === value);

  function measureMenu() {
    const trigger = triggerRef.current;
    if (!trigger) return null;
    const rect = trigger.getBoundingClientRect();

    return {
      top: rect.bottom + 4,
      left: rect.left,
      width: rect.width,
      maxHeight: Math.min(192, Math.max(38, window.innerHeight - rect.bottom - 8)),
      fontSize: window.getComputedStyle(trigger).fontSize,
    };
  }

  function openMenu(index = selectedIndex >= 0 ? selectedIndex : 0) {
    setActiveIndex(index);
    setMenuPosition(measureMenu());
    setOpen(true);
  }

  useEffect(() => {
    if (!open) return;

    const closeOnOutsidePointer = (event: PointerEvent) => {
      if (
        event.target instanceof Node &&
        !rootRef.current?.contains(event.target) &&
        !menuRef.current?.contains(event.target)
      ) {
        setOpen(false);
      }
    };
    const repositionMenu = () => setMenuPosition(measureMenu());

    document.addEventListener('pointerdown', closeOnOutsidePointer);
    window.addEventListener('resize', repositionMenu);
    window.addEventListener('scroll', repositionMenu, true);

    return () => {
      document.removeEventListener('pointerdown', closeOnOutsidePointer);
      window.removeEventListener('resize', repositionMenu);
      window.removeEventListener('scroll', repositionMenu, true);
    };
  }, [open]);

  useEffect(() => {
    if (open) optionRefs.current[activeIndex]?.scrollIntoView({ block: 'nearest' });
  }, [activeIndex, open]);

  function chooseCountry(index: number) {
    onChange(countryList[index][1]);
    setOpen(false);
    triggerRef.current?.focus();
  }

  function handleKeyDown(event: React.KeyboardEvent<HTMLButtonElement>) {
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault();
      const direction = event.key === 'ArrowDown' ? 1 : -1;
      if (!open) {
        openMenu(selectedIndex >= 0 ? selectedIndex : direction > 0 ? 0 : countryList.length - 1);
      } else {
        setActiveIndex((index) => (index + direction + countryList.length) % countryList.length);
      }
    } else if (event.key === 'Home' || event.key === 'End') {
      event.preventDefault();
      if (!open) openMenu(event.key === 'Home' ? 0 : countryList.length - 1);
      else setActiveIndex(event.key === 'Home' ? 0 : countryList.length - 1);
    } else if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      if (open) chooseCountry(activeIndex);
      else openMenu();
    } else if (event.key === 'Escape' && open) {
      event.preventDefault();
      setOpen(false);
    }
  }

  return (
    <>
      <div className="country-dropdown" ref={rootRef}>
        <button
          ref={triggerRef}
          type="button"
          role="combobox"
          aria-label="Country"
          aria-haspopup="listbox"
          aria-expanded={open}
          aria-controls={`${id}-listbox`}
          aria-activedescendant={open ? `${id}-option-${activeIndex}` : undefined}
          aria-required="true"
          className="country-dropdown-trigger"
          onClick={() => (open ? setOpen(false) : openMenu(0))}
          onKeyDown={handleKeyDown}
          onBlur={() => setOpen(false)}
        >
          <span>{value || 'Select a country'}</span>
          <span className="country-dropdown-arrow" aria-hidden="true" />
        </button>
      </div>
      {open && menuPosition
        ? createPortal(
            <ul
              ref={menuRef}
              id={`${id}-listbox`}
              role="listbox"
              aria-label="Country options"
              className="country-dropdown-menu"
              style={menuPosition}
            >
              {countryList.map(([, name], index) => (
                <li
                  id={`${id}-option-${index}`}
                  key={name}
                  ref={(element) => {
                    optionRefs.current[index] = element;
                  }}
                  role="option"
                  aria-selected={value === name}
                  className={index === activeIndex ? 'is-active' : undefined}
                  onMouseDown={(event) => event.preventDefault()}
                  onMouseEnter={() => setActiveIndex(index)}
                  onClick={() => chooseCountry(index)}
                >
                  {name}
                </li>
              ))}
            </ul>,
            document.body,
          )
        : null}
    </>
  );
}

const services = [
  'Annual accounts',
  'Bookkeeping',
  'VAT returns',
  'Payroll',
  'Self Assessment',
  'Corporation Tax',
];
/** Provider name → official brand-logo asset (exported from the Figma frame). */
const providerLogos: Record<string, string> = {
  'Microsoft 365': 'logo-microsoft.png',
  Xero: 'logo-xero.png',
  'Google Drive': 'logo-gdrive.png',
  Dropbox: 'logo-dropbox.png',
};
const providers = ['Microsoft 365', 'Xero', 'Google Drive', 'Dropbox'];
const examples = [
  [
    'Brightview & Co. Accountants',
    'Brightview & Co.',
    '12 King Street, London',
    'EC2A 2BX',
    'United Kingdom',
    'info@brightview.co.uk',
    '+44 20 7123 4567',
    'www.brightview.co.uk',
    'accounts@brightview.co.uk',
  ],
  ['ICAEW', 'AE123456', 'Limited company (Ltd)', '12345678', 'ACSP123456'],
  ['Sarah Mitchell', 'Practice Manager', 'sarah.m@brightview.co.uk', '+44 7700 900123', '', ''],
  ['12', '150'],
];
const sample = Object.fromEntries(
  fields.flatMap((row, i) => row.map((field, j) => [field, examples[i][j]])),
);
const draftKey = 'haawks.registration.draft.v1';
type Draft = Record<string, string>;
function readDraft(preview = false): Draft {
  try {
    const storage = preview ? sessionStorage : localStorage;
    const saved = JSON.parse(storage.getItem(preview ? draftKey + '.preview' : draftKey) || '{}');
    return Object.fromEntries(
      Object.entries(saved).filter(
        ([key, value]) => !key.toLowerCase().includes('password') && typeof value === 'string',
      ),
    ) as Draft;
  } catch {
    return {};
  }
}
export function Art({ name, className = '' }: { name: string; className?: string }) {
  const assets = import.meta.glob<string>([
    '../../assets/figma/*.svg',
    '../../assets/figma/practice.png',
    '../../assets/figma/onboard-art.png',
    '../../assets/figma/logo-microsoft.png',
    '../../assets/figma/logo-xero.png',
    '../../assets/figma/logo-gdrive.png',
    '../../assets/figma/logo-dropbox.png',
  ], {
    eager: true,
    import: 'default',
    query: '?url',
  });
  return <img className={className} src={assets['../../assets/figma/' + name]} alt="" />;
}
export function Brand() {
  return <div className="flow-brand" role="img" aria-label="Haawks Decloud" />;
}

export default function Onboarding({
  initial = 0,
  preview = false,
}: {
  initial?: number;
  preview?: boolean;
}) {
  const [step, setStep] = useState(initial);
  const [data, setData] = useState<Draft>(() =>
    preview
      ? { ...sample, services: services.slice(0, 3).join(', '), ...readDraft(true) }
      : { Country: 'United Kingdom', ...readDraft() },
  );
  const [code, setCode] = useState('');
  const [accepted, setAccepted] = useState(false);
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const [submitted, setSubmitted] = useState(initial === 7);
  const [tenantId] = useState(() => crypto.randomUUID());
  const navigate = useNavigate();
  const register = useAuthStore((s) => s.register);
  const pending = step === 7;
  const enrollment = step === 6;
  const active = enrollment ? 2 : step;
  function update(key: string, value: string) {
    setData((old) => ({ ...old, [key]: value }));
  }
  function move(next: number) {
    setStep(next);
    setMessage('');
  }
  function saveDraft() {
    try {
      const storage = preview ? sessionStorage : localStorage;
      storage.setItem(
        preview ? draftKey + '.preview' : draftKey,
        JSON.stringify(
          Object.fromEntries(
            Object.entries(data).filter(([k]) => !k.toLowerCase().includes('password')),
          ),
        ),
      );
      setMessage(
        preview
          ? 'Preview draft saved for this visit.'
          : 'Draft saved on this device. Enter your password again when you return.',
      );
    } catch {
      setMessage('This browser could not save the draft.');
    }
  }
  async function advance(e: FormEvent) {
    e.preventDefault();
    if (busy) return;
    if (step === 2 && data.Password !== data['Confirm password'])
      return setMessage('Enter matching passwords.');
    if (step === 3 && !data.services) return setMessage('Select at least one service.');
    if (step === 5) {
      if (!accepted) return;
      if (!preview && !submitted) {
        const countryCode = countryCodesByName.get(data.Country);
        if (!countryCode) return setMessage('Select a valid country.');
        setBusy(true);
        const profileFields = [
          'Trading name',
          'Registered address',
          'Business email',
          'Phone',
          'Website',
          'Billing contact',
          'AML supervisor',
          'Membership / registration number',
          'Type of firm',
          'ACSP registration',
          'Full name',
          'Job title',
          'Mobile number',
          'Number of staff',
          'Approximate number of clients',
          'services',
        ];
        const onboardingProfile = Object.fromEntries(
          profileFields.filter((k) => data[k]).map((k) => [k, data[k]]),
        );
        const ok = await register({
          tenantId,
          onboardingProfile,
          firmName: data['Legal name'],
          adminEmail: data['Work email'],
          adminPassword: data.Password,
          companyNumber: data['Companies House number'] || undefined,
          postcode: data.Postcode,
          country: countryCode,
        });
        setBusy(false);
        if (!ok)
          return setMessage(
            useAuthStore.getState().error?.message || 'Registration failed. Please try again.',
          );
        try {
          localStorage.removeItem(draftKey);
        } catch {
          /* Registration already succeeded. */
        }
        setData((old) => ({ ...old, Password: '', 'Confirm password': '' }));
      }
      setSubmitted(true);
      move(7);
      return;
    }
    if (enrollment) {
      if (preview && code.length === 6) move(3);
      return;
    }
    move(step === 2 && preview ? 6 : step + 1);
  }
  /** Figma "and-list": first item verbatim, the rest softened ("Bookkeeping"
   *  → "bookkeeping", acronyms like "VAT" kept) and joined ", … and …" —
   *  e.g. "Annual accounts, bookkeeping and VAT returns". */
  const andList = (raw?: string) => {
    const items = (raw || '').split(', ').filter(Boolean);
    if (items.length <= 1) return items[0] || '';
    const soft = (s: string) =>
      s
        .split(' ')
        .map((w) => (/^[A-Z0-9]{2,}$/.test(w) ? w : w.toLowerCase()))
        .join(' ');
    const tail = items.slice(1).map(soft);
    const joined = tail.length > 1 ? tail.slice(0, -1).join(', ') + ' and ' + tail[tail.length - 1] : tail[0];
    return items[0] + ', ' + joined;
  };
  const summary = [
    {
      label: 'Firm details',
      value: [data['Legal name'], [data['Registered address'], data.Postcode].filter(Boolean).join(' ')]
        .filter(Boolean)
        .join(' · '),
    },
    {
      label: 'Verification',
      value: [
        data['Type of firm']?.replace(' (Ltd)', ''),
        data['Companies House number'] ? 'Companies House ' + data['Companies House number'] : '',
        [data['AML supervisor'], data['Membership / registration number']].filter(Boolean).join(' '),
      ]
        .filter(Boolean)
        .join(' · '),
    },
    {
      label: 'Firm administrator',
      value: [data['Full name'], data['Job title'], data['Work email']].filter(Boolean).join(' · '),
    },
    {
      label: 'Firm configuration',
      value: [
        data['Number of staff'] ? data['Number of staff'] + ' staff' : '',
        data['Approximate number of clients']
          ? 'About ' + data['Approximate number of clients'] + ' clients'
          : '',
        andList(data.services),
      ]
        .filter(Boolean)
        .join(' · '),
    },
    {
      label: 'Integrations',
      value: 'No tools connected. You can connect them after onboarding.',
    },
  ];
  return (
    <main className="flow onboarding">
      {!preview && (
        <a className="onb-back" href="/">&larr; Back to home</a>
      )}
      <div className="wizard">
        <aside className="wizard-sidebar">
          <Brand />
          <h3>{pending ? data['Legal name'] : 'Firm Onboarding'}</h3>
          <ol>
            {(pending
              ? ['Application submitted', 'Verification pending', 'Workspace activation']
              : steps
            ).map((name, i) => (
              <li className={(pending ? i === 1 : active === i) ? 'selected' : ''} key={name}>
                <span>{i + 1}</span>
                {name}
              </li>
            ))}
          </ol>
          <Art name="onboard-art.png" className="practice-art" />
        </aside>
        {pending ? (
          <section className="wizard-body">
            <header>
              <div>
                <h1>Verification pending</h1>
                <p>{data['Legal name']}</p>
              </div>
              <small className="pill">Under review</small>
            </header>
            <aside className="notice">
              <h2>
                {preview
                  ? 'Your application is with Haawks for review.'
                  : 'Your firm and administrator account are registered.'}
              </h2>
              <p>
                {preview
                  ? 'Your documents will start organising as soon as you’re verified.'
                  : 'Sign in with your registered email to verify your account.'}
              </p>
            </aside>
            <h3>While you wait</h3>
            {['Firm profile', 'Team invitations', 'Integrations'].map((title, i) => (
              <div className="flow-row" key={title}>
                <Art name={['building.svg', 'team.svg', 'connections.svg'][i]} />
                <div>
                  <b>{title}</b>
                  <p>
                    {
                      [
                        'Review your firm and administrator details.',
                        'Invite colleagues while verification is in progress.',
                        'Connect Microsoft 365 or Xero ahead of approval.',
                      ][i]
                    }
                  </p>
                </div>
                <button
                  type="button"
                  onClick={() =>
                    i === 0
                      ? move(5)
                      : i === 2
                        ? move(4)
                        : navigate(preview ? '/designs/invite-staff' : '/team')
                  }
                >
                  {['View profile', 'Invite staff', 'Manage connections'][i]}
                </button>
              </div>
            ))}
            <p className="notice">Document capture and historical import · Paused</p>
            <Link to="/login">Go to sign in</Link>
          </section>
        ) : (
          <form className="wizard-body" onSubmit={advance}>
            <header>
              <div>
                <h1>Firm Onboarding</h1>
                <p>Set up your firm on Haawks Decloud in a few simple steps.</p>
              </div>
              <div className="step-badge">
                Step {active + 1} of 6
                <div>
                  {steps.map((_, i) => (
                    <i className={i <= active ? 'on' : ''} key={i} />
                  ))}
                </div>
              </div>
            </header>
            <section className="flow-card">
              <div className="card-title">
                <Art
                  name={
                    [
                      'building.svg',
                      'account.svg',
                      'person.svg',
                      'person.svg',
                      'connections.svg',
                      'review.svg',
                    ][active]
                  }
                />
                <div>
                  <h2>{enrollment ? 'Set up Firm Admin MFA' : step + 1 + '. ' + headings[step]}</h2>
                  <p>
                    {enrollment
                      ? 'Protect your account with a code from your authenticator app.'
                      : descriptions[step]}
                  </p>
                </div>
              </div>
              {enrollment ? (
                <>
                  <h3>1. Add your account</h3>
                  <p>In your authenticator app, choose manual entry and select a time-based key.</p>
                  <div className="notice">
                    <p>Account name</p>
                    <b>Haawks Decloud · {data['Work email']}</b>
                    <p>Setup key · demo only</p>
                    <b>JBSW Y3DP EHPK 3PXP</b>
                  </div>
                  <h3>2. Enter the 6-digit code</h3>
                  <p>Use the current code shown for this account in your authenticator app.</p>
                  <OtpInput value={code} onChange={setCode} />
                </>
              ) : (
                <>
                  {fields[step] && (
                    <div className="field-grid">
                      {fields[step].map((name) => {
                        const optional =
                          ['Trading name', 'Website', 'Billing contact', 'ACSP registration'].includes(
                            name,
                          ) ||
                          (name === 'Companies House number' &&
                            !data['Type of firm']?.startsWith('Limited'));
                        const type = name.toLowerCase().includes('password')
                          ? 'password'
                          : /email|Billing contact/i.test(name)
                            ? 'email'
                            : /Number of staff|number of clients/.test(name)
                              ? 'number'
                              : /Phone|Mobile/.test(name)
                                ? 'tel'
                                : 'text';
                        const attrs = {
                          value: data[name] || '',
                          required: !optional,
                          onChange: (
                            e: React.ChangeEvent<
                              HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement
                            >,
                          ) => update(name, e.target.value),
                        };
                        const hint =
                          name === 'Companies House number'
                            ? 'Can be checked automatically via Companies House.'
                            : undefined;
                        return (
                          <label className={(name === 'Registered address' ? 'wide' : '') + (hint ? ' has-hint' : '')} key={name}>
                            {name} {optional ? <small>(optional)</small> : <em>*</em>}
                            {name === 'Country' ? (
                              <CountryDropdown
                                value={data.Country || ''}
                                onChange={(value) => update(name, value)}
                              />
                            ) : choices[name] ? (
                              <select {...attrs}>
                                <option value="">Select an option</option>
                                {choices[name].map((option) => (
                                  <option key={option}>{option}</option>
                                ))}
                              </select>
                            ) : name === 'Registered address' ? (
                              <textarea {...attrs} />
                            ) : (
                              <span className="field-control">
                                {fieldIcons[name] && <Art name={fieldIcons[name]} />}
                                <input
                                  {...attrs}
                                  type={type}
                                  min={type === 'number' ? 0 : undefined}
                                  autoComplete={type === 'password' ? 'new-password' : undefined}
                                  placeholder={type === 'password' ? '' : sample[name]}
                                />
                              </span>
                            )}
                            {hint ? <span className="field-hint">{hint}</span> : null}
                          </label>
                        );
                      })}
                    </div>
                  )}
                  {step === 1 && (
                    <p className="notice">
                      Provide the relevant regulatory and registration details for your firm.
                      Companies House number is only required for Limited companies and LLPs.
                    </p>
                  )}
                  {step === 2 && (
                    <div className="notice mfa-box">
                      <div>
                        <b>Multi-Factor Authentication (MFA)</b>
                        <p>MFA is compulsory for the Firm Administrator to keep your account secure.</p>
                      </div>
                      <span className="mfa-switch" role="img" aria-label="MFA enabled">
                        <i />
                      </span>
                    </div>
                  )}
                  {step === 3 && (
                    <fieldset>
                      <legend>Services offered *</legend>
                      <div className="field-grid">
                        {services.map((service) => {
                          const selected = data.services?.split(', ').filter(Boolean) || [];
                          return (
                            <label className="check-row" key={service}>
                              <input
                                type="checkbox"
                                checked={selected.includes(service)}
                                onChange={(e) =>
                                  update(
                                    'services',
                                    (e.target.checked
                                      ? [...selected, service]
                                      : selected.filter((s) => s !== service)
                                    ).join(', '),
                                  )
                                }
                              />
                              {service}
                            </label>
                          );
                        })}
                      </div>
                    </fieldset>
                  )}
                  {step === 4 && (
                    <>
                      {providers.map((p, i) => (
                        <div className="flow-row" key={p}>
                          <span className="monogram provider-tile">
                            <Art name={providerLogos[p]} className="provider-logo" />
                          </span>
                          <div>
                            <b>{p}</b>
                            <p>
                              {
                                [
                                  'OneDrive and SharePoint files. Mailbox access is per user.',
                                  'Import client contacts and supporting documents.',
                                  'Capture documents from selected folders.',
                                  'Capture documents from selected folders.',
                                ][i]
                              }
                            </p>
                          </div>
                          <button
                            type="button"
                            onClick={() =>
                              preview
                                ? setMessage(p + ' connections are unavailable in this deployment.')
                                : navigate('/connections')
                            }
                          >
                            {preview ? 'Connect' : 'Manage connections'}
                          </button>
                        </div>
                      ))}
                      <p className="notice">
                        Document capture and historical import begin after your firm is verified.
                      </p>
                    </>
                  )}
                  {step === 5 && (
                    <>
                      {summary.map((row, i) => (
                        <div className="flow-row" key={row.label}>
                          <div>
                            <b>{row.label}</b>
                            <p>{row.value || '—'}</p>
                          </div>
                          {!submitted && (
                            <button type="button" onClick={() => move(i)}>
                              Edit
                            </button>
                          )}
                        </div>
                      ))}
                      {!submitted && (
                        <label className="check-row notice">
                          <input
                            type="checkbox"
                            required
                            checked={accepted}
                            onChange={(e) => setAccepted(e.target.checked)}
                          />
                          <span>
                            I accept the following agreements on behalf of the firm.
                            <br />
                            <small>
                              Terms of Service · Acceptable Use Policy · Data Processing Agreement
                            </small>
                          </span>
                        </label>
                      )}
                    </>
                  )}
                </>
              )}
            </section>
            {message && (
              <p role="status" className="notice">
                {message}
              </p>
            )}
            <footer>
              {step > 0 && (
                <button type="button" onClick={() => move(enrollment ? 2 : step - 1)}>
                  ← Back
                </button>
              )}
              <div />
              {/* Figma shows "Skip for now" only on step 1 (Firm Details). */}
              {!enrollment && !submitted && step === 0 && (
                <button
                  type="button"
                  className="skip"
                  onClick={() => move(step + 1)}
                >
                  Skip for now
                </button>
              )}
              {!enrollment && !submitted && (
                <button type="button" onClick={saveDraft}>
                  Save draft
                </button>
              )}
              {submitted ? (
                <button type="button" className="primary" onClick={() => move(7)}>
                  Verification status
                </button>
              ) : (
                <button
                  className="primary"
                  disabled={busy || (step === 5 && !accepted) || (enrollment && code.length !== 6)}
                >
                  {busy
                    ? 'Submitting…'
                    : enrollment
                      ? 'Verify and continue'
                      : step === 5
                        ? 'Submit for verification'
                        : 'Next: ' + steps[step + 1]}{' '}
                  →
                </button>
              )}
            </footer>
          </form>
        )}
      </div>
    </main>
  );
}
