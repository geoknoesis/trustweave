package org.trustweave.referencewallet.lib

import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.trustweave.referencewallet.BuildConfig

/**
 * HTTP client supporting both the default demo backend AND dynamic issuer/verifier
 * URLs parsed from scanned QR codes, NFC NDEF tags, and OS deep links.
 */
class DemoBackend(
    private val baseUrl: String = BuildConfig.DEMO_BACKEND_BASE_URL,
) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class CredentialOffer(
        val format: String,
        val credential: String,
        val issuer: String,
        val selectivelyDisclosable: List<String> = emptyList(),
    )

    @Serializable
    data class PresentationRequestParams(
        val verifier: String,
        val audience: String,
        val nonce: String,
        val acceptedTypes: List<String>,
    )

    @Serializable
    data class VerificationCheck(val step: String, val passed: Boolean, val detail: String? = null)

    @Serializable
    data class VerifiedCredentialView(
        val type: List<String>,
        val issuer: String,
        val subject: String,
        val disclosedClaims: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
        val withheldClaimNames: List<String>? = null,
    )

    @Serializable
    data class VerificationResponse(
        val valid: Boolean,
        val checks: List<VerificationCheck>,
        val holder: String? = null,
        val credentials: List<VerifiedCredentialView>? = null,
    )

    @Serializable
    private data class VerifyRequest(
        val presentation: String,
        val format: String,
        val expectedNonce: String,
    )

    @Serializable
    private data class PublicClaimResponse(
        val found: Boolean = false,
        val alreadyClaimed: Boolean = false,
        val offerUri: String? = null,
        val issuerName: String? = null,
        val credentialTypeName: String? = null,
        val error: String? = null,
    )

    @Serializable
    private data class Oid4VciTokenResponse(
        @SerialName("access_token") val accessToken: String? = null,
        @SerialName("c_nonce") val cNonce: String? = null,
        val error: String? = null,
        @SerialName("error_description") val errorDescription: String? = null,
    )

    @Serializable
    private data class IssuerIdentity(val issuerDids: List<String> = emptyList())

    suspend fun receiveCredential(subjectDid: String): CredentialOffer = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(subjectDid, "UTF-8")
        val req = Request.Builder().url("$baseUrl/api/demo-issuer/credential?subject=$encoded").get().build()
        http.newCall(req).execute().use { response ->
            require(response.isSuccessful) { "Could not reach issuer (HTTP ${response.code})." }
            val body = response.body?.string() ?: error("Empty issuer response")
            json.decodeFromString(CredentialOffer.serializer(), body)
        }
    }

    /** Claim a credential from a scanned QR / NFC / deep-link offer (direct, hosted /claim/, or OpenID4VCI pre-authorized). */
    suspend fun claimIncomingOffer(
        offer: PayloadRouter.IncomingOffer,
        subjectDid: String,
        signProofJwt: ((nonce: String, audience: String) -> String)? = null,
    ): CredentialOffer = withContext(Dispatchers.IO) {
        when (offer) {
            is PayloadRouter.IncomingOffer.TrustWeaveDirect -> {
                val resolvedBase = PayloadRouter.resolveHostUrl(offer.issuerUrl, baseUrl)
                val endpoint = if (offer.credentialEndpoint.startsWith("/")) offer.credentialEndpoint else "/${offer.credentialEndpoint}"
                val encodedSubject = URLEncoder.encode(subjectDid, "UTF-8")
                val studentQuery = offer.studentId?.let { "&studentId=${URLEncoder.encode(it, "UTF-8")}" } ?: ""
                val req = Request.Builder()
                    .url("$resolvedBase$endpoint?subject=$encodedSubject$studentQuery")
                    .get()
                    .build()
                http.newCall(req).execute().use { response ->
                    require(response.isSuccessful) { "Issuer returned HTTP ${response.code}." }
                    val body = response.body?.string() ?: error("Empty issuer response")
                    json.decodeFromString(CredentialOffer.serializer(), body)
                }
            }
            is PayloadRouter.IncomingOffer.HostedClaim -> {
                val resolvedBase = PayloadRouter.resolveHostUrl(offer.baseUrl, baseUrl)
                val encodedCode = URLEncoder.encode(offer.offerCode, "UTF-8").replace("+", "%20")
                val req = Request.Builder()
                    .url("$resolvedBase/api/public/claim/$encodedCode")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                val claimData = http.newCall(req).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val parsed = runCatching {
                        json.decodeFromString(PublicClaimResponse.serializer(), body)
                    }.getOrNull()
                    require(response.isSuccessful) {
                        parsed?.error ?: "Could not load credential invitation (HTTP ${response.code})."
                    }
                    parsed ?: error("Empty credential invitation response.")
                }
                if (!claimData.found) {
                    throw IllegalStateException("This credential invitation is no longer valid or has expired.")
                }
                if (claimData.alreadyClaimed) {
                    throw IllegalStateException("This credential invitation has already been claimed.")
                }
                val offerUri = claimData.offerUri?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException(claimData.error ?: "This credential invitation is missing its offer details.")
                val oid4vciOffer = PayloadRouter.parseIncomingOffer(offerUri) as? PayloadRouter.IncomingOffer.Oid4VciPreAuthorized
                    ?: throw IllegalStateException("Could not parse the credential offer from this invitation.")
                redeemOid4VciPreAuthorized(oid4vciOffer, signProofJwt)
            }
            is PayloadRouter.IncomingOffer.Oid4VciPreAuthorized -> {
                redeemOid4VciPreAuthorized(offer, signProofJwt)
            }
        }
    }

    private fun redeemOid4VciPreAuthorized(
        offer: PayloadRouter.IncomingOffer.Oid4VciPreAuthorized,
        signProofJwt: ((nonce: String, audience: String) -> String)?,
    ): CredentialOffer {
        val signer = signProofJwt
            ?: throw IllegalStateException("Wallet proof-of-possession signer is required to redeem OpenID4VCI credential offers.")

        val resolvedIssuer = PayloadRouter.resolveHostUrl(offer.issuerBase, baseUrl)
        val parsedUri = URI(resolvedIssuer)
        val origin = "${parsedUri.scheme}://${parsedUri.authority}"
        val rawPath = parsedUri.rawPath?.trimEnd('/').orEmpty()
        val issuerPath = if (rawPath == "/") "" else rawPath

        val credentialEndpoint = discoverOid4VciEndpoint(
            metadataUrl = "$origin/.well-known/openid-credential-issuer$issuerPath",
            field = "credential_endpoint",
            fallback = "$origin/credential",
        )
        val tokenEndpoint = discoverOid4VciEndpoint(
            metadataUrl = "$origin/.well-known/oauth-authorization-server$issuerPath",
            field = "token_endpoint",
            fallback = "$origin/oauth/token",
        )

        val tokenForm = FormBody.Builder()
            .add("grant_type", PRE_AUTHORIZED_CODE_GRANT)
            .add("pre-authorized_code", offer.preAuthorizedCode)
            .build()
        val tokenReq = Request.Builder()
            .url(tokenEndpoint)
            .header("Accept", "application/json")
            .post(tokenForm)
            .build()
        val tokenResp = http.newCall(tokenReq).execute().use { response ->
            val body = response.body?.string().orEmpty()
            val parsed = runCatching {
                json.decodeFromString(Oid4VciTokenResponse.serializer(), body)
            }.getOrNull()
            if (!response.isSuccessful || parsed?.accessToken.isNullOrBlank() || parsed?.cNonce.isNullOrBlank()) {
                val msg = parsed?.errorDescription ?: parsed?.error ?: "Token exchange failed (HTTP ${response.code})."
                throw IllegalStateException(msg)
            }
            parsed!!
        }

        val proofJwt = signer(tokenResp.cNonce!!, resolvedIssuer)
        val firstConfigId = offer.credentialConfigurationIds.firstOrNull { it.isNotBlank() }?.trim()
        val credRequestObj = buildJsonObject {
            if (firstConfigId != null) {
                put("credential_configuration_id", firstConfigId)
            }
            put("proof", buildJsonObject {
                put("proof_type", "jwt")
                put("jwt", proofJwt)
            })
        }
        val credReq = Request.Builder()
            .url(credentialEndpoint)
            .header("Authorization", "Bearer ${tokenResp.accessToken}")
            .header("Accept", "application/json")
            .post(json.encodeToString(JsonObject.serializer(), credRequestObj).toRequestBody("application/json".toMediaType()))
            .build()

        return http.newCall(credReq).execute().use { response ->
            val body = response.body?.string().orEmpty()
            val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            if (!response.isSuccessful) {
                val msg = obj?.get("error_description")?.jsonPrimitive?.content
                    ?: obj?.get("error")?.jsonPrimitive?.content
                    ?: "Credential issuance failed (HTTP ${response.code})."
                throw IllegalStateException(msg)
            }
            val credEl = obj?.get("credential")
                ?: throw IllegalStateException("Issuer response did not contain a credential.")
            parseOid4VciCredentialElement(credEl, resolvedIssuer)
        }
    }

    private fun discoverOid4VciEndpoint(metadataUrl: String, field: String, fallback: String): String {
        return try {
            val req = Request.Builder().url(metadataUrl).header("Accept", "application/json").get().build()
            http.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return fallback
                val body = response.body?.string() ?: return fallback
                val value = json.parseToJsonElement(body).jsonObject[field]?.jsonPrimitive?.content?.trim()
                if (!value.isNullOrEmpty()) PayloadRouter.resolveHostUrl(value, baseUrl) else fallback
            }
        } catch (_: Exception) {
            fallback
        }
    }

    private fun parseOid4VciCredentialElement(credEl: JsonElement, fallbackIssuer: String): CredentialOffer {
        if (credEl is JsonObject) {
            return parseVcLdObject(credEl, credEl.toString(), fallbackIssuer)
        }
        val raw = (credEl as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?: throw IllegalStateException("Issuer returned an unsupported credential format.")

        if (raw.startsWith("{")) {
            val obj = json.parseToJsonElement(raw).jsonObject
            return parseVcLdObject(obj, raw, fallbackIssuer)
        }
        if (raw.contains('~')) {
            val decoded = SdJwt.decode(raw)
            val issuer = decoded.issuerPayload["iss"]?.jsonPrimitive?.content ?: fallbackIssuer
            return CredentialOffer(
                format = "vc+sd-jwt",
                credential = raw,
                issuer = issuer,
                selectivelyDisclosable = decoded.disclosures.map { it.name },
            )
        }
        val parts = raw.split('.')
        if (parts.size == 3) {
            val payload = runCatching {
                json.parseToJsonElement(Crypto.b64uDecodeString(parts[1])).jsonObject
            }.getOrNull()
            val issuer = payload?.get("iss")?.jsonPrimitive?.content ?: fallbackIssuer
            return CredentialOffer(
                format = "vc+jwt",
                credential = raw,
                issuer = issuer,
            )
        }
        throw IllegalStateException("Issuer returned an unsupported credential format.")
    }

    private fun parseVcLdObject(obj: JsonObject, serialized: String, fallbackIssuer: String): CredentialOffer {
        val issuerEl = obj["issuer"]
        val issuer = when (issuerEl) {
            is JsonPrimitive -> issuerEl.content
            is JsonObject -> issuerEl["id"]?.jsonPrimitive?.content ?: fallbackIssuer
            else -> fallbackIssuer
        }
        return CredentialOffer(
            format = "vc-ld",
            credential = serialized,
            issuer = issuer,
        )
    }

    private companion object {
        const val PRE_AUTHORIZED_CODE_GRANT = "urn:ietf:params:oauth:grant-type:pre-authorized_code"
    }

    /**
     * The issuer DIDs of the backend this wallet is configured to use (build-time base URL), read
     * from its identity endpoint, never from an offer. Fails closed: any problem yields an empty set.
     */
    suspend fun backendIssuers(): Set<String> =
        try {
            withContext(Dispatchers.IO) {
                val req = Request.Builder().url("$baseUrl/api/demo-issuer/identity").get().build()
                http.newCall(req).execute().use { response ->
                    if (!response.isSuccessful) return@use emptySet<String>()
                    val body = response.body?.string() ?: return@use emptySet<String>()
                    val dids = json.decodeFromString(IssuerIdentity.serializer(), body).issuerDids
                    if (dids.size > 16 || !dids.all(IssuerTrust::isPlausibleDid)) emptySet() else dids.toSet()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: java.io.IOException) {
            emptySet()
        } catch (_: kotlinx.serialization.SerializationException) {
            emptySet()
        }

    suspend fun fetchPresentationRequest(
        target: PayloadRouter.PresentationRequestPayload? = null,
    ): PresentationRequestParams = withContext(Dispatchers.IO) {
        val resolvedBase = target?.let { PayloadRouter.resolveHostUrl(it.verifierUrl, baseUrl) } ?: baseUrl
        val rawEndpoint = target?.requestEndpoint ?: "/api/demo-verifier/request"
        val endpoint = if (rawEndpoint.startsWith("/")) rawEndpoint else "/$rawEndpoint"
        val req = Request.Builder().url("$resolvedBase$endpoint").get().build()
        http.newCall(req).execute().use { response ->
            require(response.isSuccessful) { "Could not read verifier request (HTTP ${response.code})." }
            val body = response.body?.string() ?: error("Empty verifier-request response")
            json.decodeFromString(PresentationRequestParams.serializer(), body)
        }
    }

    suspend fun verify(
        presentation: String,
        format: String,
        expectedNonce: String,
        target: PayloadRouter.PresentationRequestPayload? = null,
    ): VerificationResponse = withContext(Dispatchers.IO) {
        val resolvedBase = target?.let { PayloadRouter.resolveHostUrl(it.verifierUrl, baseUrl) } ?: baseUrl
        val rawEndpoint = target?.verifyEndpoint ?: "/api/demo-verifier/verify"
        val endpoint = if (rawEndpoint.startsWith("/")) rawEndpoint else "/$rawEndpoint"
        val payload = json.encodeToString(
            VerifyRequest.serializer(),
            VerifyRequest(presentation = presentation, format = format, expectedNonce = expectedNonce),
        )
        val req = Request.Builder()
            .url("$resolvedBase$endpoint")
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { response ->
            val body = response.body?.string() ?: error("Empty verify response")
            json.decodeFromString(VerificationResponse.serializer(), body)
        }
    }
}
