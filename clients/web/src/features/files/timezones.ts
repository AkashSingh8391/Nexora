/**
 * Retention time zones — a searchable, curated set of IANA zones covering
 * the world's countries/territories (Asia/Kolkata, Europe/London,
 * America/New_York, Asia/Dubai, …) plus the wall-clock ⇄ instant maths
 * the retention form needs: the user picks a date+time in the chosen zone
 * and we store the resulting UTC instant (retention_until, unchanged) with
 * the zone it was entered in (retention_timezone).
 *
 * No new dependency: offset lookups use the platform Intl API.
 */

export interface TimezoneOption {
  /** Canonical IANA id, e.g. "Asia/Kolkata" — what gets saved. */
  zone: string;
  /** Search-friendly label (region/city + country hint). */
  label: string;
}

/** The world's major IANA time zones, grouped by region. Every country's
 *  primary zone is represented; the retention form's searchable dropdown
 *  filters this list. */
export const TIMEZONES: TimezoneOption[] = [
  // ── Asia / Middle East ─────────────────────────────────────────────────
  { zone: 'Asia/Kolkata', label: 'India – IST (Asia/Kolkata)' },
  { zone: 'Asia/Dubai', label: 'UAE – Gulf (Asia/Dubai)' },
  { zone: 'Asia/Riyadh', label: 'Saudi Arabia – AST (Asia/Riyadh)' },
  { zone: 'Asia/Tehran', label: 'Iran – IRST (Asia/Tehran)' },
  { zone: 'Asia/Baku', label: 'Azerbaijan – AZT (Asia/Baku)' },
  { zone: 'Asia/Yerevan', label: 'Armenia – AMT (Asia/Yerevan)' },
  { zone: 'Asia/Tbilisi', label: 'Georgia – GET (Asia/Tbilisi)' },
  { zone: 'Asia/Baghdad', label: 'Iraq – AST (Asia/Baghdad)' },
  { zone: 'Asia/Kuwait', label: 'Kuwait – AST (Asia/Kuwait)' },
  { zone: 'Asia/Qatar', label: 'Qatar – AST (Asia/Qatar)' },
  { zone: 'Asia/Aden', label: 'Yemen – AST (Asia/Aden)' },
  { zone: 'Asia/Jerusalem', label: 'Israel – IST (Asia/Jerusalem)' },
  { zone: 'Asia/Beirut', label: 'Lebanon – EET (Asia/Beirut)' },
  { zone: 'Asia/Damascus', label: 'Syria – EET (Asia/Damascus)' },
  { zone: 'Asia/Amman', label: 'Jordan – EET (Asia/Amman)' },
  { zone: 'Asia/Gaza', label: 'Palestine – EET (Asia/Gaza)' },
  { zone: 'Asia/Hebron', label: 'Palestine – EET (Asia/Hebron)' },
  { zone: 'Asia/Kabul', label: 'Afghanistan – AFT (Asia/Kabul)' },
  { zone: 'Asia/Istanbul', label: 'Türkiye – TLT (Asia/Istanbul)' },
  { zone: 'Asia/Karachi', label: 'Pakistan – PKT (Asia/Karachi)' },
  { zone: 'Asia/Dhaka', label: 'Bangladesh – BDT (Asia/Dhaka)' },
  { zone: 'Asia/Thimphu', label: 'Bhutan – BTT (Asia/Thimphu)' },
  { zone: 'Asia/Kathmandu', label: 'Nepal – NPT (Asia/Kathmandu)' },
  { zone: 'Asia/Calcutta', label: 'India – IST (Asia/Calcutta)' },
  { zone: 'Asia/Colombo', label: 'Sri Lanka – IST (Asia/Colombo)' },
  { zone: 'Asia/Macau', label: 'Macau – CST (Asia/Macau)' },
  { zone: 'Asia/Shanghai', label: 'China – CST (Asia/Shanghai)' },
  { zone: 'Asia/Chongqing', label: 'China – CST (Asia/Chongqing)' },
  { zone: 'Asia/Harbin', label: 'China – CST (Asia/Harbin)' },
  { zone: 'Asia/Urumqi', label: 'China (Xinjiang) – CDT (Asia/Urumqi)' },
  { zone: 'Asia/Kuala_Lumpur', label: 'Malaysia – MYT (Asia/Kuala_Lumpur)' },
  { zone: 'Asia/Singapore', label: 'Singapore – SGT (Asia/Singapore)' },
  { zone: 'Asia/Brunei', label: 'Brunei – BDT (Asia/Brunei)' },
  { zone: 'Asia/Hong_Kong', label: 'Hong Kong – HKT (Asia/Hong_Kong)' },
  { zone: 'Asia/Krasnoyarsk', label: 'Russia – KRAT (Asia/Krasnoyarsk)' },
  { zone: 'Asia/Irkutsk', label: 'Russia – IRKT (Asia/Irkutsk)' },
  { zone: 'Asia/Yakutsk', label: 'Russia – JST (Asia/Yakutsk)' },
  { zone: 'Asia/Vladivostok', label: 'Russia – VLAT (Asia/Vladivostok)' },
  { zone: 'Asia/Sakhalin', label: 'Russia – SAKT (Asia/Sakhalin)' },
  { zone: 'Asia/Yekaterinburg', label: 'Russia – YEKT (Asia/Yekaterinburg)' },
  { zone: 'Asia/Omsk', label: 'Russia – OMST (Asia/Omsk)' },
  { zone: 'Asia/Tokyo', label: 'Japan – JST (Asia/Tokyo)' },
  { zone: 'Asia/Seoul', label: 'South Korea – KST (Asia/Seoul)' },
  { zone: 'Asia/Pyongyang', label: 'North Korea – KST (Asia/Pyongyang)' },
  { zone: 'Asia/Taipei', label: 'Taiwan – CST (Asia/Taipei)' },
  { zone: 'Asia/Bangkok', label: 'Thailand – ICT (Asia/Bangkok)' },
  { zone: 'Asia/Jakarta', label: 'Indonesia – WIB (Asia/Jakarta)' },
  { zone: 'Asia/Pontianak', label: 'Indonesia – WIT (Asia/Pontianak)' },
  { zone: 'Asia/Makassar', label: 'Indonesia – WITA (Asia/Makassar)' },
  { zone: 'Asia/Jayapura', label: 'Indonesia – PGT (Asia/Jayapura)' },
  { zone: 'Asia/Manila', label: 'Philippines – PHT (Asia/Manila)' },
  { zone: 'Asia/Ho_Chi_Minh', label: 'Vietnam – ICT (Asia/Ho_Chi_Minh)' },
  { zone: 'Asia/Kuching', label: 'Borneo – MYT (Asia/Kuching)' },
  { zone: 'Asia/Ulaanbaatar', label: 'Mongolia – UWT (Asia/Ulaanbaatar)' },
  { zone: 'Asia/Almaty', label: 'Kazakhstan – ALMT (Asia/Almaty)' },
  { zone: 'Asia/Aqtobe', label: 'Kazakhstan – AQTT (Asia/Aqtobe)' },
  { zone: 'Asia/Qyzylorda', label: 'Kazakhstan – QYZT (Asia/Qyzylorda)' },
  { zone: 'Asia/Ashgabat', label: 'Turkmenistan – TMT (Asia/Ashgabat)' },
  { zone: 'Asia/Atyrau', label: 'Kazakhstan – ATRT (Asia/Atyrau)' },
  { zone: 'Asia/Tashkent', label: 'Uzbekistan – UZT (Asia/Tashkent)' },
  { zone: 'Asia/Dili', label: 'Timor-Leste – FLT (Asia/Dili)' },

  // ── Europe ──────────────────────────────────────────────────────────────
  { zone: 'Europe/London', label: 'UK (GB) – Europe/London' },
  { zone: 'Europe/Dublin', label: 'Ireland – IST (Europe/Dublin)' },
  { zone: 'Europe/Lisbon', label: 'Portugal – WET (Europe/Lisbon)' },
  { zone: 'Europe/Andorra', label: 'Andorra – CET (Europe/Andorra)' },
  { zone: 'Europe/Madrid', label: 'Spain – CET (Europe/Madrid)' },
  { zone: 'Europe/Paris', label: 'France – CET (Europe/Paris)' },
  { zone: 'Europe/Monaco', label: 'Monaco – CET (Europe/Monaco)' },
  { zone: 'Europe/Brussels', label: 'Belgium – CET (Europe/Brussels)' },
  { zone: 'Europe/Luxembourg', label: 'Luxembourg – CET (Europe/Luxembourg)' },
  { zone: 'Europe/Amsterdam', label: 'Netherlands – CET (Europe/Amsterdam)' },
  { zone: 'Europe/Zurich', label: 'Switzerland – CET (Europe/Zurich)' },
  { zone: 'Europe/Berlin', label: 'Germany – CET (Europe/Berlin)' },
  { zone: 'Europe/Vienna', label: 'Austria – CET (Europe/Vienna)' },
  { zone: 'Europe/Vaduz', label: 'Liechtenstein – CET (Europe/Vaduz)' },
  { zone: 'Europe/Rome', label: 'Italy – CET (Europe/Rome)' },
  { zone: 'Europe/Gibraltar', label: 'Gibraltar – CET (Europe/Gibraltar)' },
  { zone: 'Europe/Malta', label: 'Malta – CET (Europe/Malta)' },
  { zone: 'Europe/Budapest', label: 'Hungary – CET (Europe/Budapest)' },
  { zone: 'Europe/Prague', label: 'Czechia – CET (Europe/Prague)' },
  { zone: 'Europe/Belgrade', label: 'Serbia – CET (Europe/Belgrade)' },
  { zone: 'Europe/Ljubljana', label: 'Slovenia – CET (Europe/Ljubljana)' },
  { zone: 'Europe/Zagreb', label: 'Croatia – CET (Europe/Zagreb)' },
  { zone: 'Europe/Tirane', label: 'Albania – CET (Europe/Tirane)' },
  { zone: 'Europe/Warsaw', label: 'Poland – CET (Europe/Warsaw)' },
  { zone: 'Europe/Bratislava', label: 'Slovakia – CET (Europe/Bratislava)' },
  { zone: 'Europe/Sarajevo', label: 'Bosnia – CET (Europe/Sarajevo)' },
  { zone: 'Europe/Zaporozhye', label: 'Ukraine – EET (Europe/Zaporozhye)' },
  { zone: 'Europe/Kiev', label: 'Ukraine – EET (Europe/Kiev)' },
  { zone: 'Europe/Chisinau', label: 'Moldova – EET (Europe/Chisinau)' },
  { zone: 'Europe/Stockholm', label: 'Sweden – CET (Europe/Stockholm)' },
  { zone: 'Europe/Oslo', label: 'Norway – CET (Europe/Oslo)' },
  { zone: 'Europe/Copenhagen', label: 'Denmark – CET (Europe/Copenhagen)' },
  { zone: 'Europe/Busingen', label: 'Germany (Fischb.) – CET (Europe/Busingen)' },
  { zone: 'Europe/Helsinki', label: 'Finland – EET (Europe/Helsinki)' },
  { zone: 'Europe/Tallinn', label: 'Estonia – EET (Europe/Tallinn)' },
  { zone: 'Europe/Riga', label: 'Latvia – EET (Europe/Riga)' },
  { zone: 'Europe/Vilnius', label: 'Lithuania – EET (Europe/Vilnius)' },
  { zone: 'Europe/Kaliningrad', label: 'Russia – EET (Europe/Kaliningrad)' },
  { zone: 'Europe/Moscow', label: 'Russia – MSK (Europe/Moscow)' },
  { zone: 'Europe/Simferopol', label: 'Crimea – EET (Europe/Simferopol)' },
  { zone: 'Europe/Astrakhan', label: 'Russia – MSK+1 (Europe/Astrakhan)' },
  { zone: 'Europe/Sofia', label: 'Bulgaria – EET (Europe/Sofia)' },
  { zone: 'Europe/Athens', label: 'Greece – EET (Europe/Athens)' },
  { zone: 'Europe/Bucharest', label: 'Romania – EET (Europe/Bucharest)' },
  { zone: 'Europe/Minsk', label: 'Belarus – EET (Europe/Minsk)' },
  { zone: 'Europe/Vatican', label: 'Vatican – CET (Europe/Vatican)' },
  { zone: 'Atlantic/Reykjavik', label: 'Iceland – GMT (Atlantic/Reykjavik)' },

  // ── North & Central America ────────────────────────────────────────────
  { zone: 'America/New_York', label: 'USA (East) – EST (America/New_York)' },
  { zone: 'America/Chicago', label: 'USA (Central) – CST (America/Chicago)' },
  { zone: 'America/Denver', label: 'USA (Mountain) – MST (America/Denver)' },
  { zone: 'America/Phoenix', label: 'USA (Arizona) – MST (America/Phoenix)' },
  { zone: 'America/Los_Angeles', label: 'USA (Pacific) – PST (America/Los_Angeles)' },
  { zone: 'America/Anchorage', label: 'USA (Alaska) – AKST (America/Anchorage)' },
  { zone: 'America/Adak', label: 'USA (Hawaii) – HST (America/Adak)' },
  { zone: 'America/Puerto_Rico', label: 'Puerto Rico – AST (America/Puerto_Rico)' },
  { zone: 'America/Panama', label: 'Panama – EST (America/Panama)' },
  { zone: 'America/Guatemala', label: 'Guatemala – CST (America/Guatemala)' },
  { zone: 'America/Mexico_City', label: 'Mexico – CST (America/Mexico_City)' },
  { zone: 'America/Tijuana', label: 'Mexico (NW) – PST (America/Tijuana)' },
  { zone: 'America/Bogota', label: 'Colombia – COT (America/Bogota)' },
  { zone: 'America/Lima', label: 'Peru – PET (America/Lima)' },
  { zone: 'America/Havana', label: 'Cuba – CST (America/Havana)' },
  { zone: 'America/Montevideo', label: 'Uruguay – UYT (America/Montevideo)' },
  { zone: 'America/Caracas', label: 'Venezuela – VET (America/Caracas)' },
  { zone: 'America/Santo_Domingo', label: 'Dominican Rep. – AST (America/Santo_Domingo)' },
  { zone: 'America/Jamaica', label: 'Jamaica – EST (America/Jamaica)' },
  { zone: 'America/Cancun', label: 'Mexico (E) – CST (America/Cancun)' },
  { zone: 'America/Ciudad_Juarez', label: 'Mexico (NW) – MST (America/Ciudad_Juarez)' },
  { zone: 'America/Asuncion', label: 'Paraguay – PYT (America/Asuncion)' },
  { zone: 'America/Toronto', label: 'Canada (East) – EST (America/Toronto)' },
  { zone: 'America/Montreal', label: 'Canada (Quebec) – EST (America/Montreal)' },
  { zone: 'America/Winnipeg', label: 'Canada (Central) – CST (America/Winnipeg)' },
  { zone: 'America/Regina', label: 'Canada (Sask.) – CST (America/Regina)' },
  { zone: 'America/Edmonton', label: 'Canada (Alberta) – MST (America/Edmonton)' },
  { zone: 'America/Whitehorse', label: 'Canada (Yukon) – PST (America/Whitehorse)' },
  { zone: 'America/Yakutat', label: 'Canada/USA (Pacific) – AKST (America/Yakutat)' },
  { zone: 'America/Halifax', label: 'Canada (Atlantic) – AST (America/Halifax)' },
  { zone: 'America/Goose_Bay', label: 'Canada (Labrador) – AST (America/Goose_Bay)' },
  { zone: 'America/St_Johns', label: 'Canada (NL) – NST (America/St_Johns)' },

  // ── South America ──────────────────────────────────────────────────────
  { zone: 'America/Sao_Paulo', label: 'Brazil – BRT (America/Sao_Paulo)' },
  { zone: 'America/Fortaleza', label: 'Brazil (NE) – BRT (America/Fortaleza)' },
  { zone: 'America/Santiago', label: 'Chile – CLT (America/Santiago)' },
  { zone: 'America/Curacao', label: 'Curaçao – AST (America/Curacao)' },
  { zone: 'America/Argentina/Buenos_Aires', label: 'Argentina – ART (America/Argentina/Buenos_Aires)' },
  { zone: 'America/Cayenne', label: 'French Guiana – GFT (America/Cayenne)' },
  { zone: 'America/Paramaribo', label: 'Suriname – SRT (America/Paramaribo)' },

  // ── Oceania / Pacific ──────────────────────────────────────────────────
  { zone: 'Australia/Perth', label: 'Australia (W) – AWST (Australia/Perth)' },
  { zone: 'Australia/Adelaide', label: 'Australia (S) – ACST (Australia/Adelaide)' },
  { zone: 'Australia/Darwin', label: 'Australia (NT) – ACST (Australia/Darwin)' },
  { zone: 'Australia/Brisbane', label: 'Australia (Q) – AEST (Australia/Brisbane)' },
  { zone: 'Australia/Melbourne', label: 'Australia (VIC) – AEST (Australia/Melbourne)' },
  { zone: 'Australia/Sydney', label: 'Australia (NSW) – AEST (Australia/Sydney)' },
  { zone: 'Australia/Hobart', label: 'Australia (Tas.) – AEST (Australia/Hobart)' },
  { zone: 'Australia/Canberra', label: 'Australia (ACT) – AEST (Australia/Canberra)' },
  { zone: 'Australia/Lord_Howe', label: 'Australia (L.Howe) – LHT (Australia/Lord_Howe)' },
  { zone: 'Pacific/Auckland', label: 'New Zealand – NZST (Pacific/Auckland)' },
  { zone: 'Pacific/Chatham', label: 'New Zealand (Chatham) – CHAT (Pacific/Chatham)' },
  { zone: 'Pacific/Honolulu', label: 'Hawaii – HST (Pacific/Honolulu)' },
  { zone: 'Pacific/Guadalcanal', label: 'Solomon Is. – SBT (Pacific/Guadalcanal)' },
  { zone: 'Pacific/Fiji', label: 'Fiji – FJT (Pacific/Fiji)' },
  { zone: 'Pacific/Port_Moresby', label: 'Papua New G. – PGT (Pacific/Port_Moresby)' },
  { zone: 'Pacific/Noumea', label: 'New Caledonia – NCT (Pacific/Noumea)' },
  { zone: 'Pacific/Apia', label: 'Samoa – SST (Pacific/Apia)' },
  { zone: 'Pacific/Pago_Pago', label: 'Am. Samoa – SST (Pacific/Pago_Pago)' },

  // ── Africa ──────────────────────────────────────────────────────────────
  { zone: 'Africa/Cairo', label: 'Egypt – EET (Africa/Cairo)' },
  { zone: 'Africa/Casablanca', label: 'Morocco – WAST (Africa/Casablanca)' },
  { zone: 'Africa/Lagos', label: 'Nigeria – WAT (Africa/Lagos)' },
  { zone: 'Africa/Nairobi', label: 'Kenya – EAT (Africa/Nairobi)' },
  { zone: 'Africa/Johannesburg', label: 'South Africa – SAST (Africa/Johannesburg)' },
  { zone: 'Africa/Algiers', label: 'Algeria – CET (Africa/Algiers)' },
  { zone: 'Africa/Tunis', label: 'Tunisia – CET (Africa/Tunis)' },
  { zone: 'Africa/Monrovia', label: 'Liberia – GMT (Africa/Monrovia)' },
  { zone: 'Africa/Accra', label: 'Ghana – GMT (Africa/Accra)' },
  { zone: 'Africa/Dar_es_Salaam', label: 'Tanzania – EAT (Africa/Dar_es_Salaam)' },
  { zone: 'Africa/Addis_Ababa', label: 'Ethiopia – EAT (Africa/Addis_Ababa)' },

  // ── UTC / reference ────────────────────────────────────────────────────
  { zone: 'UTC', label: 'Coordinated Universal Time (UTC)' },
];

