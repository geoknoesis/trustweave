package org.trustweave.credential.dcapi

import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.crypto.ECDHEncrypter
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.upokecenter.cbor.CBORObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Server-side W3C Digital Credentials API (DC-API) verifier and issuer service.
 *
 * Supports:
 * - Building `navigator.credentials.get({ digital: ... })` requests for OpenID4VP
 *   (`response_mode = dc_api` and `dc_api.jwt` with ECDH-ES JWE ephemeral encryption key +
 *   `expected_origins`) and ISO/IEC 18013-7 Annex C/D `org-iso-mdoc`.
 * - Building `navigator.credentials.create({ digital: ... })` requests for browser-mediated
 *   credential issuance (`openid4vci`).
 * - Decrypting and validating `dc_api` / `dc_api.jwt` responses, enforcing `expected_origins`
 *   and nonce binding.
 * - Constructing ISO/IEC 18013-7 Annex C/D browser-origin `SessionTranscript` CBOR structures.
 */
class DcApiService {
    private val json = Json { ignoreUnknownKeys = true }
    private val b64url = Base64.getUrlEncoder().withoutPadding()
    private val b64urlDec = Base64.getUrlDecoder()
    private val random = SecureRandom()

    /**
     * Builds a `navigator.credentials.get({ digital: ... })` request for OpenID4VP over DC-API.
     *
     * When [encrypted] is `true`, uses `response_mode = "dc_api.jwt"` and attaches an ephemeral
     * P-256 ECDH-ES public JWK in `client_metadata.jwks` (returning the matching private [ECKey]
     * so the server can decrypt the wallet's JWE response via [verifyOpenId4VpResponse]).
     */
    fun buildOpenId4VpGetRequest(
        dcqlQuery: JsonObject,
        expectedOrigins: List<String>,
        nonce: String = generateNonce(),
        encrypted: Boolean = true,
        signedRequestJwt: String? = null,
    ): Pair<BrowserCredentialRequest, ECKey?> {
        require(expectedOrigins.isNotEmpty()) { "expectedOrigins must not be empty for DC-API requests" }
        expectedOrigins.forEach { origin ->
            require(origin.startsWith("https://") || origin.startsWith("http://localhost")) {
                "DC-API origin must be HTTPS (or localhost for dev): '$origin'"
            }
        }

        val ephemeralKey: ECKey? =
            if (encrypted) {
                ECKeyGenerator(Curve.P_256)
                    .keyID("dcapi-enc-${generateNonce(8)}")
                    .generate()
            } else {
                null
            }

        val responseMode = if (encrypted) DcApiResponseModes.DC_API_JWT else DcApiResponseModes.DC_API
        val protocol = if (signedRequestJwt != null) DcApiProtocols.OPENID4VP_V1_SIGNED else DcApiProtocols.OPENID4VP_V1_UNSIGNED

        val dataObj =
            if (signedRequestJwt != null) {
                buildJsonObject { put("request", signedRequestJwt) }
            } else {
                buildJsonObject {
                    put("response_type", "vp_token")
                    put("response_mode", responseMode)
                    put("nonce", nonce)
                    put("dcql_query", dcqlQuery)
                    put("expected_origins", JsonArray(expectedOrigins.map { JsonPrimitive(it) }))
                    if (ephemeralKey != null) {
                        val pubJwkObj = json.parseToJsonElement(ephemeralKey.toPublicJWK().toJSONString()).jsonObject
                        put(
                            "client_metadata",
                            buildJsonObject {
                                put("jwks", buildJsonObject { put("keys", JsonArray(listOf(pubJwkObj))) })
                                put("encrypted_response_enc_values_supported", JsonArray(listOf(JsonPrimitive("A256GCM"))))
                            },
                        )
                    }
                }
            }

        val request =
            BrowserCredentialRequest(
                digital =
                    DigitalCredentialOptions(
                        requests = listOf(DigitalCredentialRequestItem(protocol = protocol, data = dataObj)),
                    ),
            )
        return request to ephemeralKey
    }

