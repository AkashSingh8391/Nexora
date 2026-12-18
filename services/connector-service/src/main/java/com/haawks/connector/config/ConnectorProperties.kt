package com.haawks.connector.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Connector-service tunables (prefix `haawks.connector`).
 *
 * Everything source-specific (folder roots, API endpoints) lives in the
 * connection row's `scope` JSON envelope, NOT here — this only carries
 * deployment-level knobs: where bulk-import ZIPs are staged on this host,
 * how big one ZIP may be, and the drain-runner posture.
 */
@ConfigurationProperties(prefix = "haawks.connector")
data class ConnectorProperties(
    /** Bulk import (F5) runner + credential-envelope behaviour. */
    val bulk: BulkProps = BulkProps(),
    /** The demo source type this slice ships (a server-hosted folder the
     *  firm consents to read; see [com.haawks.connector.local.LocalFolderSource]). */
    val sourceBaseDir: String = "",
    /** The SaaS provider connectors (Microsoft 365, Xero, Google Drive,
     *  Dropbox — PRD §6.1/§6.2/§6.3). */
    val saas: SaasProps = SaasProps(),
) {
    data class BulkProps(
        /** Where uploaded ZIPs are staged before the runner walks them. */
        val stagingDir: String = "data/connector-bulk-staging",
        /** Hard cap on one uploaded ZIP. */
        val maxZipBytes: Long = 512L * 1024 * 1024,
        /** ZIP-bomb guard (§2): a single entry may not extract to more
         *  than this — the walk counts DECODED bytes, so a 10-MB store of
         *  zeros is still refused (the classic bomb). */
        val maxEntryBytes: Long = 512L * 1024 * 1024,
        /** ZIP-bomb guard (§2): the ARCHIVE'S TOTAL extracted bytes are
         *  capped — a bomb that spreads one big payload across many small
         *  entries is caught here even when every entry passes
         *  [maxEntryBytes]. */
        val maxTotalExtractedBytes: Long = 4L * 1024 * 1024 * 1024,
        /** §2: one archive may not queue more documents than this (a
         *  pathological 100k-entry archive is refused, never silently
         *  drained as 100k documents). */
        val maxArchiveEntries: Int = 10_000,
        /** A RUNNING import whose last touch is older than this is
         *  re-claimed by the drain runner (the worker died mid-run). */
        val staleAfterMillis: Long = 300_000,
        /** Items claimed per drain tick. */
        val drainBatchSize: Int = 100,
        /** Gate the scheduled drain runner (default OFF — the same D-017
         *  posture as capture-service: the runner is a recovery path, the
         *  request-driven resume is the primary one). */
        val drainEnabled: Boolean = false,
        val drainPollMillis: Long = 15_000,
        /** A RETRYABLE failed item re-drives up to this many times before
         *  it is terminal FAILED (the `attempts` cap in the drain claim). */
        val maxItemRetries: Int = 3,
    )

    /**
     * The four SaaS provider connectors (PRD §6.1 M365, §6.2 Xero,
     * §6.3 Google Drive + Dropbox).
     *
     * Design notes:
     *  - Every provider endpoint base URL is OVERRIDABLE here so the
     *    tests point the HTTP adapters at a local mock server, and a
     *    deployment on a VPC egress proxy can redirect the base.
     *  - The OAuth2 client-credentials / delegated-authorization shape
     *    (clientId, token endpoint, scopes) is deployment-specific and
     *    NOT baked into each provider class; the [SaasProps] block is
     *    the single knob. A provider whose `enabled` flag is false is
     *    NOT registered by [com.haawks.connector.registry.
     *    ConnectorRegistry] — the deployment opts in per-provider, and
     *    the whole framework (durable queue, capture handoff, audit)
     *    inherits a disabled provider as "unknown source type" rather
     *    than as a broken one.
     *  - Rate-limit knobs (Xero §6.2 "queued, throttled work") live
     *    here so the provider's [com.haawks.connector.saas.SaasHttp]
     *    adapter can read one canonical source of truth.
     */
    data class SaasProps(
        /** Global per-provider enable flags (default ON — a deployment
         *  that does not have the OAuth credentials configured will
         *  still register the provider; its connect-time probe is what
         *  surfaces "no credential sealed" as a clean failure, which is
         *  the right posture for a consent record). */
        val m365Enabled: Boolean = true,
        val xeroEnabled: Boolean = true,
        val googleDriveEnabled: Boolean = true,
        val dropboxEnabled: Boolean = true,
        /** The per-provider base URLs (override for tests / VPC egress).
         *  M365's base carries the `/v1.0` version segment — the Graph
         *  read paths are all versioned, and the provider's
         *  [com.haawks.connector.saas.AbstractProviderSource] joins them
         *  onto this base. */
        val m365GraphBase: String = "https://graph.microsoft.com/v1.0",
        val m365LoginBase: String = "https://login.microsoftonline.com",
        val xeroBase: String = "https://api.xero.com",
        val xeroLoginBase: String = "https://login.xero.com/connect",
        val googleDriveBase: String = "https://www.googleapis.com/drive/v3",
        val googleAuthBase: String = "https://oauth2.googleapis.com/token",
        val dropboxApiBase: String = "https://api.dropboxapi.com",
        val dropboxContentBase: String = "https://content.dropboxapi.com",
        val dropboxAuthBase: String = "https://dropbox.com/oauth2/token",
        /** Xero rate limits (§6.2 "queued, throttled work"). Xero's
         *  public caps: 60 requests/minute and 50 requests/second per
         *  tenant. The throttle sleeps between calls when the window
         *  count is reached; a deployment that wants a coarser schedule
         *  bumps these without a code change. */
        val xeroMaxRequestsPerMinute: Int = 60,
        val xeroMaxRequestsPerSecond: Int = 50,
        /** A shared connect/read timeout for all provider HTTP calls. */
        val providerConnectTimeoutMillis: Long = 10_000,
        val providerReadTimeoutMillis: Long = 60_000,
        /** The Xero "contact first, backfill second" step (§6.6): when
         *  ON, the backfill channel walks the contact list before the
         *  document walk and creates `client_parties` rows for any
         *  contact not already in the firm. Default ON (the PRD's
         *  explicit order); a deployment that has already created
         *  client files by other means can switch this off without a
         *  code change. */
        val xeroCreateClientFilesFromContacts: Boolean = true,
    )
}
