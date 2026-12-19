import { useState } from 'react';
import type { FormEvent } from 'react';
import { Link, useNavigate } from 'react-router-dom';

import { useAuthStore } from './store';
import { countryList } from '../../lib/countries';
import {
  Alert,
  Button,
  Card,
  PasswordInput,
  SectionTitle
} from '../../components/ui';

export default function RegisterPage() {
  const register = useAuthStore((s) => s.register);
  const error = useAuthStore((s) => s.error);
  const clearError = useAuthStore((s) => s.clearError);

  const navigate = useNavigate();

  const [firmName, setFirmName] = useState('');
  const [companyNumber, setCompanyNumber] = useState('');
  const [city, setCity] = useState('');
  const [postcode, setPostcode] = useState('');
  const [country, setCountry] = useState('GB');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [done, setDone] = useState(false);

  async function onSubmit(e: FormEvent) {
    e.preventDefault();
    clearError();

    const ok = await register({
      tenantId: crypto.randomUUID(),
      firmName,
      adminEmail: email.trim(),
      adminPassword: password,
      companyNumber: companyNumber || undefined,
      city: city || undefined,
      postcode: postcode || undefined,
      country,
    });

    if (ok) setDone(true);
  }

  if (done) {
    return (
      <div className="flex min-h-screen items-center justify-center bg-brand-50 px-4">
        <Card className="w-full max-w-sm">
          <SectionTitle hint={`A verification email is on its way to ${email}.`}>
            Firm created
          </SectionTitle>

          <p className="mt-2 text-sm text-slate-500">
            <strong className="text-ink">{firmName}</strong> is set up
            with your admin account in PENDING status. Verify your email
            to activate, then sign in.
          </p>

          <div className="mt-4 flex gap-2">
            <Button
              variant="primary"
              className="w-full"
              onClick={() =>
                navigate('/login', {
                  state: { registered: email }
                })
              }
            >
              Go to sign in
            </Button>
          </div>

          <p className="mt-3 text-center text-xs text-slate-400">
            Add teammates from the <strong>Team</strong> page after you sign in.
          </p>
        </Card>
      </div>
    );
  }

  return (
    <div className="flex min-h-screen items-center justify-center bg-brand-50 px-4">
      <div className="w-full max-w-sm">
        <Card>
          <h1 className="text-xl font-semibold text-brand-900">
            Register your firm
          </h1>

          <p className="mt-1 text-sm text-slate-500">
            Create a new Nexora firm and your admin account.
          </p>

          {error ? (
            <div className="mt-4">
              <Alert>{error.message}</Alert>
            </div>
          ) : null}

          <form onSubmit={onSubmit} className="mt-4 space-y-3">

            {/* Firm Name */}
            <div>
              <label className="block">
                <span className="text-sm font-medium text-slate-700">
                  Firm name *
                </span>

                <input
                  value={firmName}
                  onChange={(e) => setFirmName(e.target.value)}
                  required
                  className="mt-1 w-full rounded-md border border-slate-300 px-3 py-2 text-sm outline-none focus:border-brand-500 focus:ring-1 focus:ring-brand-500"
                  placeholder="Acme & Whitmore LLP"
                />
              </label>
            </div>

            {/* Company Number and Postcode */}
            <div className="grid grid-cols-2 gap-3">
              <input
                value={companyNumber}
                onChange={(e) => setCompanyNumber(e.target.value)}
                className="mt-1 w-full rounded-md border border-slate-300 px-3 py-2 text-sm outline-none focus:border-brand-500 focus:ring-1 focus:ring-brand-500"
                placeholder="Company №"
              />

              <input
                value={postcode}
                onChange={(e) => setPostcode(e.target.value)}
                className="mt-1 w-full rounded-md border border-slate-300 px-3 py-2 text-sm outline-none focus:border-brand-500 focus:ring-1 focus:ring-brand-500"
                placeholder="Postcode"
              />
            </div>

            {/* Admin Email */}
            <div>
              <label className="block">
                <span className="text-sm font-medium text-slate-700">
                  Admin email *
                </span>

                <input
                  type="email"
                  value={email}
                  onChange={(e) => setEmail(e.target.value)}
                  required
                  className="mt-1 w-full rounded-md border border-slate-300 px-3 py-2 text-sm outline-none focus:border-brand-500 focus:ring-1 focus:ring-brand-500"
                  placeholder="you@firm.co.uk"
                />
              </label>
            </div>

            {/* Admin Password */}
            <div>
              <PasswordInput
                label="Admin password *"
                value={password}
                onChange={setPassword}
                hint="12+ characters recommended"
              />
            </div>

            {/* City */}
            <div>
              <label className="block">
                <span className="text-sm font-medium text-slate-700">
                  City
                </span>

                <input
                  value={city}
                  onChange={(e) => setCity(e.target.value)}
                  className="mt-1 w-full rounded-md border border-slate-300 px-3 py-2 text-sm outline-none focus:border-brand-500 focus:ring-1 focus:ring-brand-500"
                  placeholder="Leeds"
                />
              </label>
            </div>

            {/* Country */}
            <div>
              <label className="block">
                <span className="text-sm font-medium text-slate-700">
                  Country *
                </span>

                <select
                  value={country}
                  onChange={(e) => setCountry(e.target.value)}
                  required
                  className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm outline-none focus:border-brand-500 focus:ring-1 focus:ring-brand-500"
                >
                  {countryList.map(([code, name]) => (
                    <option key={code} value={code}>
                      {name}
                    </option>
                  ))}
                </select>
              </label>
            </div>

            {/* Submit */}
            <Button type="submit" className="w-full">
              Create firm
            </Button>

          </form>

          <p className="mt-4 text-center text-xs text-slate-400">
            Already have a firm?{' '}
            <Link
              to="/login"
              className="text-brand-600 hover:text-brand-500"
            >
              Sign in
            </Link>
          </p>
        </Card>
      </div>
    </div>
  );
}
