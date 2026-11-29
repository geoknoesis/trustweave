package org.trustweave.credential.model.vc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.internal.CredentialConstants

/**
 * VCDM 2.0 §4.3 Language Value Object for internationalized `name` and `description` values.
 *
 * Represents either a plain string or a JSON-LD language-tagged/direction-tagged object:
 * `{"@value": "Bachelor of Science", "@language": "en", "@direction": "ltr"}`.
 */
@Serializable
data class LanguageValue(
    @SerialName("@value")
    val value: String,
    @SerialName("@language")
    val language: String? = null,
    @SerialName("@direction")
    val direction: String? = null,
)

/**
 * VCDM 2.0 §5.3 Related Resource with cryptographic integrity protection (`digestSRI` or
 * `digestMultibase`).
 */
@Serializable
data class RelatedResource(
    val id: Iri,
    val digestSRI: String? = null,
    val digestMultibase: String? = null,
    val mediaType: String? = null,
) {
    init {
        require(digestSRI != null || digestMultibase != null) {
            "VCDM 2.0 RelatedResource must specify at least one of digestSRI or digestMultibase"
        }
    }
}

/**
 * W3C Verifiable Credential Render Method (`vc-render-method`) entry.
 *
 * Allows issuers to attach verifiable visual/auditory/template rendering instructions to a
 * credential, optionally bound by [digestMultibase] per the Render Method Threat Model.
 */
@Serializable
data class RenderMethod(
    val id: Iri? = null,
    val type: String,
    val name: String? = null,
    val renderSuite: String? = null,
    val template: String? = null,
    val mediaQuery: String? = null,
    val digestMultibase: String? = null,
    val properties: Map<String, JsonElement> = emptyMap(),
)

/**
 * W3C Verifiable Credential Confidence Method (`vc-confidence-method`) entry.
 *
 * Enables issuers to declare supplementary mechanisms (e.g., cryptographic key binding,
 * biometric verification, or trust framework checks) that increase verifier confidence that
 * the presenter is the intended subject.
 */
@Serializable
data class ConfidenceMethod(
    val id: Iri? = null,
    val type: String,
    val properties: Map<String, JsonElement> = emptyMap(),
)

/**
 * W3C Bitstring Status List v1.0 / v1.1 §3.2 status message mapping for multi-bit entries
 * (`statusSize > 1` or `statusPurpose = "message"`).
 *
 * Each entry maps a hexadecimal status value (e.g., `"0x0"`, `"0x1"`, `"0x2"`, `"0x3"`) to a
 * human- or machine-readable message string.
 */
@Serializable
data class StatusMessage(
    val status: String,
    val message: String,
)

/**
 * W3C VCDM 2.0 §3.4 & VC-JOSE-COSE `EnvelopedVerifiableCredential`.
 *
 * Wraps an externally secured credential (e.g., `application/vc+jwt`, `application/vc+sd-jwt`,
 * `application/vc+cose`) inside a JSON-LD object using an RFC 2397 `data:` URL in [id].
 */