/** The caller's own browser zone — the form's default so a user who ignores
 *  the dropdown keeps the previous behaviour exactly. */
export function defaultTimezone(): string {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
  } catch {
    return 'UTC';
  }
}

/** Whole IANA zone id (e.g. "Asia/Kolkata"); null when not found. */
export function findTimezone(zone: string | null | undefined): TimezoneOption | null {
  if (!zone) return null;
  return TIMEZONES.find((t) => t.zone === zone) ?? null;
}

/** Offset of `timeZone` (in minutes, UTC-positive) as observed at `instantMs`.
 *  Uses the platform Intl clock — correct across DST transitions. */
export function tzOffsetMinutes(instantMs: number, timeZone: string): number {
  const d = new Date(instantMs);
  const fmt = new Intl.DateTimeFormat('en-US', {
    timeZone,
    hourCycle: 'h23',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  });
  const p: Record<string, string> = {};
  for (const { type, value } of fmt.formatToParts(d)) p[type] = value;
  const asUtc = Date.UTC(+p.year, +p.month - 1, +p.day, +p.hour % 24, +p.minute, +p.second);
  return Math.round((asUtc - d.getTime()) / 60000);
}

/** "YYYY-MM-DDTHH:mm" (a wall clock in `timeZone`) → absolute UTC epoch ms.
 *  This is how the retention expiry instant is calculated from the zone the
 *  user selected: the wall clock is the number the user typed, the zone is
 *  what it was typed in, and the result is the absolute expiry the server
 *  stores and enforces. */
