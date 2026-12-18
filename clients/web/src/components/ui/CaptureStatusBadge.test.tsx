import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { CaptureStatusBadge } from './CaptureStatusBadge';

// Vitest globals are disabled in this repo, so auto-cleanup isn't registered —
// unmount explicitly or later tests would see earlier badges too.
afterEach(() => {
  cleanup();
});

function renderBadge(status: string | null | undefined) {
  return render(<CaptureStatusBadge status={status} />);
}

describe('CaptureStatusBadge', () => {
  it('renders PENDING as a warning-toned "Pending capture" badge', () => {
    renderBadge('PENDING');
    const badge = screen.getByText('Pending capture');
    expect(badge.className).toContain('bg-amber-100'); // warning tone
    expect(badge.tagName).toBe('SPAN');
  });

  it('renders CAPTURED as a success-toned "Captured" badge', () => {
    renderBadge('CAPTURED');
    const badge = screen.getByText('Captured');
    expect(badge.className).toContain('bg-green-100'); // success tone
  });

  it('renders FAILED as a danger-toned "Capture failed" badge', () => {
    renderBadge('FAILED');
    const badge = screen.getByText('Capture failed');
    expect(badge.className).toContain('bg-red-100'); // danger tone
  });

  it('renders nothing when the status is missing or blank', () => {
    const { container } = renderBadge(undefined);
    expect(container.textContent).toBe('');
    const { container: c2 } = renderBadge(null);
    expect(c2.textContent).toBe('');
    const { container: c3 } = renderBadge('');
    expect(c3.textContent).toBe('');
  });

  it('falls back to a neutral badge for an unknown non-blank value', () => {
    renderBadge('SOMETHING_NEW');
    const badge = screen.getByText('Capture: SOMETHING_NEW');
    expect(badge.className).toContain('bg-slate-100'); // default tone
    expect(badge.className).not.toContain('bg-red-100'); // never looks like an error
  });
});
