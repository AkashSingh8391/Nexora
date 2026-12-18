package com.haawks.capture.store

import java.util.UUID

/**
 * D-011 bind helper. The production DDL (capture V1–V6, core V1/V21/V22,
 * identity V1) declares id / tenant / firm / client / folder / user / resource
 * columns as native `UUID`, and PostgreSQL does NOT implicitly cast
 * `varchar → uuid`: every UUID-typed parameter must reach the JDBC layer as a
 * `java.util.UUID` object (or the insert dies with
 * `column "x" is of type uuid but expression is of type character varying`).
 *
 * The H2 test mirror (PostgreSQL mode) accepts a `java.util.UUID` bind into
 * BOTH `UUID` and `VARCHAR(36)` columns (probed against the real test URL),
 * so this one binding convention works on both backends — no test-schema
 * changes required.
 *
 * [bind] converts a UUID string to its `java.util.UUID` form:
 *  - `null` stays `null` (binds as SQL NULL — fine for nullable columns);
 *  - a parseable UUID becomes the object form;
 *  - an unparsable string passes through as a raw string — PostgreSQL rejects
 *    it with a type error (fail-closed, the correct outcome for a corrupt
 *    reference), H2 coerces it (tests keep asserting the same behaviour).
 *
 * For generated primary keys, bind `UUID.randomUUID()` directly (never
 * `.toString()`). Event ids (`event_id` / `ocr_event_id` are `VARCHAR(128)`
 * in every DDL) stay plain Strings.
 */
object UuidBinds {
    fun bind(value: String?): Any? =
        value?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: value
}
