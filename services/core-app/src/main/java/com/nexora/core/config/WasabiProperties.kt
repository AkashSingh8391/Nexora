package com.nexora.core.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "wasabi")
data class WasabiProperties(
    // Empty defaults are deliberate: the property binding must not fail the
    // whole context on a host that has no WASABI_* env (e.g. the live AWS
    // task def, which carries no Wasabi keys). An unconfigured client still
    // builds; the first real upload/download then surfaces a clear
    // StorageException instead of a boot crash.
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
