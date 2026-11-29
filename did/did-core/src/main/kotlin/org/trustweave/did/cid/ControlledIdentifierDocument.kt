package org.trustweave.did.cid

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.net.PrivateNetworkGuard
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import kotlin.time.Instant

/**
 * W3C Controlled Identifiers v1.0 (`https://www.w3.org/ns/cid/v1`) constants.
 */
object CidConstants {
    const val CONTEXT_V1 = "https://www.w3.org/ns/cid/v1"
    const val TYPE_MULTIKEY = "Multikey"
    const val TYPE_JSON_WEB_KEY = "JsonWebKey"
}

/**
 * Verification method inside a W3C Controlled Identifier Document (CID 1.0 §2.2), supporting
 * non-DID HTTPS controller IRIs as well as `expires` and `revoked` timestamps.
 */
@Serializable
data class CidVerificationMethod(
    val id: String,
    val type: String,
    val controller: String,
    val publicKeyMultibase: String? = null,
    val publicKeyJwk: JsonObject? = null,
    val expires: Instant? = null,
    val revoked: Instant? = null,
) {
    fun isActiveAt(at: Instant): Boolean = (expires == null || at < expires) && (revoked == null || at < revoked)
}

/**
 * W3C Controlled Identifier Document (`https://www.w3.org/ns/cid/v1`).
 *
 * Generalizes DID Documents to support HTTPS/URL-based controlled identifiers (e.g.,
 * `https://issuer.example/controller.json`).
 */
@Serializable
data class ControlledIdentifierDocument(
    @SerialName("@context")
    val context: List<String> = listOf(CidConstants.CONTEXT_V1),
    val id: Iri,
    val alsoKnownAs: List<String> = emptyList(),
    val controller: List<String> = emptyList(),
    val verificationMethod: List<CidVerificationMethod> = emptyList(),
    val authentication: List<String> = emptyList(),
    val assertionMethod: List<String> = emptyList(),
    val keyAgreement: List<String> = emptyList(),
    val capabilityInvocation: List<String> = emptyList(),
    val capabilityDelegation: List<String> = emptyList(),
) {
    /** Finds a verification method by full ID or fragment (`#key-1`). */
    fun findVerificationMethod(idOrFragment: String): CidVerificationMethod? {
        val target = if (idOrFragment.startsWith("#")) "${id.value}$idOrFragment" else idOrFragment
        return verificationMethod.firstOrNull { it.id == target || it.id == idOrFragment }
    }
}

/**
 * Pluggable fetcher for HTTPS Controlled Identifier Documents.
 */
fun interface CidDocumentFetcher {
    suspend fun fetch(uri: URI): String?
}

/**
 * HTTPS Controlled Identifier Document resolver per W3C Controlled Identifiers v1.0.
 *
 * Enforces HTTPS-only (unless [allowHttpForTesting] is true) and SSRF private-network blocking
 * via [PrivateNetworkGuard] on default HTTP fetches.
 */
class ControlledIdentifierResolver(
    private val fetcher: CidDocumentFetcher? = null,
    private val allowHttpForTesting: Boolean = false,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun resolve(identifier: Iri): ControlledIdentifierDocument? =
        withContext(Dispatchers.IO) {
            val rawUri = identifier.value.substringBefore('#')
            val uri = runCatching { URI(rawUri) }.getOrNull() ?: return@withContext null
            val scheme = uri.scheme?.lowercase()
            if (!allowHttpForTesting && scheme != "https") {
                throw IllegalArgumentException("ControlledIdentifierResolver requires HTTPS URLs: '$rawUri'")
            }
            val body =
                if (fetcher != null) {
                    fetcher.fetch(uri)
                } else {
                    fetchSsrfGuarded(uri)
                } ?: return@withContext null

            parse(json.parseToJsonElement(body).jsonObject)
        }

    fun parse(obj: JsonObject): ControlledIdentifierDocument {
        val idStr = obj["id"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("CID document missing 'id'")
        val contexts =
            when (val ctx = obj["@context"]) {
                is JsonPrimitive -> listOfNotNull(ctx.contentOrNull)
                is JsonArray -> ctx.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                else -> listOf(CidConstants.CONTEXT_V1)
            }
        val controller =
            when (val c = obj["controller"]) {
                is JsonPrimitive -> listOfNotNull(c.contentOrNull)
                is JsonArray -> c.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                else -> emptyList()
            }
        val aka =
            (obj["alsoKnownAs"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

        val vms =
            (obj["verificationMethod"] as? JsonArray)
                ?.mapNotNull { el ->
                    val vmObj = el as? JsonObject ?: return@mapNotNull null
                    val rawId = vmObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val resolvedId = if (rawId.startsWith("#")) "$idStr$rawId" else rawId
                    val type = vmObj["type"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val vmCtrl = vmObj["controller"]?.jsonPrimitive?.contentOrNull ?: idStr
                    CidVerificationMethod(
                        id = resolvedId,
                        type = type,
                        controller = vmCtrl,
                        publicKeyMultibase = vmObj["publicKeyMultibase"]?.jsonPrimitive?.contentOrNull,
                        publicKeyJwk = vmObj["publicKeyJwk"] as? JsonObject,
                        expires = vmObj["expires"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() },
                        revoked = vmObj["revoked"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() },
                    )
                }.orEmpty()

        fun parseRel(name: String): List<String> =
            (obj[name] as? JsonArray)
                ?.mapNotNull { el ->
                    val raw =
                        when (el) {
                            is JsonPrimitive -> el.contentOrNull
                            is JsonObject -> el["id"]?.jsonPrimitive?.contentOrNull
                            else -> null
                        }
                    raw?.let { if (it.startsWith("#")) "$idStr$it" else it }
                }.orEmpty()

        return ControlledIdentifierDocument(
            context = contexts,
            id = Iri(idStr),
            alsoKnownAs = aka,
            controller = controller,
            verificationMethod = vms,
            authentication = parseRel("authentication"),
            assertionMethod = parseRel("assertionMethod"),
            keyAgreement = parseRel("keyAgreement"),
            capabilityInvocation = parseRel("capabilityInvocation"),
            capabilityDelegation = parseRel("capabilityDelegation"),
        )
    }

    private fun fetchSsrfGuarded(uri: URI): String? {
        val host = uri.host ?: throw IllegalArgumentException("CID URL missing host: $uri")
        if (!allowHttpForTesting) {
            val addrs = InetAddress.getAllByName(host)
            addrs.forEach { addr ->
                require(!PrivateNetworkGuard.isDisallowed(addr)) {
                    "Refusing to fetch CID document from non-public address: ${addr.hostAddress}"
                }
            }
        }
        val conn = uri.toURL().openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 5_000
        conn.readTimeout = 10_000
        conn.setRequestProperty("Accept", "application/ld+json, application/json")
        return try {
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }
}
