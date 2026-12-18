/**
 * Sprint 5 — the four SaaS connectors' display metadata (PRD §6.1–§6.3).
 *
 * This is the human-facing half of the provider surface: the plain-language
 * READ-ONLY consent text the wizard shows at connect (§5.2 "each with
 * plain-language read-only consent text"), what skipping a step forgoes
 * (§5.2 "shall show what skipping forgoes"), and the capabilities a
 * connected provider exposes (§6.5). It is static copy keyed by the
 * backend's `sourceType` — a provider the deployment has not enabled never
 * appears here (the page only lists the registry's `supported()` types).
 *
 * The read-only boundary (§6.4/§6.9) is stated plainly for every provider:
 * Haawks reads to display and to file documents; it never edits or deletes
 * anything in the connected source.
 */

export interface ProviderMeta {
  /** The backend `sourceType` (the registry key). */
  sourceType: string;
  /** Display name for the UI. */
  name: string;
  /** The provider's logo asset (rendered through the `Art` component,
   *  which globs the figma assets incl. the four provider logos). */
  logo: string;
  /** A short capability line (the card subtitle). */
  tagline: string;
  /** §5.2 plain-language read-only consent text. */
  consent: string;
  /** §5.2 "what skipping forgoes" — shown on the wizard's skip affordance. */
  skipNote: string;
  /** The read-only capabilities the provider exposes (the status view). */
  capabilities: string[];
  /** The optional connect form fields (scope envelope + credential shape).
   *  A null-credential source (local_folder) has no credential field. */
  fields: ProviderFields;
}

export interface ProviderFields {
  /** Show a "folder / root" scope input. */
  root?: boolean;

}

/** The local folder demo source (a server-hosted folder the firm consents to
 *  read — the framework ships with zero third-party dependencies). */
export const LOCAL_FOLDER: ProviderMeta = {
  sourceType: 'local_folder',
  name: 'Local folder',
  logo: 'folder.svg',
  tagline: 'A server-hosted folder of existing documents.',
  consent:
    'Haawks will read this folder to file its documents into your client files. It never edits or deletes the folder’s contents.',
  skipNote: 'Skipping means no existing documents are pulled from this folder.',
  capabilities: ['documents:read', 'backfill:read'],
  fields: { root: true },
};

export const MICROSOFT_365: ProviderMeta = {
  sourceType: 'microsoft365',
  name: 'Microsoft 365',
  logo: 'logo-microsoft.png',
  tagline: 'Connect your Microsoft account to import files from OneDrive.',
  consent:
    'Consent covers reads to display and to file client documents from the folders you select. Haawks sends mail only on your explicit Send — it never edits or deletes your Microsoft 365 content.',
  skipNote: 'You can connect Microsoft 365 later from Connections. Skipping now means no OneDrive / SharePoint capture.',
  capabilities: ['documents:read', 'backfill:read'],
  fields: {},
};

export const XERO: ProviderMeta = {
  sourceType: 'xero',
  name: 'Xero',
  logo: 'logo-xero.png',
  tagline: 'Files, invoice attachments, finalised reports, contacts, invoice status.',
  consent:
    'Read-only: Haawks captures Xero files, attachments on invoices/bills, finalised reports, the contact list and your own sales-invoice status. It does not sync ledger, transaction or bank-feed data. Xero rate limits are respected with queued, throttled work.',
  skipNote: 'Without Xero you lose invoice-status events and the contact-to-client-file mapping that routes captured documents.',
  capabilities: ['documents:read', 'contacts:read', 'events:read', 'backfill:read'],
  fields: {},
};

export const GOOGLE_DRIVE: ProviderMeta = {
  sourceType: 'googledrive',
  name: 'Google Drive',
  logo: 'logo-gdrive.png',
  tagline: 'Import files from your Google Drive.',
  consent:
    'Read-only: Haawks captures the Drive files in the folders you select. Original Drive paths are kept as classification hints. Gmail is out of scope this release.',
  skipNote: 'You can connect Google Drive later from Connections.',
  capabilities: ['documents:read', 'backfill:read'],
  fields: {},
};

export const DROPBOX: ProviderMeta = {
  sourceType: 'dropbox',
  name: 'Dropbox',
  logo: 'logo-dropbox.png',
  tagline: 'Import files from your Dropbox account.',
  consent:
    'Read-only: Haawks captures the Dropbox files in the folders you select. Original Dropbox paths are kept as classification hints.',
  skipNote: 'You can connect Dropbox later from Connections.',
  capabilities: ['documents:read', 'backfill:read'],
  fields: {},
};

/** The §6.2 provider surface keyed by the registry's source types. */
export const PROVIDERS: Record<string, ProviderMeta> = {
  local_folder: LOCAL_FOLDER,
  microsoft365: MICROSOFT_365,
  xero: XERO,
  googledrive: GOOGLE_DRIVE,
  dropbox: DROPBOX,
};

/** Resolve the metadata for a registry source type (a safe fallback when a
 *  new provider type is added on the backend before its copy lands here). */
export function metaFor(sourceType: string): ProviderMeta {
  return PROVIDERS[sourceType] ?? {
    sourceType,
    name: sourceType.replace(/[_-]/g, ' '),
    logo: 'folder.svg',
    tagline: 'Connector.',
    consent: 'Read-only: Haawks will read this source to file documents. It never edits or deletes the source content.',
    skipNote: 'You can connect this later from Connections.',
    capabilities: ['documents:read', 'backfill:read'],
    fields: {},
  };
}