    /**
     * Builds a `navigator.credentials.create({ digital: ... })` request for browser-mediated
     * credential issuance (e.g., OpenID4VCI credential offer).
     */
    fun buildIssuanceCreateRequest(
        credentialOfferUri: String,
        protocol: String = DcApiProtocols.OPENID4VCI,
    ): BrowserCredentialRequest =
        BrowserCredentialRequest(
            digital =
                DigitalCredentialOptions(
                    requests =
                        listOf(
                            DigitalCredentialRequestItem(
                                protocol = protocol,
                                data = buildJsonObject { put("credential_offer_uri", credentialOfferUri) },
                            ),
                        ),
                ),
        )

    /**
     * Builds an ISO/IEC 18013-7 Annex C/D `org-iso-mdoc` DC-API request with an ephemeral HPKE/ECDH
     * recipient public key (`encryptionInfo` CBOR) and `deviceRequest` bytes.
     */
    fun buildIsoMdocGetRequest(
        deviceRequestCbor: ByteArray,
        nonce: ByteArray = ByteArray(16).also { random.nextBytes(it) },
    ): Pair<BrowserCredentialRequest, ECKey> {
        val recipientKey = ECKeyGenerator(Curve.P_256).keyID("mdoc-hpke-${generateNonce(8)}").generate()
        val encryptionInfoCbor = buildMdocEncryptionInfo(nonce, recipientKey)

        val dataObj =
            buildJsonObject {
                put("deviceRequest", b64url.encodeToString(deviceRequestCbor))
                put("encryptionInfo", b64url.encodeToString(encryptionInfoCbor))
            }
        val req =
            BrowserCredentialRequest(
                digital =
                    DigitalCredentialOptions(
                        requests = listOf(DigitalCredentialRequestItem(protocol = DcApiProtocols.ORG_ISO_MDOC, data = dataObj)),
                    ),
            )
        return req to recipientKey
    }

    /**
     * Encrypts a wallet response payload into a `dc_api.jwt` JWE envelope using the verifier's
     * ephemeral public key (useful for wallet implementations and end-to-end tests).
     */
    fun encryptDcApiJwtResponse(
        payload: JsonObject,
        verifierPublicKey: ECKey,
    ): DigitalCredentialResponse {
        val header =
            JWEHeader
                .Builder(JWEAlgorithm.ECDH_ES, EncryptionMethod.A256GCM)
                .keyID(verifierPublicKey.keyID)
                .build()
        val jwe = JWEObject(header, Payload(payload.toString()))
        jwe.encrypt(ECDHEncrypter(verifierPublicKey.toPublicJWK()))
        return DigitalCredentialResponse(
            protocol = DcApiProtocols.OPENID4VP_V1_UNSIGNED,
            data = buildJsonObject { put("response", jwe.serialize()) },
        )
    }

