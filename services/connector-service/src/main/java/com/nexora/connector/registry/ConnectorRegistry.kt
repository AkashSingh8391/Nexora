package com.nexora.connector.registry

import com.nexora.connector.config.ConnectorProperties
import com.nexora.connector.local.LocalFolderSource
import com.nexora.connector.saas.SaaSSources
import com.nexora.connector.spi.SourceConnector
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

/**
 * The source-type → [SourceConnector] factory — the "single plug-in
 * interface" of PRD §6.5. A new provider registers here by name and the
 * whole durable framework (registry, bulk/backfill channel, capture
 * handoff, audit) inherits it UNCHANGED: adding a provider needs no
 * pipeline change.
 *
 * Two source families are merged in one registry:
 *
 *  - the built-in [com.nexora.connector.local.LocalFolderSource]
 *    (`local_folder`) — a server-hosted folder the firm consents to read,
 *    which needs no external credential (the demo source that lets the
 *    framework ship with zero third-party dependencies);
 *
 *  - the four SaaS providers (Microsoft 365, Xero, Google Drive, Dropbox —
 *    §6.1/§6.2/§6.3), built once as a [SaaSSources] bundle from the shared
 *    provider seams (the [com.nexora.connector.saas.ProviderHttpClient]
 *    transport + the [CredentialResolver] credential door + the
 *    deployment [ConnectorProperties]) and registered by their
 *    [SourceConnector.sourceType].
 *
 * The [SaaSSources] bundle is injected through an [ObjectProvider]: the
 * production / dev profiles register it (real transport), the test profile
 * registers a fake-backed one (no real provider is ever dialed from CI),
 * and a deployment that has opted every provider out simply has no bundle
 * (the registry then serves only `local_folder`). `ifAvailable` is the
 * whole optional-injection story — no `@Autowired(required = false)`
 * acrobatics, no second constructor.
 */
@Component
class ConnectorRegistry(
    private val props: ConnectorProperties,
    private val saas: ObjectProvider<SaaSSources>
) {
    private val log = LoggerFactory.getLogger(ConnectorRegistry::class.java)

    /** The SaaS provider bundle, when this deployment has one. */
    private val sources: SaaSSources? get() = saas.ifAvailable

    init {
        log.info(
            "connector registry: source types = [{}] (local_folder base dir configured={})",
            supported(),
            props.sourceBaseDir.isNotBlank()
        )
    }

    /** The source types this deployment can serve. */
    fun supported(): List<String> =
        (listOf(LocalFolderSource.SOURCE_TYPE) + (sources?.supported(props) ?: emptyList())).distinct()

    fun get(sourceType: String): SourceConnector = when (sourceType) {
        LocalFolderSource.SOURCE_TYPE -> LocalFolderSource { props.sourceBaseDir }
        else -> sources?.get(sourceType, props) ?: throw UnknownSourceException(sourceType)
    }

    class UnknownSourceException(val sourceType: String) :
        IllegalStateException("no built-in connector for source type '$sourceType'")
}
