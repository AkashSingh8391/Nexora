package com.nexora.connector.saas

import com.nexora.connector.config.ConnectorProperties
import com.nexora.connector.support.FakeCredentialResolver
import com.nexora.connector.support.FakeProviderHttpClient
import com.nexora.connector.support.ConnectorTestData
import com.nexora.shared.tenant.TenantContext

/**
 * Shared helpers for the four SaaS provider unit tests. Each test builds the
 * provider against the SCRIPTED [FakeProviderHttpClient] +
 * [FakeCredentialResolver] seams and points the base URLs at fake hosts, so
 * no real provider is ever dialed (the standing "never fabricate test
 * results" rule: the provider boundary is asserted through the recorded
 * calls, exactly the way storage is asserted through
 * [com.nexora.connector.support.FakeUploadStorage]).
 *
 * A test asserts two things: (a) the provider's request shape — the URL
 * path, the Bearer / tenant headers, the query or JSON body — read back from
 * [FakeProviderHttpClient.recorded]; and (b) the SPI result the adapter
 * decoded from the scripted response.
 */

/** A [ConnectorProperties] with every SaaS base redirected to a fake host. */
fun fakeProps(): ConnectorProperties = ConnectorProperties(
    saas = ConnectorProperties.SaasProps(
        m365GraphBase = "https://graph.example/v1.0",
        xeroBase = "https://xero.example",
        googleDriveBase = "https://drive.example/v3",
        dropboxApiBase = "https://dbapi.example",
        dropboxContentBase = "https://dbcontent.example",
    )
)

/** The sealed credential JSON a provider token decodes to (a live access
 *  token + an unexpired expiry + the provider tenant the adapters assert on
 *  in their request headers). */
const val XERO_CRED = """{"provider":"xero","accessToken":"tok-xero","expiresAt":9999999999,"providerTenant":"ORG-42"}"""
const val M365_CRED = """{"provider":"m365","accessToken":"tok-m365","expiresAt":9999999999}"""
const val GDRIVE_CRED = """{"provider":"gdrive","accessToken":"tok-gdrive","expiresAt":9999999999}"""
const val DROPBOX_CRED = """{"provider":"dropbox","accessToken":"tok-dropbox","expiresAt":9999999999}"""

/** An EXPIRED credential (the §6.5 token-expiry tests). */
const val EXPIRED_CRED = """{"provider":"xero","accessToken":"tok-stale","expiresAt":1}"""

/** A [FakeCredentialResolver] primed so the acting firm's [sourceType] live
 *  credential resolves to [credentialJson] — the durable [liveCredential]
 *  half of the token seam. */
fun fakeResolver(sourceType: String, credentialJson: String, firmId: String = ConnectorTestData.FIRM): FakeCredentialResolver {
    val r = FakeCredentialResolver()
    r.set(firmId, sourceType, credentialJson)
    return r
}

/** Run [block] as the acting firm (the [TenantContext] the [liveCredential]
 *  re-read keys on); the context is always cleared afterwards. */
inline fun <T> withActingFirm(block: () -> T): T {
    TenantContext.set(ConnectorTestData.TENANT, ConnectorTestData.FIRM)
    return try {
        block()
    } finally {
        TenantContext.clear()
    }
}
