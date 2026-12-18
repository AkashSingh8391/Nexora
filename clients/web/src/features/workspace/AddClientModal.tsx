import { useEffect, useState, type FormEvent } from 'react';
import { clientsApi, CLIENT_TYPES, clientTypeLabel, type ClientType } from '../../lib/api/clients';
import { apiErrorDetail } from '../../lib/api/error';
import { useToast } from '../../components/ui';
import './firm-dashboard.css';

/**
 * New-client modal wired to the Client Management module
 * (`POST /api/v1/clients`).
 *
 * Before P1 this called `teamApi.addMember` (invite a CLIENT-role team
 * member + invitation email). That is the TEAM flow and is a different
 * data source; a firm CLIENT record now goes through `clientsApi.create`,
 * which also auto-creates the client's dedicated client file.
 */
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

interface AddClientModalProps {
  open: boolean;
  onClose: () => void;
  /** Fired after the client record is created so the list can refetch. */
  onAdded: () => void;
  /** Preselect a client type (e.g. from a dashboard CTA). */
  initialType?: ClientType;
}

export default function AddClientModal({ open, onClose, onAdded, initialType }: AddClientModalProps) {
  const toast = useToast();
  const [name, setName] = useState('');
  const [email, setEmail] = useState('');
  const [phone, setPhone] = useState('');
  const [type, setType] = useState<ClientType>(initialType ?? CLIENT_TYPES[0]);
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [submitting, setSubmitting] = useState(false);
  const [done, setDone] = useState(false);

  useEffect(() => {
    if (!open) setErrors({});
  }, [open]);

  if (!open) return null;

  function dismiss() {
    if (submitting) return;
    reset();
    onClose();
  }

  function reset() {
    setName('');
    setEmail('');
    setPhone('');
    setType(initialType ?? CLIENT_TYPES[0]);
    setErrors({});
    setSubmitting(false);
    setDone(false);
  }

  function validate(): boolean {
    const e: Record<string, string> = {};
    if (!name.trim()) e.name = 'Client name is required.';
    if (!email.trim()) {
      e.email = 'Email is required.';
    } else if (!EMAIL_RE.test(email.trim())) {
      e.email = 'Enter a valid email address.';
    }
    setErrors(e);
    return Object.keys(e).length === 0;
  }

  async function submit(ev: FormEvent) {
    ev.preventDefault();
    if (!validate()) return;
    setSubmitting(true);
    try {
      await clientsApi.create({
        name: name.trim(),
        clientType: type,
        emails: [email.trim()],
        phone: phone.trim() || null,
      });
      onAdded();
      setDone(true);
      toast.push('success', 'Client created', `${name.trim()} · ${clientTypeLabel(type)}`);
      setTimeout(() => {
        reset();
        onClose();
      }, 900);
    } catch (err) {
      const detail = apiErrorDetail(err);
      const isDup = /already exists/i.test(detail);
      setErrors(isDup ? { form: `A client named “${name.trim()}” already exists in this firm.` } : { form: detail });
      toast.push('error', 'Could not create client', detail);
      setSubmitting(false);
    }
  }

  if (done) {
    return (
      <div className="fd-overlay">
        <div className="fd-modal" role="dialog" aria-modal="true" aria-label="Client added">
          <div style={{ textAlign: 'center', padding: '12px 0' }}>
            <div style={{ fontSize: 40, marginBottom: 8 }}>&#10003;</div>
            <h3 style={{ margin: '0 0 6px', fontSize: 20, fontWeight: 700, color: '#211d36' }}>Client created</h3>
            <p style={{ margin: 0, fontSize: 13, color: '#625e74' }}>
              {name.trim()} is set up in the firm with a dedicated client file.
            </p>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget) dismiss(); }}>
      <form className="fd-modal fd-modal--new-client" onClick={(e) => e.stopPropagation()} onSubmit={submit} role="dialog" aria-modal="true" aria-label="New Client">
        <h3>New Client</h3>

        {errors.form && <p className="fd-field-error" style={{ marginBottom: 14 }}>{errors.form}</p>}

        <label className="fd-field" htmlFor="nc-name">
          <span>Client name</span>
          <input
            id="nc-name"
            value={name}
            onChange={(e) => {
              const value = e.target.value;
              setName(value);
              setErrors(old => ({ ...old, form: '', name: value.trim() ? '' : old.name }));
            }}
            placeholder="e.g. Rivermill Trading Ltd"
            autoFocus
            disabled={submitting}
          />
          {errors.name && <em className="fd-field-error">{errors.name}</em>}
        </label>

        <label className="fd-field" htmlFor="nc-email">
          <span>Client email</span>
          <input
            id="nc-email"
            type="email"
            value={email}
            onChange={(e) => {
              const value = e.target.value;
              setEmail(value);
              setErrors(old => ({ ...old, form: '', email: EMAIL_RE.test(value.trim()) ? '' : old.email }));
            }}
            placeholder="accounts@client.com"
            disabled={submitting}
          />
          {errors.email && <em className="fd-field-error">{errors.email}</em>}
        </label>

        <label className="fd-field" htmlFor="nc-phone">
          <span>Phone <em style={{ fontWeight: 400, color: '#8b8798' }}>(optional)</em></span>
          <input
            id="nc-phone"
            value={phone}
            onChange={(e) => setPhone(e.target.value)}
            placeholder="020 1234 5678"
            disabled={submitting}
          />
        </label>

        <label className="fd-field" htmlFor="nc-type">
          <span>Client type</span>
          <select
            id="nc-type"
            value={type}
            onChange={(e) => setType(e.target.value as ClientType)}
            disabled={submitting}
          >
            {CLIENT_TYPES.map((t) => (
              <option key={t} value={t}>{clientTypeLabel(t)}</option>
            ))}
          </select>
        </label>

        <p className="fd-new-client-hint">This creates a client in the firm and its dedicated client file.</p>

        <div className="fd-new-client-actions">
          <button type="button" className="fd-btn fd-btn-ghost" onClick={dismiss} disabled={submitting}>Cancel</button>
          <button type="submit" className="fd-btn fd-btn-primary fd-btn-create" disabled={submitting}>
            {submitting ? 'Creating…' : 'Create client'}
          </button>
        </div>
      </form>
    </div>
  );
}
