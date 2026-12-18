import { describe, expect, it } from 'vitest';
import {
  TIMEZONES,
  defaultTimezone,
  findTimezone,
  utcOffsetLabel,
  utcMsToZonedWallClock,
  zonedWallClockToUtcMs,
} from './timezones';

describe('TIMEZONES list', () => {
  it('has unique zone ids', () => {
    const ids = TIMEZONES.map((t) => t.zone);
    expect(new Set(ids).size).toBe(ids.length);
  });

  it('includes the PRD example zones', () => {
    for (const z of ['Asia/Kolkata', 'Europe/London', 'America/New_York', 'Asia/Dubai']) {
      expect(TIMEZONES.some((t) => t.zone === z)).toBe(true);
    }
  });

  it('every listed zone is resolvable by Intl', () => {
    for (const t of TIMEZONES) {
      expect(new Date().toLocaleString('en-US', { timeZone: t.zone })).toBeTruthy();
    }
  });
});

describe('zonedWallClockToUtcMs / utcMsToZonedWallClock', () => {
  it('round-trips a wall clock in a fixed-offset zone', () => {
    // 2033-01-01 12:30 in UTC == 1735715400000 + 4500000… use a known instant:
    const utc = Date.UTC(2033, 0, 1, 12, 30, 0); // 2033-01-01T12:30:00Z
    expect(utcMsToZonedWallClock(utc, 'UTC')).toBe('2033-01-01T12:30');
    expect(zonedWallClockToUtcMs('2033-01-01T12:30', 'UTC')).toBe(utc);
  });

  it('computes the UTC instant for a wall clock entered in Asia/Kolkata (IST, UTC+05:30)', () => {
    // 2033-01-01 12:30 local in Kolkata = 07:00 UTC that day.
    const utc = zonedWallClockToUtcMs('2033-01-01T12:30', 'Asia/Kolkata');
    expect(utc).toBe(Date.UTC(2033, 0, 1, 7, 0, 0));
  });

  it('computes the UTC instant for a wall clock entered in Europe/London', () => {
    // 2033-01-01 is winter → London is UTC+00:00 (GMT). 12:30 local = 12:30 UTC.
    expect(zonedWallClockToUtcMs('2033-01-01T12:30', 'Europe/London')).toBe(Date.UTC(2033, 0, 1, 12, 30, 0));
    // Summer → London is UTC+01:00 (BST). 12:30 local = 11:30 UTC.
    expect(zonedWallClockToUtcMs('2033-06-15T12:30', 'Europe/London')).toBe(Date.UTC(2033, 5, 15, 11, 30, 0));
  });

  it('computes the UTC instant for a wall clock entered in America/New_York', () => {
    // 2033-01-01 is winter → New York is UTC-05:00 (EST). 12:30 local = 17:30 UTC.
    expect(zonedWallClockToUtcMs('2033-01-01T12:30', 'America/New_York')).toBe(Date.UTC(2033, 0, 1, 17, 30, 0));
  });

  it('computes the UTC instant for a wall clock entered in Asia/Dubai (UTC+04:00)', () => {
    // 2033-01-01 12:30 local in Dubai = 08:30 UTC.
    expect(zonedWallClockToUtcMs('2033-01-01T12:30', 'Asia/Dubai')).toBe(Date.UTC(2033, 0, 1, 8, 30, 0));
  });

  it('re-renders a stored instant back to the entered zone wall clock', () => {
    const utc = Date.UTC(2033, 0, 1, 7, 0, 0);
    expect(utcMsToZonedWallClock(utc, 'Asia/Kolkata')).toBe('2033-01-01T12:30');
  });

  it('accounts for the DST shift within a zone (same wall clock ≠ same instant)', () => {
    // The 15 June local wall clock is 1 UTC hour later than the 15 June UTC
    // clock (London is BST in summer) — the winter date has no such shift.
    const summer = zonedWallClockToUtcMs('2033-06-15T12:30', 'Europe/London');
    expect(summer).toBe(Date.UTC(2033, 5, 15, 12, 30) - 3600000); // 11:30 UTC
    const winter = zonedWallClockToUtcMs('2033-01-01T12:30', 'Europe/London');
    expect(winter).toBe(Date.UTC(2033, 0, 1, 12, 30)); // 12:30 UTC (GMT)
    // Each stored instant re-renders to the wall clock it was entered with:
    expect(utcMsToZonedWallClock(winter, 'Europe/London')).toBe('2033-01-01T12:30');
    expect(utcMsToZonedWallClock(summer, 'Europe/London')).toBe('2033-06-15T12:30');
  });
});

describe('utcOffsetLabel / defaultTimezone / findTimezone', () => {
  it('formats UTC offsets with sign and padding', () => {
    expect(utcOffsetLabel('UTC')).toBe('UTC+00:00');
    expect(utcOffsetLabel('Asia/Kolkata')).toBe('UTC+05:30');
    expect(utcOffsetLabel('Asia/Dubai')).toBe('UTC+04:00');
  });

  it('shows a negative sign for west-of-UTC zones', () => {
    // 2033-01-01 winter → New York is UTC-05:00.
    expect(utcOffsetLabel('America/New_York', Date.UTC(2033, 0, 1))).toBe('UTC-05:00');
  });

  it('findTimezone matches curated entries and returns null for unknowns', () => {
    expect(findTimezone('Asia/Kolkata')?.label).toContain('India');
    expect(findTimezone('Nope/Nope')).toBeNull();
    expect(findTimezone(null)).toBeNull();
  });

  it('defaultTimezone returns the caller browser zone', () => {
    expect(defaultTimezone()).toBeTruthy();
  });
});
