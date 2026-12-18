// ── Retention ───────────────────────────────────────────────────────────────
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useMemo, useState } from 'react';
import { TIMEZONES, findTimezone, utcOffsetLabel } from '../timezones';

/** Searchable IANA time-zone picker for the retention form — filters the
 *  curated worldwide list (`TIMEZONES`) by region/city/country or zone id.
 *  Inline in the modal, no new global CSS. */
export function TimezonePicker({ value, onChange }: { value: string; onChange: (zone: string) => void }) {
  const [open, setOpen] = useState(false);
  const [q, setQ] = useState('');
  const matches = useMemo(() => {
    const needle = q.trim().toLowerCase();
    const list = needle
      ? TIMEZONES.filter((t) => t.label.toLowerCase().includes(needle) || t.zone.toLowerCase().includes(needle))
      : TIMEZONES;
    return list.slice(0, 60);
  }, [q]);
  const selected = findTimezone(value);
  return (
    <div className="relative">
      <div className="flex items-center justify-between gap-2 rounded-md border border-slate-300 bg-white px-2 py-1.5">
        <input
          value={open ? q : selected ? selected.label : value}
          onFocus={() => {
            setOpen(true);
            setQ('');
          }}
          onBlur={() => window.setTimeout(() => setOpen(false), 150)}
          onChange={(e) => setQ(e.target.value)}
          placeholder="Search time zone (country, city or zone)…"
          aria-label="Time zone"
          className="min-w-0 flex-1 border-0 bg-transparent text-sm text-ink outline-none"
        />
        <span className="shrink-0 text-xs text-slate-500">{utcOffsetLabel(value)}</span>
      </div>
      {open && (
        <ul
          className="absolute z-20 mt-1 max-h-52 w-full overflow-auto rounded-md border border-slate-200 bg-white shadow-md"
          role="listbox"
        >
          {matches.length === 0 ? (
            <li className="px-3 py-2 text-xs text-slate-500">No matching time zones</li>
          ) : (
            matches.map((t) => (
              <li
                key={t.zone}
                role="option"
                aria-selected={t.zone === value}
                onMouseDown={() => {
                  onChange(t.zone);
                  setOpen(false);
                }}
                className={`cursor-pointer px-3 py-1.5 text-sm ${t.zone === value ? 'bg-indigo-50 font-semibold text-indigo-700' : 'text-slate-700 hover:bg-indigo-50/60'}`}
              >
                {t.label}
              </li>
            ))
          )}
        </ul>
      )}
    </div>
  );
}
