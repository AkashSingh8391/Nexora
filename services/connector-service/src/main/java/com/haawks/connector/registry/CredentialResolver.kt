package com.haawks.connector.registry

import com.haawks.connector.store.ConnectionStore
import java.util.UUID

/**
 * Resolves the live credential for a connected (firm, sourceType) — the
 * single seam the durable backfill / drain path uses to reach "the token
 * for this source NOW".
 *
 * Why a seam instead of handing [ConnectionStore] straight to the registry:
 * the registry is the dumb source-type → [com.haawks.connector.spi.
 * SourceConnector] factory and also builds [com.haawks.connector.local.
 * LocalFolderSource] (which needs no credential). Only the SaaS connectors
 * need one, and they need it at DRAIN time (a re-driven backfill item must
 * re-read the firm's consented token, not a stale in-request value).
 * [ConnectionStore.credentialFor] is the single decrypt door; this
 * interface is where it is plugged in, so the registry never imports the
 * store directly and the test profile can substitute a scripted resolver
 * (see [FakeCredentialResolver] in the test support).
 *
 * A DISCONNECTED / credential-less connection resolves to null (the caller
 * reports "reconnect first", matching [ConnectionStore.ResolvedCredential.
 * hasCredential] = false semantics). Never a plaintext literal on the row.
 */
fun interface CredentialResolver {
    /** The decrypted credential for the firm's [sourceType] connection, or
     *  null when the connection has no live credential. */
    fun resolve(firmId: UUID, sourceType: String): String?
}
