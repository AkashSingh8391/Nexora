import { describe, expect, it } from 'vitest';
import { homePathFor } from './redirect';

describe('homePathFor', () => {
  it('sends SYSTEM_ADMIN to the platform ops console', () => {
    expect(homePathFor('SYSTEM_ADMIN')).toBe('/admin');
  });

  it('sends STAFF to the dedicated staff dashboard — never the firm dashboard', () => {
    expect(homePathFor('STAFF')).toBe('/staff');
  });

  it('keeps firm roles on the firm dashboard (admin functionality unaffected)', () => {
    for (const role of ['FIRM_ADMIN', 'PARTNER', 'ACCOUNTANT', 'CLIENT', 'READ_ONLY', 'END_USER', undefined, null]) {
      expect(homePathFor(role)).toBe('/dashboard');
    }
  });
});
