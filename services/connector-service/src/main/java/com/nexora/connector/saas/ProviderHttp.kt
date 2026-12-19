package com.nexora.connector.saas

import com.nexora.connector.config.ConnectorProperties
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * One provider HTTP response (the shared seam every SaaS adapter runs
 * against — and every unit test replaces with a scripted fake).
 */
data class HttpResult(
    val status: Int,
    val body: ByteArray,
    val contentType: String?
) {
    fun text(): String = String(body, Charsets.UTF_8)

    override fun equals(other: Any?) =
        other is HttpResult && status == other.status && body.contentEquals(other.body) && contentType == other.contentType

    override fun hashCode(): Int = status * 31 + body.contentHashCode()
}

/**
 * The provider HTTP boundary (PRD §6.5: "adding a future connector shall
 * require no pipeline changes" — the providers all sit on THIS seam, and
 * tests sit on the same seam). One [call] for GET and POST alike: the
 * provider adapters build a URL + headers + optional body; the transport
 * is the single swappable piece.
 *
 * The default [JdkProviderHttpClient] is the JDK's `java.net.http` client
 * (no new third-party dependency — the module's standing rule); the test
 * profile substitutes a scripted fake (the [FakeProviderHttpClient]
 * pattern from [com.nexora.connector.support.FakeUploadStorage]).
 */
fun interface ProviderHttpClient {
    /**
     * Run one provider call. [query] values are appended URL-encoded;
     * [body] (POST) is sent verbatim with the call's `Content-Type`
     * header.
     */
    fun call(
        method: String,
        url: String,
        headers: Map<String, String>,
        query: Map<String, String>,
        body: ByteArray?,
    ): HttpResult
}

/**
 * A provider call that did not return 2xx — the shared exception every
 * SaaS source throws from its list/fetch paths. The classification is
 * the §6.5 "nothing fails silently" taxonomy:
 *
 *  - [retryable] (429 / 5xx / IO) → the bulk worker prefixes the item
 *    failure `STORAGE_` and the drain lane re-drives it (a provider
 *    outage must not lose a backfill item);
 *  - [gone] (404) → the source item no longer exists (a file removed
 *    between walk and drain) → the worker SKIPs it, terminal;
 *  - 401/403 → the stored credential is rejected (revoked / expired
 *    beyond refresh) → the source reports it to [com.nexora.connector.
 *    spi.SourceConnector.authenticate] as a TERMINAL failure (§6.5
 *    "token expiry/revocation shall be detected and surfaced
 *    prominently"), and a re-drive fails until the firm reconnects.
 */
class ProviderHttpException(
    val provider: String,
    val status: Int,
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause) {
    val retryable: Boolean get() = status == 429 || status >= 500
    val gone: Boolean get() = status == 404
    /** 401/403 — a credential problem, not a transient one. */
    val credentialRejected: Boolean get() = status == 401 || status == 403
}

/** The real transport: JDK HttpClient, the deployment's shared provider
 *  timeouts ([ConnectorProperties.SaasProps]). Registered as the
 *  `!test`-profile [ProviderHttpClient] bean by
 *  [com.nexora.connector.saas.SaaSProviderConfig] (the test profile's
 *  scripted fake is the ONLY [ProviderHttpClient] bean there, so a Spring
 *  context can never dial a real provider from CI). */
class JdkProviderHttpClient(private val props: ConnectorProperties) : ProviderHttpClient {

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(props.saas.providerConnectTimeoutMillis))
        .build()

    override fun call(
        method: String,
        url: String,
        headers: Map<String, String>,
        query: Map<String, String>,
        body: ByteArray?
    ): HttpResult {
        val uri = if (query.isEmpty()) {
            URI(url)
        } else {
            val qs = query.entries.joinToString("&") { (k, v) ->
                "$k=${URLEncoder.encode(v, Charsets.UTF_8)}"
            }
            URI("$url?$qs")
        }
        val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(props.saas.providerReadTimeoutMillis))
        headers.forEach { (k, v) -> builder.header(k, v) }
        if (method.equals("POST", ignoreCase = true)) {
            builder.POST(HttpRequest.BodyPublishers.ofByteArray(body ?: ByteArray(0)))
        } else {
            builder.GET()
        }
        return try {
            val resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
            HttpResult(resp.statusCode(), resp.body(), resp.headers().firstValue("content-type").orElse(null))
        } catch (e: java.io.IOException) {
            // A connection-level fault (DNS, reset, timeout) is a
            // TRANSIENT provider failure — the drain re-drives it.
            throw ProviderHttpException(providerName(url), status = -1, "provider call to $url failed: ${e.message}", e)
        }
    }

    private fun providerName(url: String): String = when {
        "graph.microsoft.com" in url -> "m365"
        "xero" in url -> "xero"
        "googleapis.com" in url -> "gdrive"
        "dropbox" in url -> "dropbox"
        else -> "provider"
    }
}
