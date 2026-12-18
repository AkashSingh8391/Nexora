package com.haawks.connector.support

import com.haawks.connector.config.ConnectorProperties
import com.haawks.connector.registry.CredentialResolver
import com.haawks.connector.saas.HttpResult
import com.haawks.connector.saas.ProviderHttpClient
import com.haawks.connector.saas.SaaSSources
import com.haawks.connector.saas.XeroThrottle
import com.haawks.connector.saas.dropbox.DropboxSource
import com.haawks.connector.saas.gdrive.GoogleDriveSource
import com.haawks.connector.saas.microsoft365.Microsoft365Source
import com.haawks.connector.saas.xero.XeroSource
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The test-profile provider transport (the [FakeUploadStorage] pattern,
 * applied to the provider boundary): a SCRIPTED [ProviderHttpClient] so a
 * Spring context can never dial a real provider from CI.
 *
 * Two scripting styles, both asserted through [recorded]:
 *  - [enqueue] — the NEXT call of ANY route returns [script] (call order,
 *    the shape of a scripted multi-call walk: probe → files → content);
 *  - [route] — EVERY call whose method+url start with the route prefix
 *    drains that route's own script queue (the shape of "the Files
 *    endpoint returns these pages, the Organisation endpoint returns that").
 *
 * The [recorded] log (method + url + headers + body) is the assertion
 * surface: a test that says "the Xero walk called /files.xro/1.0/Files with
 * the Bearer token + the xero-tenant-id header" reads the log, not a
 * network trace (the standing "never fabricate test results" rule — the
 * provider boundary is asserted the same way storage is).
 */
class FakeProviderHttpClient : ProviderHttpClient {

    /** One scripted provider response. */
    data class Script(
        val status: Int,
        val body: String,
        val contentType: String? = "application/json"
    ) {
        fun bytes(): ByteArray = body.toByteArray(Charsets.UTF_8)
    }

    /** A recorded provider call (the assertion surface). */
    data class RecordedCall(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val query: Map<String, String>,
        val body: ByteArray?,
    ) {
        fun bodyText(): String? = body?.let { String(it, Charsets.UTF_8) }
    }

    private val inOrder = ConcurrentLinkedQueue<Script>()
    private val byRoute = ConcurrentHashMap<String, ConcurrentLinkedQueue<Script>>()
    private val routeKeys = java.util.concurrent.CopyOnWriteArrayList<String>()
    val recorded = ConcurrentLinkedQueue<RecordedCall>()

    /** Enqueue the next provider response (any route, call order). */
    fun enqueue(script: Script) { inOrder.add(script) }

    /** Script EVERY call whose "METHOD url" starts with [routePrefix]. */
    fun route(routePrefix: String, vararg scripts: Script) {
        val q = ConcurrentLinkedQueue<Script>()
        q.addAll(scripts.toList())
        byRoute[routePrefix] = q
        if (!routeKeys.contains(routePrefix)) routeKeys.add(routePrefix)
    }

    fun reset() {
        inOrder.clear(); byRoute.clear(); routeKeys.clear(); recorded.clear()
    }

    /** A single recorded call (or null). */
    fun lastCall(): RecordedCall? = recorded.peek()

    /** The recorded call whose url contains [fragment], or null. */
    fun callFor(fragment: String): RecordedCall? =
        recorded.firstOrNull { it.url.contains(fragment) }

    private fun scriptFor(method: String, url: String): Script {
        // In-order script wins (a test that scripts a full walk).
        inOrder.poll()?.let { return it }
        // Otherwise the first route prefix that matches and still has scripts.
        for (prefix in routeKeys) {
            val q = byRoute[prefix] ?: continue
            if (("$method $url").startsWith(prefix)) q.poll()?.let { return it }
        }
        // No script: a provider-side fault (a 500 the adapter's taxonomy
        // maps onto a RETRYABLE item — never a silent success).
        return Script(500, """{"error":"no script for $method $url"}""")
    }

    override fun call(
        method: String,
        url: String,
        headers: Map<String, String>,
        query: Map<String, String>,
        body: ByteArray?,
    ): HttpResult {
        recorded.add(RecordedCall(method, url, headers, query, body))
        val script = scriptFor(method, url)
        return HttpResult(script.status, script.bytes(), script.contentType)
    }
}

/**
 * The test-profile credential door: a firm → sourceType → credential-JSON
 * map a test sets. A real [CredentialResolver] reads the sealed DB row;
 * this one is scripted, so a durable backfill / drain test can say "the
 * firm's live token is X" without a sealed envelope.
 */
class FakeCredentialResolver : CredentialResolver {
    private val byFirm = ConcurrentHashMap<String, MutableMap<String, String?>>()

    fun set(firmId: String, sourceType: String, credentialJson: String?) {
        val m = byFirm.computeIfAbsent(firmId) { ConcurrentHashMap() }
        m[sourceType] = credentialJson
    }

    fun reset() = byFirm.clear()

    override fun resolve(firmId: UUID, sourceType: String): String? =
        byFirm[firmId.toString()]?.get(sourceType)
}

/**
 * The test-profile SaaS bundle: the four provider sources built on the
 * fake seams (the `!test` twin lives in
 * [com.haawks.connector.saas.SaaSProviderConfig]). Exactly ONE
 * [SaaSSources] bean exists per profile, so the registry's
 * [org.springframework.beans.factory.ObjectProvider] resolves cleanly.
 * The Xero throttle is scripted-bypassed (huge caps, no sleep) so a test
 * walk never blocks on the real 60/min window.
 */
@Configuration
@Profile("test")
class SaaSTestConfig {

    @Bean
    fun fakeProviderHttpClient(): FakeProviderHttpClient = FakeProviderHttpClient()

    @Bean
    fun fakeCredentialResolver(): FakeCredentialResolver = FakeCredentialResolver()

    @Bean
    @Primary
    fun testSaaSSources(
        http: FakeProviderHttpClient,
        resolver: FakeCredentialResolver,
        props: ConnectorProperties
    ): SaaSSources = SaaSSources(
        m365 = Microsoft365Source(http, resolver, props),
        xero = XeroSource(http, resolver, props, XeroThrottle(perMinute = 10_000, perSecond = 10_000)),
        googleDrive = GoogleDriveSource(http, resolver, props),
        dropbox = DropboxSource(http, resolver, props),
    )
}
