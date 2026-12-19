package com.nexora.connector.saas

import com.nexora.connector.config.ConnectorProperties
import com.nexora.connector.registry.CredentialResolver
import com.nexora.connector.saas.dropbox.DropboxSource
import com.nexora.connector.saas.gdrive.GoogleDriveSource
import com.nexora.connector.saas.microsoft365.Microsoft365Source
import com.nexora.connector.saas.xero.XeroSource
import com.nexora.connector.spi.SourceConnector
import com.nexora.connector.store.ConnectionStore
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/**
 * The SaaS connector wiring (PRD §6.5 "one plug-in interface … adding a
 * future connector shall require no pipeline changes"): each provider is
 * built once from the SAME shared seams — a [ProviderHttpClient] transport
 * + the [CredentialResolver] credential door + the deployment
 * [ConnectorProperties] — and registered into
 * [com.nexora.connector.registry.ConnectorRegistry] by source-type name.
 * The whole durable framework (queue, capture handoff, audit, reconcile)
 * inherits every provider unchanged; that is the point of the "dumb
 * connector" SPI.
 *
 *  - Production / dev (`!test`): the [JdkProviderHttpClient] transport +
 *    a [CredentialResolver] backed by the real decrypt door
 *    ([ConnectionStore.credentialFor]) + a shared [XeroThrottle] + the
 *    [SaaSSources] bundle (one of each of the four §6 providers).
 *  - Test: the scripted [FakeProviderHttpClient] + [FakeCredentialResolver]
 *    + a fake-backed [SaaSSources] bundle (see
 *    [com.nexora.connector.support.SaaSTestConfig]) — no real provider is
 *    ever dialed from CI (the standing "never fabricate test results"
 *    rule, applied to the provider boundary the same way
 *    [com.nexora.connector.support.FakeUploadStorage] is applied to
 *    storage).
 */
@Configuration
class SaaSProviderConfig {

    // ── the credential door (the registry's single decrypt seam) ─────────

    @Bean
    @Profile("!test")
    fun connectionCredentialResolver(store: ConnectionStore): CredentialResolver =
        CredentialResolver { firmId, sourceType -> store.credentialFor(firmId, sourceType).plaintext }

    // ── shared provider seams ────────────────────────────────────────────

    @Bean
    @Profile("!test")
    fun jdkProviderHttpClient(props: ConnectorProperties): ProviderHttpClient =
        JdkProviderHttpClient(props)

    @Bean
    fun xeroThrottle(props: ConnectorProperties): XeroThrottle = XeroThrottle.fromProps(props)

    /** The four §6 provider instances, built once (the test profile
     *  registers the fake-backed twin — [com.nexora.connector.support.
     *  SaaSTestConfig] — so exactly ONE [SaaSSources] bean exists per
     *  profile and the registry's [org.springframework.beans.factory.
     *  ObjectProvider] resolves cleanly). */
    @Bean
    @Profile("!test")
    fun saasSources(
        http: ProviderHttpClient,
        resolver: CredentialResolver,
        throttle: XeroThrottle,
        props: ConnectorProperties
    ): SaaSSources =
        SaaSSources(
            m365 = Microsoft365Source(http, resolver, props),
            xero = XeroSource(http, resolver, props, throttle),
            googleDrive = GoogleDriveSource(http, resolver, props),
            dropbox = DropboxSource(http, resolver, props),
        )
}

/**
 * The four SaaS source instances (built once, wired into the registry).
 * A deployment opts a provider in/out via
 * [com.nexora.connector.config.ConnectorProperties.SaasProps] — an
 * opted-out provider is UNREGISTERED (the registry reports it as
 * "unknown source type", not as a broken one), so a host without, say,
 * Dropbox credentials never sees a `dropbox` source it cannot connect.
 */
data class SaaSSources(
    val m365: Microsoft365Source,
    val xero: XeroSource,
    val googleDrive: GoogleDriveSource,
    val dropbox: DropboxSource,
) {
    /** The enabled source types (the registry's `supported()` half). */
    fun supported(p: ConnectorProperties): List<String> = buildList {
        if (p.saas.m365Enabled) add(Microsoft365Source.SOURCE_TYPE)
        if (p.saas.xeroEnabled) add(XeroSource.SOURCE_TYPE)
        if (p.saas.googleDriveEnabled) add(GoogleDriveSource.SOURCE_TYPE)
        if (p.saas.dropboxEnabled) add(DropboxSource.SOURCE_TYPE)
    }

    /** The enabled provider for [sourceType], or null when the type is
     *  not enabled here (the registry turns that into its
     *  [com.nexora.connector.registry.ConnectorRegistry.
     *  UnknownSourceException]). */
    fun get(sourceType: String, p: ConnectorProperties): SourceConnector? = when (sourceType) {
        Microsoft365Source.SOURCE_TYPE -> if (p.saas.m365Enabled) m365 else null
        XeroSource.SOURCE_TYPE -> if (p.saas.xeroEnabled) xero else null
        GoogleDriveSource.SOURCE_TYPE -> if (p.saas.googleDriveEnabled) googleDrive else null
        DropboxSource.SOURCE_TYPE -> if (p.saas.dropboxEnabled) dropbox else null
        else -> null
    }
}