    /**
     * Verifies and optionally decrypts a `dc_api` or `dc_api.jwt` browser response, failing closed on:
     * - Plaintext downgrade: when [decryptionKey] is provided, the encrypted `response` JWE field is
     *   required and unencrypted `vp_token` payloads are rejected.
     * - Origin omission or mismatch: when [expectedOrigins] is non-empty, `origin` must be present
     *   and contained in [expectedOrigins].
     * - Nonce omission or mismatch: when [expectedNonce] is non-null/non-blank, `nonce` must be
     *   present and equal to [expectedNonce].
     */
    fun verifyOpenId4VpResponse(
        response: DigitalCredentialResponse,
        expectedOrigins: List<String>,
        expectedNonce: String? = null,
        decryptionKey: ECKey? = null,
    ): VerifiedDcApiResponse {
        val payloadObj: JsonObject =
            if (response.data.containsKey("response")) {
                val jweCompact =
                    (response.data["response"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw IllegalArgumentException("dc_api.jwt response field must be a JWE string")
                val privKey =
                    decryptionKey
                        ?: throw IllegalArgumentException("decryptionKey is required to decrypt dc_api.jwt response")
                val jwe = JWEObject.parse(jweCompact)
                jwe.decrypt(ECDHDecrypter(privKey))
                json.parseToJsonElement(jwe.payload.toString()).jsonObject
            } else {
                require(decryptionKey == null) {
                    "Encrypted dc_api.jwt 'response' JWE is required when decryptionKey is provided; plaintext response rejected"
                }
                response.data
            }

        val origin = (payloadObj["origin"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (expectedOrigins.isNotEmpty()) {
            require(!origin.isNullOrBlank()) {
                "DC-API response is missing required 'origin' field"
            }
            require(origin in expectedOrigins) {
                "DC-API response origin '$origin' is not in expectedOrigins $expectedOrigins"
            }
        }
        val nonce = (payloadObj["nonce"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (!expectedNonce.isNullOrBlank()) {
            require(!nonce.isNullOrBlank()) {
                "DC-API response is missing required 'nonce' field"
            }
            require(nonce == expectedNonce) {
                "DC-API response nonce mismatch: expected '$expectedNonce', got '$nonce'"
            }
        }

        val vpToken: JsonElement? = payloadObj["vp_token"]
        require(vpToken != null) { "DC-API OpenID4VP response is missing 'vp_token'" }

        return VerifiedDcApiResponse(
            protocol = response.protocol,
            vpToken = vpToken,
            state = payloadObj["state"]?.jsonPrimitive?.contentOrNull,
            nonce = nonce,
            origin = origin,
            rawPayload = payloadObj,
        )
    }

    /**
     * Builds the ISO/IEC 18013-7 Annex C/D browser-origin `SessionTranscript` CBOR bytes:
     *
     * ```
     * SessionTranscript = [
     *   null, // DeviceEngagementBytes
     *   null, // EReaderKeyBytes
     *   ["dcapi", SHA-256(CBOR([encryptionInfoBase64Url, serializedOrigin]))]
     * ]
     * ```
     *
     * For OpenID4VP over DC-API (`OpenID4VPDCAPIHandover`), pass `handoverType = "OpenID4VPDCAPIHandover"`.
     */
    fun buildBrowserOriginSessionTranscript(
        serializedOrigin: String,
        nonceOrEncryptionInfo: String,
        jwkThumbprint: ByteArray? = null,
        handoverType: String = "dcapi",
    ): ByteArray {
        val handoverInfo = CBORObject.NewArray()
        handoverInfo.Add(serializedOrigin)
        handoverInfo.Add(nonceOrEncryptionInfo)
        if (jwkThumbprint != null) {
            handoverInfo.Add(jwkThumbprint)
        }
        val handoverInfoHash = MessageDigest.getInstance("SHA-256").digest(handoverInfo.EncodeToBytes())

        val handover = CBORObject.NewArray()
        handover.Add(handoverType)
        handover.Add(handoverInfoHash)

        val transcript = CBORObject.NewArray()
        transcript.Add(CBORObject.Null)
        transcript.Add(CBORObject.Null)
        transcript.Add(handover)
        return transcript.EncodeToBytes()
    }

    private fun buildMdocEncryptionInfo(
        nonce: ByteArray,
        recipientKey: ECKey,
    ): ByteArray {
        val coseKey = CBORObject.NewMap()
        coseKey.Add(1, 2) // kty: EC2
        coseKey.Add(-1, 1) // crv: P-256
        coseKey.Add(-2, recipientKey.x.decode())
        coseKey.Add(-3, recipientKey.y.decode())

        val params = CBORObject.NewMap()
        params.Add("nonce", nonce)
        params.Add("recipientPublicKey", coseKey)

        val encInfo = CBORObject.NewArray()
        encInfo.Add("dcapi")
        encInfo.Add(params)
        return encInfo.EncodeToBytes()
    }

    private fun generateNonce(byteLength: Int = 16): String {
        val bytes = ByteArray(byteLength).also { random.nextBytes(it) }
        return b64url.encodeToString(bytes)
    }
}