export function zonedWallClockToUtcMs(value: string, timeZone: string): number {
  const [datePart, timePart] = value.split('T');
  const [y, m, d] = datePart.split('-').map(Number);
  const [hh, mm] = (timePart ?? '00:00').split(':').map(Number);
  const asUtc = Date.UTC(y, m - 1, d, hh, mm ?? 0);
  return asUtc - tzOffsetMinutes(asUtc, timeZone) * 60000;
}

/** Absolute epoch ms → "YYYY-MM-DDTHH:mm" wall clock in `timeZone` (what the
 *  <input type="datetime-local"> shows for that moment in that zone). */
export function utcMsToZonedWallClock(ms: number, timeZone: string): string {
  const off = tzOffsetMinutes(ms, timeZone);
  const wall = new Date(ms + off * 60000);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${wall.getUTCFullYear()}-${pad(wall.getUTCMonth() + 1)}-${pad(wall.getUTCDate())}T${pad(wall.getUTCHours())}:${pad(wall.getUTCMinutes())}`;
}

/** "UTC+05:30" / "UTC-08:00" / "UTC+00:00" — the offset label shown next to
 *  the selected zone. */
export function utcOffsetLabel(timeZone: string, atMs: number = Date.now()): string {
  const off = tzOffsetMinutes(atMs, timeZone);
  const sign = off < 0 ? '-' : '+';
  const a = Math.abs(off);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `UTC${sign}${pad(Math.floor(a / 60))}:${pad(a % 60)}`;
}
