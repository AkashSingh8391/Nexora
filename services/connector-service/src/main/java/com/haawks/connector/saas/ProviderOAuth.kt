package com.haawks.connector.saas

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.core.env.Environment
import org.springframework.stereotype.Service
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

@Service
open class ProviderOAuth(private val env: Environment) {
    private class Provider(val login: String, val token: String, val scope: String)
    private val providers = mapOf(
        "microsoft365" to Provider("https://login.microsoftonline.com/common/oauth2/v2.0/authorize",
            "https://login.microsoftonline.com/common/oauth2/v2.0/token", "offline_access https://graph.microsoft.com/Files.Read"),
        "googledrive" to Provider("https://accounts.google.com/o/oauth2/v2/auth",
            "https://oauth2.googleapis.com/token", "https://www.googleapis.com/auth/drive.readonly"),
        "dropbox" to Provider("https://www.dropbox.com/oauth2/authorize",
            "https://api.dropboxapi.com/oauth2/token", "files.metadata.read files.content.read"),
        "xero" to Provider("https://login.xero.com/identity/connect/authorize",
            "https://identity.xero.com/connect/token", "offline_access accounting.settings.read accounting.contacts.read accounting.invoices.read accounting.attachments.read files.read accounting.reports.balancesheet.read accounting.reports.profitandloss.read")
    )
    private val mapper = jacksonObjectMapper()
    private val random = SecureRandom()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private fun nonce() = encoder.encodeToString(ByteArray(32).also(random::nextBytes))
    private class Pending(val type: String, val owner: List<String>, val verifier: String, val expires: Instant)
    private val pending = ConcurrentHashMap<String, Pending>()
    private fun config(type: String, key: String) = env.getProperty("CONNECTOR_" + type.uppercase() + "_" + key)?.trim()
    private fun redirect() = env.getProperty("CONNECTOR_OAUTH_REDIRECT_URI", "http://localhost:5173/connections")
    private fun encode(values: Map<String,String>) = values.entries.joinToString("&") {
        it.key + "=" + URLEncoder.encode(it.value, Charsets.UTF_8)
    }
    fun start(type: String, owner: List<String>): String {
        val provider = requireNotNull(providers[type])
        val id = config(type,"CLIENT_ID")
        check(!id.isNullOrBlank() && !config(type,"CLIENT_SECRET").isNullOrBlank() &&
            com.haawks.connector.cred.CredentialEnvelope.keyFrom(env.getProperty("CONNECTOR_CREDENTIAL_KEY")) != null) {
            "Provider sign-in is not set up yet. Please contact your administrator."
        }
        val callback = URI.create(redirect())
        check(callback.scheme == "https" || (callback.scheme == "http" && callback.host == "localhost"))
        val state = nonce()
        val verifier = nonce()
        val args = mutableMapOf("client_id" to id, "redirect_uri" to redirect(), "response_type" to "code",
            "scope" to (config(type,"SCOPES") ?: provider.scope), "state" to state)
        if (type != "xero") {
            args["code_challenge_method"] = "S256"
            args["code_challenge"] = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        }
        if (type == "googledrive") args.putAll(mapOf("access_type" to "offline", "prompt" to "consent"))
        if (type == "dropbox") args["token_access_type"] = "offline"
        if (type == "microsoft365") args["prompt"] = "select_account"
        pending.entries.removeIf { it.value.expires.isBefore(Instant.now()) }
        check(pending.size < 2000)
        pending[state] = Pending(type,owner,verifier,Instant.now().plusSeconds(600))
        return provider.login + "?" + encode(args)
    }

    fun finish(owner: List<String>, state: String, code: String): Pair<String,String> {
        val p = pending.remove(state)
        require(p != null && p.owner == owner && p.expires.isAfter(Instant.now()) && code.isNotBlank()) {
            "Sign-in expired. Please connect again."
        }
        val args = mutableMapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirect())
        if (p.type != "xero") args["code_verifier"] = p.verifier
        return p.type to exchange(p.type,args,null)
    }

    fun refresh(type: String, raw: String): String {
        val saved = mapper.readTree(raw)
        if (saved.path("oauthProvider").asText() != type ||
            saved.path("expiresAt").asLong(Long.MAX_VALUE) > Instant.now().epochSecond + 90) return raw
        val refresh = saved.path("refreshToken").asText("")
        check(refresh.isNotBlank()) { "Reconnect this provider to continue." }
        return exchange(type,mutableMapOf("grant_type" to "refresh_token","refresh_token" to refresh),saved)
    }

    protected open fun request(builder: HttpRequest.Builder): JsonNode {
        val result = http.send(builder.timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString())
        if (result.statusCode() !in 200..299) {
            val issue = when (runCatching { mapper.readTree(result.body()).path("error").asText() }.getOrNull()) {
                "invalid_client", "unauthorized_client" -> "OAUTH_CLIENT_INVALID"
                "invalid_grant" -> "OAUTH_GRANT_INVALID"
                "redirect_uri_mismatch" -> "OAUTH_REDIRECT_INVALID"
                else -> "OAUTH_EXCHANGE_FAILED"
            }
            org.slf4j.LoggerFactory.getLogger(javaClass).warn("OAuth exchange failed: {} HTTP {}", issue, result.statusCode())
            error(issue)
        }
        return mapper.readTree(result.body())
    }

    private fun exchange(type: String, args: MutableMap<String,String>, previous: JsonNode?): String {
        val id = checkNotNull(config(type,"CLIENT_ID"))
        val secret = checkNotNull(config(type,"CLIENT_SECRET"))
        val builder = HttpRequest.newBuilder(URI.create(providers.getValue(type).token))
            .header("Content-Type","application/x-www-form-urlencoded")
        if (type == "xero") {
            builder.header("Authorization","Basic " + Base64.getEncoder().encodeToString((id + ":" + secret).toByteArray()))
        } else {
            args["client_id"] = id
            args["client_secret"] = secret
        }
        val tokens = request(builder.POST(HttpRequest.BodyPublishers.ofString(encode(args))))
        val access = tokens.path("access_token").asText("")
        check(access.isNotBlank()) { "Please reconnect your account." }
        val result = mapper.createObjectNode().put("accessToken", access).put("oauthProvider", type)
        val refresh = tokens.path("refresh_token").asText(previous?.path("refreshToken")?.asText() ?: "")
        if (refresh.isNotBlank()) result.put("refreshToken",refresh)
        if (tokens.has("expires_in")) result.put("expiresAt",Instant.now().epochSecond + tokens.path("expires_in").asLong())
        if (type == "xero") {
            val scope = tokens.path("scope").asText(previous?.path("grantedScope")?.asText() ?: "")
            result.put("grantedScope", scope)
            val tenant = previous?.get("providerTenant")?.asText() ?: run {
                val links = request(HttpRequest.newBuilder(URI.create("https://api.xero.com/connections"))
                    .header("Authorization","Bearer " + access).GET())
                check(links.size() == 1) { "Connect one Xero organisation at a time." }
                links[0].path("tenantId").asText()
            }
            check(tenant.isNotBlank())
            result.put("providerTenant",tenant)
        }
        return mapper.writeValueAsString(result)
    }
}
