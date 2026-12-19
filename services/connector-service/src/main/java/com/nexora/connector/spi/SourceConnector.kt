package com.nexora.connector.spi

import java.time.Instant

/**
 * The generic source-connector SPI — the "dumb connector" abstraction.
 *
 * A [SourceConnector] is a READ-ONLY boundary to one external source
 * (an email/Drive/365 folder today; a SaaS accounting tool later). It is
 * deliberately dumb: it authenticates, lists and fetches, and emits
 * [SourceItem]s. It has NO write methods by construction — the PRD's
 * read-only boundary (§6.9) is enforced structurally, not by convention:
 * there is simply no method on this interface that creates/modified/deletes
 * anything in the source. The two deliberate exceptions (mail draft/send,
 * payment creation) are OUT of scope for the document connector and are
 * not part of this interface.
 *
 * The connector is the ONLY thing that knows a source's shape. Everything
 * downstream (the durable capture-queue handoff, the F5 bulk channel,
 * reconciliation) is source-agnostic: it consumes [SourceItem]s and
 * [ConnectorEvent]s and never looks past the provenance envelope the
 * connector stamps on each one.
 */
interface SourceConnector {

    /** Stable machine name, e.g. `local_folder`, `googledrive`. */
    val sourceType: String

    /**
     * Authenticate the connection's credential envelope against the source.
     * Returns the resolved [AuthResult] (a capability descriptor the registry
     * persists). A [AuthResult.Failure] is terminal for a status probe but
     * keeps the row (so a reconnect can clear it).
     *
     * @param scope the firm's consented scope (folder root / date range /
     *              file types) — read from the connection row, not the caller.
     */
    fun authenticate(scope: Scope, credential: Envelope): AuthResult

    /**
     * Discover [SourceItem]s within [scope] (document discovery + backfill).
     * The result is paged: [cursor] is null on the first call and each
     * [Page.nextCursor] advances it; a null nextCursor ends the walk.
     * The connector MUST stamp each item's provenance envelope — the
     * source record id and the original path/identifier.
     */
    fun list(scope: Scope, cursor: String?): Page

    /**
     * Fetch one [SourceItem]'s bytes + descriptor (the capture-time
     * checksum is computed by the caller over the returned bytes; the
     * connector reports the source-declared size, never a fabricated hash).
     */
    fun fetch(item: SourceItem): FetchedDocument

    /**
     * Fetch the source's contact/client records (the backfill's
     * "create client files for every contact before document backfill
     * begins" step). Read-only: the connector returns records, it never
     * writes to the source.
     */
    fun fetchContacts(scope: Scope, cursor: String?): Page

    /**
     * Poll the connector's own event stream (invoice paid/unpaid now,
     * filing events later) — the standard [ConnectorEvent] schema. A
     * connector with no event support returns an empty [Page] (cursor null)
     * so the caller's poll loop simply has nothing to do.
     */
    fun pollEvents(scope: Scope, since: Instant, cursor: String?): Page

    // ── value types ───────────────────────────────────────────────────────

    /** The firm's consented source scope (the `scope` JSON envelope). */
    data class Scope(
        val root: String? = null,
        val since: Instant? = null,
        val fileTypes: Set<String> = emptySet(),
        /** Free-form source-specific envelope (JSON-decoded). */
        val extra: Map<String, Any?> = emptyMap()
    )

    /** The encrypted credential envelope as the connector reads it. */
    data class Envelope(val ciphertext: String)

    /** A successful authenticate: the source's live descriptor. */
    sealed class AuthResult {
        data class Ok(
            val sourceDisplayName: String?,
            val reachableAt: Instant,
            /** Read-only capability the source exposed, for the status view. */
            val capabilities: List<String>
        ) : AuthResult()

        data class Failure(val reason: String, val retryable: Boolean) : AuthResult()
    }

    /** One discovered item (or contact or event), source-agnostic + provenance-stamped. */
    data class SourceItem(
        /** The source record id (provenance envelope — never fabricated). */
        val sourceRecordId: String,
        /** Stable de-dup key within the source (path for folders, id for SaaS). */
        val itemKey: String,
        val name: String,
        val mimeType: String?,
        val sizeBytes: Long?,
        /** Original path / location (classification hint + provenance). */
        val originalPath: String?,
        val lastModified: Instant?,
        /** Discriminator: a document to capture, a contact record, or a polled
         *  [ConnectorEvent] surfaced as an item (see [Kind.EVENT]). */
        val kind: Kind,
        /** Provider-specific standard event payload (the §6.4 connector-event
         *  schema — empty for plain DOCUMENT/CONTACT items). */
        val detail: Map<String, Any?> = emptyMap(),
    ) {
        enum class Kind { DOCUMENT, CONTACT, EVENT }
    }

    /** A paged walk over [list] / [fetchContacts]. */
    data class Page(val items: List<SourceItem>, val nextCursor: String?)

    /** The fetched bytes + descriptor for one [SourceItem]. */
    data class FetchedDocument(
        val bytes: ByteArray,
        val mimeType: String?,
        val sourceRecordId: String,
        val originalPath: String?,
    ) {
        override fun equals(other: Any?) =
            other is FetchedDocument && sourceRecordId == other.sourceRecordId
        override fun hashCode() = sourceRecordId.hashCode()
    }

    /** A standard connector event (invoice paid/unpaid now; more later). */
    data class ConnectorEvent(
        val eventId: String,
        val kind: String,
        val subject: String,
        val occurredAt: Instant,
        val detail: Map<String, Any?> = emptyMap()
    )
}
