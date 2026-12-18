package com.haawks.connector.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Mirrors `core-app`/`capture-service`'s WasabiProperties (the same
 * `WASABI_*` env contract) — the bulk-import channel uploads source bytes to
 * the SAME Wasabi bucket the pipeline fetches from, so all three services
 * must agree on the env shape.
 *
 * Empty defaults are deliberate: binding must not fail the context on a
 * host without `WASABI_*` env — an unconfigured client still builds and the
 * first real upload surfaces a clear "storage not configured" error instead
 * of a boot crash (the item is re-queued, nothing is lost).
 */
@ConfigurationProperties(prefix = "wasabi")
data class WasabiProperties(
    val accessKey: String = "",
    val secretKey: String = "",
    val bucket: String = "",
    val region: String = "us-east-1",
    val endpoint: String = ""
) {
    val configured: Boolean
        get() = accessKey.isNotBlank() && secretKey.isNotBlank() &&
            bucket.isNotBlank() && endpoint.isNotBlank()
}
