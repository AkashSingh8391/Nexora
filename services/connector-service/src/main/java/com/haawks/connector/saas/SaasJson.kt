package com.haawks.connector.saas

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/**
 * The single JSON-decode path every SaaS provider adapter uses. One shared
 * mapper, one [parse]: a provider response that is not valid JSON is a
 * clean null (the caller treats it as "empty / no result") rather than a
 * crash — a malformed provider page is a provider-side fault the adapter
 * already guarded against (an unexpected status threw a
 * [ProviderHttpException] before the body was ever read), and a body the
 * provider returned but we cannot decode is reported, not fatal.
 */
object SaasJson {
    private val mapper = jacksonObjectMapper()

    /** Parse [json] to a Jackson tree, or null when it is not parseable. */
    fun parse(json: String): com.fasterxml.jackson.databind.JsonNode? =
        runCatching { mapper.readTree(json) }.getOrNull()
}
