package com.nexora.connector.saas

import com.nexora.connector.config.ConnectorProperties
import com.nexora.connector.registry.CredentialResolver
import com.nexora.connector.spi.SourceConnector
import com.nexora.connector.spi.SourceConnector.Envelope
import com.nexora.connector.spi.SourceConnector.Scope
import com.nexora.connector.spi.SourceConnector.SourceItem
import com.nexora.shared.tenant.TenantContext
import java.time.Instant
import java.util.UUID

/**
 * The shared skeleton for the four SaaS providers (PRD §6.1 M365, §6.2 Xero,
 * §6.3 Google Drive + Dropbox). It owns the source-agnostic half of a SaaS
 * source so each provider adapter is a thin endpoint/JSON mapping:
 *
 *  - CREDENTIAL — the sealed `credential` decrypts to a [ProviderToken].
 *    The connect / probe path passes the live credential in the
 *    [SourceConnector.Envelope]; the DURABLE backfill path (a re-driven
 *    item, no in-request credential) re-reads the firm's consented token
 *    through the [CredentialResolver] seam, bound to the acting firm
 *    (the worker sets [TenantContext] per item). One decrypt door, no
 *    plaintext ever leaves the envelope.
 *  - TOKEN LIFECYCLE (§6.5 "token expiry/revocation shall be detected and
 *    surfaced prominently") — an EXPIRED token and a provider 401/403 are
 *    a TERMINAL [SourceConnector.AuthResult.Failure] (reconnect required),
 *    never a silent success and never a retry that can never clear.
 *  - ERROR TAXONOMY — a provider [ProviderHttpException] maps onto the
 *    SPI's result types: 429 / 5xx → RETRYABLE (the drain re-drives it,
 *    §6.6 "nothing fails silently"); 404 → "source item no longer
 *    present" (a content decision, SKIP, not a fault).
 *
 * A provider supplies its [baseUrl], [authHeaders], and the concrete
 * [listItems] / [fetchDocument] / [listContacts] / [listEvents] + a
 * [verifyAuth] reachability probe. The read-only boundary is inherited
 * from the SPI (§6.9): there is no write method here either.
 */
