package org.trustweave.credential.dcapi

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * W3C Digital Credentials API (FedID WG) protocol identifiers.
 */
object DcApiProtocols {
    const val OPENID4VP_V1_UNSIGNED = "openid4vp-v1-unsigned"
    const val OPENID4VP_V1_SIGNED = "openid4vp-v1-signed"
    const val OPENID4VP_V1_MULTISIGNED = "openid4vp-v1-multisigned"
    const val ORG_ISO_MDOC = "org-iso-mdoc"
    const val OPENID4VCI = "openid4vci"
}

/**
 * OpenID4VP over W3C DC-API `response_mode` values.
 */
object DcApiResponseModes {
    const val DC_API = "dc_api"
    const val DC_API_JWT = "dc_api.jwt"
}

/**
 * Single protocol request inside `navigator.credentials.get({ digital: { requests: [...] } })`
 * or `navigator.credentials.create({ digital: { requests: [...] } })`.
 */
@Serializable
data class DigitalCredentialRequestItem(
    val protocol: String,
    val data: JsonObject,
)

/**
 * Payload for `navigator.credentials.get({ digital: ... })` or `create({ digital: ... })`.
 */
@Serializable
data class DigitalCredentialOptions(
    val requests: List<DigitalCredentialRequestItem>,
)

/**
 * Top-level browser options object ready to pass to `navigator.credentials.get(...)` or `create(...)`.
 */
@Serializable
data class BrowserCredentialRequest(
    val digital: DigitalCredentialOptions,
    val mediation: String = "required",
)

/**
 * Browser response returned from `navigator.credentials.get({ digital: ... })`.
 */
@Serializable
data class DigitalCredentialResponse(
    val protocol: String,
    val data: JsonObject,
)

/**
 * Verified DC-API response payload returned by [DcApiVerifierService].
 */
data class VerifiedDcApiResponse(
    val protocol: String,
    val vpToken: JsonElement? = null,
    val mdocDeviceResponse: ByteArray? = null,
    val state: String? = null,
    val nonce: String? = null,
    val origin: String? = null,
    val rawPayload: JsonObject,
) {
    override fun equals(other: Any?): Boolean =
        other is VerifiedDcApiResponse &&
            protocol == other.protocol &&
            vpToken == other.vpToken &&
            (mdocDeviceResponse?.contentEquals(other.mdocDeviceResponse ?: byteArrayOf()) ?: (other.mdocDeviceResponse == null)) &&
            state == other.state &&
            nonce == other.nonce &&
            origin == other.origin &&
            rawPayload == other.rawPayload

    override fun hashCode(): Int {
        var result = protocol.hashCode()
        result = 31 * result + (vpToken?.hashCode() ?: 0)
        result = 31 * result + (mdocDeviceResponse?.contentHashCode() ?: 0)
        result = 31 * result + (state?.hashCode() ?: 0)
        result = 31 * result + (nonce?.hashCode() ?: 0)
        result = 31 * result + (origin?.hashCode() ?: 0)
        result = 31 * result + rawPayload.hashCode()
        return result
    }
}

/**
 * ISO/IEC 18013-7 Annex C/D `org-iso-mdoc` request parameters for browser-mediated presentation.
 */
@Serializable
data class IsoMdocDcApiRequest(
    @SerialName("deviceRequest")
    val deviceRequestBase64Url: String,
    @SerialName("encryptionInfo")
    val encryptionInfoBase64Url: String,
)
