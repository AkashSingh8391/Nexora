package com.nexora.connector.store

import java.util.UUID

/**
 * Same bind convention as capture-service's [com.nexora.capture.store.UuidBinds]:
 * production DDL (V32 / V1 / V21) declares id / tenant / firm columns as
 * native `UUID`, and PostgreSQL will not implicitly cast `varchar → uuid`,
 * so every UUID-typed parameter must reach the JDBC layer as a
 * `java.util.UUID` object. The H2 test mirror (PostgreSQL mode) accepts a
 * `java.util.UUID` bind into both `UUID` and `VARCHAR(36)` columns, so this
 * one convention works on both backends.
 *
 * [bind]: null stays null (SQL NULL); a parseable UUID becomes the object
 * form; an unparsable string passes through raw (Postgres rejects it —
 * fail-closed for a corrupt reference; H2 coerces it).
 */
object UuidBinds {
    fun bind(value: String?): Any? =
        value?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: value

    /**
     * The READ twin of [bind]: every UUID-ish column is read via
     * `getString` + parse. Both backends surface a UUID value as the
     * 36-char hex string (Postgres `uuid::varchar` rendering, H2's
     * VARCHAR(36) mirror column, or H2's native UUID type); a portable
     * `ResultSet.getObject(col, UUID.class)` is NOT — the H2 mirror's
     * VARCHAR columns would not convert, and the convention is the one
     * proven against capture-service's test URL.
     */
    fun read(rs: java.sql.ResultSet, column: String): UUID? {
        val raw = rs.getString(column) ?: return null
        return runCatching { UUID.fromString(raw) }.getOrNull()
    }
}