abstract class AbstractProviderSource(
    protected val http: ProviderHttpClient,
    protected val resolver: CredentialResolver,
    protected val props: ConnectorProperties,
    protected val provider: String,
    override val sourceType: String
) : SourceConnector {

    /** The provider's read API base (the `props.saas` override knob). */
    protected abstract fun baseUrl(): String

    /** The provider's auth header for one call (OAuth Bearer, etc.). */
    protected abstract fun authHeaders(token: ProviderToken): Map<String, String>

    /** The reachability / consent probe (the [authenticate] half). */
    protected abstract fun verifyAuth(token: ProviderToken, scope: Scope): SourceConnector.AuthResult

    /** The paged document walk ([SourceConnector.list]). */
    protected abstract fun listItems(token: ProviderToken, scope: Scope, cursor: String?): SourceConnector.Page

    /** One item's bytes ([SourceConnector.fetch]). */
    protected abstract fun fetchDocument(token: ProviderToken, item: SourceItem): SourceConnector.FetchedDocument

    /** The contact walk (Xero only; the other providers expose none). */
    protected open fun listContacts(token: ProviderToken, scope: Scope, cursor: String?): SourceConnector.Page =
        SourceConnector.Page(emptyList(), null)

    /** The connector-event poll (§6.4 — Xero invoice status at minimum). */
    protected open fun listEvents(
        token: ProviderToken,
        scope: Scope,
        since: Instant,
        cursor: String?
    ): SourceConnector.Page = SourceConnector.Page(emptyList(), null)

    // ── credential resolution (the single seam) ──────────────────────────

    /** The live [ProviderToken] for the acting firm, or null. The
     *  in-request [SourceConnector.Envelope] (the connect / probe path)
     *  wins over the durable re-read (the backfill / drain path). */
    protected fun resolveToken(envelope: Envelope): ProviderToken? {
        val fromEnvelope = ProviderToken.parse(envelope.ciphertext)
        if (fromEnvelope != null) return fromEnvelope
        return liveCredential()
    }

    /** Re-read the firm's consented credential at call time (the durable
     *  half — a drained item uses the SAME live token a probe would). */
    protected fun liveCredential(): ProviderToken? {
        val firm = TenantContext.firmId() ?: return null
        val json = runCatching { resolver.resolve(UUID.fromString(firm), sourceType) }.getOrNull()
        return ProviderToken.parse(json)
    }

    /** [ProviderToken] with the expiry pre-checked (§6.5): null when the
     *  token is usable, else the terminal [SourceConnector.AuthResult.
     *  Failure] that surfaces the expiry prominently. */
    protected fun expiredTokenFailure(token: ProviderToken): SourceConnector.AuthResult.Failure? {
        val exp = token.expiresAt
        if (exp != null && exp.isBefore(Instant.now())) {
            return SourceConnector.AuthResult.Failure(
                "$provider credential is EXPIRED (at $exp) — reconnect to refresh it",
                retryable = false
            )
        }
        return null
    }

    // ── the SPI surface ──────────────────────────────────────────────────

    override fun authenticate(scope: Scope, credential: Envelope): SourceConnector.AuthResult {
        val token = resolveToken(credential)
            ?: return SourceConnector.AuthResult.Failure(
                "no live $provider credential for this firm — connect it first",
                retryable = false
            )
        expiredTokenFailure(token)?.let { return it }
        return try {
            verifyAuth(token, scope)
        } catch (e: ProviderHttpException) {
            providerAuthFailure(e)
        } catch (e: Exception) {
            SourceConnector.AuthResult.Failure("$provider probe failed: ${e.message?.take(200)}", retryable = true)
        }
    }

    /** Map a probe-time provider fault to the AuthResult taxonomy. */
    protected open fun providerAuthFailure(e: ProviderHttpException): SourceConnector.AuthResult =
        when {
            provider == "gdrive" && e.message in setOf("DRIVE_API_DISABLED", "DRIVE_SCOPE_REQUIRED", "DRIVE_FORBIDDEN", "DRIVE_CHECK_FAILED") && !e.retryable ->
                SourceConnector.AuthResult.Failure(e.message!!, retryable = false)
            e.credentialRejected ->
                SourceConnector.AuthResult.Failure(
                    "$provider rejected the credential (HTTP ${e.status}) — re-consent / reconnect",
                    retryable = false
                )
            e.retryable ->
                SourceConnector.AuthResult.Failure("$provider is rate-limited / unavailable (HTTP ${e.status})", retryable = true)
            else ->
                SourceConnector.AuthResult.Failure("$provider probe failed (HTTP ${e.status})", retryable = false)
        }

    override fun list(scope: Scope, cursor: String?): SourceConnector.Page {
        val token = resolveToken(SourceConnector.Envelope(""))
            ?: return SourceConnector.Page(emptyList(), null)
        // An expired token is not a "walk past a removed root" — it is a
        // §6.5 token-expiry that must surface, so report it as an empty
        // walk with the run left source-unavailable (the reconcile report
        // + status view show the reason; the drain will not re-drive it
        // into success without a reconnect).
        if (expiredTokenFailure(token) != null) return SourceConnector.Page(emptyList(), null)
        return try {
            listItems(token, scope, cursor)
        } catch (e: ProviderHttpException) {
            when {
                e.gone -> SourceConnector.Page(emptyList(), null)
                else -> throw e // retryable / 5xx / 4xx → the worker's STORAGE_ re-queue
            }
        }
    }

    override fun fetch(item: SourceItem): SourceConnector.FetchedDocument {
        val token = resolveToken(SourceConnector.Envelope(""))
            ?: throw IllegalArgumentException("no live $provider credential for this firm — reconnect it first")
        expiredTokenFailure(token)?.let { failure ->
            // A content-decision throw: the worker treats it as "the
            // source is gone" (SKIP) rather than a retryable fault —
            // retrying an expired credential can never succeed.
            throw IllegalArgumentException("$provider: ${failure.reason}")
        }
        return try {
            fetchDocument(token, item)
        } catch (e: ProviderHttpException) {
            when {
                e.gone ->
                    // "the source no longer lists this item" (a content
                    // decision → the worker SKIPs it, terminal).
                    throw IllegalArgumentException("$provider item no longer present: ${item.itemKey}")
                else -> throw e // retryable → the worker re-queues it
            }
        }
    }

    override fun fetchContacts(scope: Scope, cursor: String?): SourceConnector.Page {
        val token = resolveToken(SourceConnector.Envelope("")) ?: return SourceConnector.Page(emptyList(), null)
        return try {
            listContacts(token, scope, cursor)
        } catch (e: ProviderHttpException) {
            if (e.gone) SourceConnector.Page(emptyList(), null) else throw e
        }
    }

    override fun pollEvents(scope: Scope, since: Instant, cursor: String?): SourceConnector.Page {
        val token = resolveToken(SourceConnector.Envelope("")) ?: return SourceConnector.Page(emptyList(), null)
        return try {
            listEvents(token, scope, since, cursor)
        } catch (e: ProviderHttpException) {
            if (e.gone) SourceConnector.Page(emptyList(), null) else throw e
        }
    }

    // ── shared provider-JSON helpers (the adapters use these, not raw
    //    Jackson, so every provider decodes through ONE path) ───────────

    protected fun get(
        token: ProviderToken,
        path: String,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap()
    ): String {
        val res = http.call(
            method = "GET",
            url = joinUrl(baseUrl(), path),
            headers = authHeaders(token) + headers,
            query = query,
            body = null,
        )
        if (res.status !in 200..299 && provider == "gdrive" && path == "about") {
            val issue = when {
                res.text().contains("SERVICE_DISABLED") || res.text().contains("accessNotConfigured") -> "DRIVE_API_DISABLED"
                res.text().contains("ACCESS_TOKEN_SCOPE_INSUFFICIENT") || res.text().contains("insufficientPermissions") -> "DRIVE_SCOPE_REQUIRED"
                res.status == 403 -> "DRIVE_FORBIDDEN"
                else -> "DRIVE_CHECK_FAILED"
            }
            org.slf4j.LoggerFactory.getLogger(javaClass).warn("Drive access check failed: {} HTTP {}", issue, res.status)
            throw ProviderHttpException(provider, res.status, issue)
        }
        if (res.status !in 200..299) throw ProviderHttpException(provider, res.status, "${res.status} GET $path: ${res.text().take(200)}")
        return res.text()
    }

    /** A GET against an ABSOLUTE provider URL (Graph's `@odata.nextLink`
     *  carries a full URL + its own query string, not a path the base
     *  joins onto). Same auth headers + error taxonomy as [get], but no
     *  base joining. [query] is an EXTRA query appended (a nextLink already
     *  carries its own params; the extra is for provider-side narrowing
     *  like a `select`). */
    protected fun fullUrlGet(
        token: ProviderToken,
        url: String,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap()
    ): String {
        val res = http.call("GET", url, authHeaders(token) + headers, query, null)
        if (res.status !in 200..299) throw ProviderHttpException(provider, res.status, "${res.status} GET $url: ${res.text().take(200)}")
        return res.text()
    }

    /** A GET that returns the raw body bytes (the provider's own content
     *  download surface — M365 Drive /content, Drive alt=media, Dropbox
     *  content host, Xero file content). */
    protected fun getContent(
        token: ProviderToken,
        path: String,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap()
    ): ByteArray {
        val res = http.call("GET", joinUrl(baseUrl(), path), authHeaders(token) + headers, query, null)
        if (res.status !in 200..299) throw ProviderHttpException(provider, res.status, "${res.status} GET $path: ${res.text().take(200)}")
        return res.body
    }

    /** The §6.4 standard event, stamped into an item so the caller's
     *  poll loop (and the durable queue) can carry it. The event's own
     *  [SourceConnector.ConnectorEvent.kind] is merged into the item's
     *  `detail` (under the `kind` key) so the standard kind round-trips
     *  through the item — a provider that does not repeat it in its own
     *  detail is still reconstructed by the walk. */
    protected fun eventItem(event: SourceConnector.ConnectorEvent): SourceConnector.SourceItem =
        SourceConnector.SourceItem(
            sourceRecordId = event.eventId,
            itemKey = event.eventId,
            name = event.subject,
            mimeType = null,
            sizeBytes = null,
            originalPath = null,
            lastModified = event.occurredAt,
            kind = SourceConnector.SourceItem.Kind.EVENT,
            detail = event.detail + ("kind" to event.kind),
        )

    protected fun joinUrl(base: String, path: String): String =
        when {
            path.startsWith("http://") || path.startsWith("https://") -> path
            base.endsWith('/') && path.startsWith('/') -> base + path.trimStart('/')
            !base.endsWith('/') && !path.startsWith('/') -> "$base/$path"
            else -> base + path
        }
}
