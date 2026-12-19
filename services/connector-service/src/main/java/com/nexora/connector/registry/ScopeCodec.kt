package com.nexora.connector.registry

import com.nexora.connector.spi.SourceConnector
import java.time.Instant

/**
 * The `scope` JSON envelope ⇄ [SourceConnector.Scope] codec — the single
 * place that knows the keys every source type may use. The registry row
 * stores the envelope as JSONB (production) / TEXT (H2 mirror); both the
 * connect path ([ConnectorService]) and the backfill drain path
 * ([com.nexora.connector.bulk.BulkImportWorker]) decode through here, so
 * the wire shape has exactly one definition.
 *
 * Source-specific extras round-trip in [SourceConnector.Scope.extra]
 * (free-form keys), which is how a later SaaS connector gains its own
 * scope knobs without a schema change.
 */
object ScopeCodec {

    fun decode(scope: Map<String, Any?>): SourceConnector.Scope {
        val rawTypes = scope["fileTypes"] as? List<*>
        return SourceConnector.Scope(
            root = scope["root"]?.toString(),
            since = (scope["since"] as? Number)?.let { Instant.ofEpochMilli(it.toLong()) },
            fileTypes = rawTypes?.mapNotNull { it?.toString() }?.toSet() ?: emptySet(),
            extra = scope - setOf("root", "since", "fileTypes")
        )
    }

    /** [since] is encoded as epoch MILLISECONDS (a Number in JSON) — the
     *  JSONB column has no Instant of its own. */
    fun encode(scope: SourceConnector.Scope): Map<String, Any?> = buildMap {
        scope.root?.let { put("root", it) }
        scope.since?.let { put("since", it.toEpochMilli()) }
        if (scope.fileTypes.isNotEmpty()) put("fileTypes", scope.fileTypes.toList())
        putAll(scope.extra)
    }
}