@Serializable
data class EnvelopedVerifiableCredential(
    @SerialName("@context")
    val context: List<String> = listOf(CredentialConstants.VcContexts.VC_2_0),
    val id: String,
    val type: List<String> = listOf("EnvelopedVerifiableCredential"),
) {
    init {
        require(id.startsWith("data:")) {
            "EnvelopedVerifiableCredential.id must be a data: URL per VCDM 2.0 §3.4 (got '$id')"
        }
    }

    /** Extracts the media type (e.g., `application/vc+jwt`) from the RFC 2397 `data:` URL. */
    fun mediaType(): String = id.removePrefix("data:").substringBefore(",").substringBefore(";")

    /** Whether the `data:` URL specifies `;base64` encoding. */
    fun isBase64(): Boolean = id.removePrefix("data:").substringBefore(",").endsWith(";base64")

    /** Extracts the raw payload segment after the comma in the `data:` URL. */
    fun payload(): String = id.substringAfter(",")

    companion object {
        fun fromJwt(compactJwt: String): EnvelopedVerifiableCredential =
            EnvelopedVerifiableCredential(
                id = "data:${CredentialConstants.MediaTypes.VC_JWT},$compactJwt",
            )

        fun fromSdJwt(
            compactSdJwt: String,
            mediaType: String = CredentialConstants.MediaTypes.VC_SD_JWT,
        ): EnvelopedVerifiableCredential =
            EnvelopedVerifiableCredential(
                id = "data:$mediaType,$compactSdJwt",
            )

        fun fromCoseBase64(base64Cose: String): EnvelopedVerifiableCredential =
            EnvelopedVerifiableCredential(
                id = "data:${CredentialConstants.MediaTypes.VC_COSE};base64,$base64Cose",
            )
    }
}

/**
 * W3C VCDM 2.0 §3.4 & VC-JOSE-COSE `EnvelopedVerifiablePresentation`.
 *
 * Wraps an externally secured presentation (`application/vp+jwt`, `application/vp+cose`) inside
 * an RFC 2397 `data:` URL.
 */
@Serializable
data class EnvelopedVerifiablePresentation(
    @SerialName("@context")
    val context: List<String> = listOf(CredentialConstants.VcContexts.VC_2_0),
    val id: String,
    val type: List<String> = listOf("EnvelopedVerifiablePresentation"),
) {
    init {
        require(id.startsWith("data:")) {
            "EnvelopedVerifiablePresentation.id must be a data: URL per VCDM 2.0 §3.4 (got '$id')"
        }
    }

    fun mediaType(): String = id.removePrefix("data:").substringBefore(",").substringBefore(";")

    fun isBase64(): Boolean = id.removePrefix("data:").substringBefore(",").endsWith(";base64")

    fun payload(): String = id.substringAfter(",")

    companion object {
        fun fromVpJwt(compactJwt: String): EnvelopedVerifiablePresentation =
            EnvelopedVerifiablePresentation(
                id = "data:${CredentialConstants.MediaTypes.VP_JWT},$compactJwt",
            )

        fun fromVpCoseBase64(base64Cose: String): EnvelopedVerifiablePresentation =
            EnvelopedVerifiablePresentation(
                id = "data:${CredentialConstants.MediaTypes.VP_COSE};base64,$base64Cose",
            )
    }
}

/**
 * SD-JWT profile selector distinguishing W3C VC-JOSE-COSE (`vc+sd-jwt`) from IETF SD-JWT VC
 * (`dc+sd-jwt`).
 */
@Serializable
enum class SdJwtProfile(
    val typHeader: String,
    val mediaType: String,
) {
    /**
     * IETF SD-JWT-based Verifiable Credentials (`draft-ietf-oauth-sd-jwt-vc`): flat top-level
     * claims, `vct` URI, optional `vct#integrity`, `cnf`, and IETF `status` claim.
     */
    IETF_DC_SD_JWT("dc+sd-jwt", "application/dc+sd-jwt"),

    /**
     * W3C Securing VCs using JOSE and COSE (`vc-jose-cose`): VCDM 2.0 JSON directly at the JWT
     * top level (`@context`, `type`, `issuer`, `validFrom`, `credentialSubject` with `_sd`),
     * `typ: vc+sd-jwt`, `cty: vc`.
     */
    W3C_VC_SD_JWT("vc+sd-jwt", "application/vc+sd-jwt"),
}

/**
 * Represents a single entry in a VCDM 2.0 `@context` array: either a context URI string or an
 * inline JSON-LD context object.
 */
@Serializable
sealed class ContextEntry {
    @Serializable
    data class Uri(
        val value: String,
    ) : ContextEntry()

    @Serializable
    data class Inline(
        val value: JsonObject,
    ) : ContextEntry()
}
