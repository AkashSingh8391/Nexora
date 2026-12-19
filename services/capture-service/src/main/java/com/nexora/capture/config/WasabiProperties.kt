package com.nexora.capture.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Mirrors `core-app`'s WasabiProperties (same WASABI_* env contract).
 *
 * Empty defaults are deliberate: binding must not fail the context on a host
 * without WASABI_* env — an unconfigured client still builds and the first
 * real fetch surfaces a clear error instead of a boot crash.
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
